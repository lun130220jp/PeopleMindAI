"""Live HR leave-agent check against the running Docker Compose stack (real qwen3:4b, real MCP,
real PostgreSQL checkpointer - no doubles). Evaluation cases H02-H08, E2E-08..14 and M03.

Business clock 2026-11-24 (APP_BUSINESS_DATE). User apex/david (manager john).

  H06  "幫我放假"                                 -> CLARIFICATION_REQUIRED (asks for the dates), nothing created
  H03  "幫我申請 2026-11-20 的年假"               -> VALIDATION_FAILED [PAST_DATE], nothing created
  H04  "幫我申請 15 個工作日"                      -> VALIDATION_FAILED [EXCEEDS_MAX_PER_REQUEST] (policy max 10)
  H05  2026-11-27 至 2026-11-30                   -> WAITING_USER_CONFIRMATION, 2 working days; then the job is
                                                     cancelled by david (the draft is cancelled, nothing reserved)
  H02  2026-11-30 至 2026-12-02                   -> WAITING_USER_CONFIRMATION, 3 working days, reserved unchanged
  M03  agent-worker restarted while the job waits for the confirmation (and again while it waits for the manager)
  H07  david confirms (REST, explicit button)     -> job WAITING_APPROVAL, request PENDING_APPROVAL, reserved +3;
                                                     a replayed confirmation does not submit twice (outbox = 1)
  H08  john approves                              -> job SUCCEEDED, result APPROVED, approved +3, reserved -3
  E11  2026-12-03 至 2026-12-04, confirmed, john rejects -> reserved back to the starting value, approved unchanged

Every SSE event is validated against contracts/sse-event.schema.json and every (pending) result against
contracts/agent-result.schema.json. Results: docs/evidence/m5/agent-leave-check.json (+ .log via the wrapper).

TEST-ONLY data hygiene: the eval cases use fixed dates, so before and after the run the script deletes david's
leave requests inside 2026-11-27..2026-12-04 (and their approvals / outbox rows) and restores his 2026 balance
with one explicit SQL transaction. This is a demo-data reset for repeatable runs, not an application code path.
Tokens/passwords are never written. Usage: scripts/agent-leave-check.sh
"""
from __future__ import annotations

import datetime as dt
import json
import os
import subprocess
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import (
    RESULT,
    ROOT,
    call,
    create_job,
    events,
    invocations,
    login,
    passwords,
    sql,
)
from pm_runtime import psql

OUT = ROOT / "docs/evidence/m5"
WINDOW = ("2026-11-27", "2026-12-04")
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED"}
WAITING = {"WAITING_USER_CONFIRMATION", "WAITING_APPROVAL"}


def compose(*args: str) -> None:
    subprocess.run(["docker", "compose", *args], check=True, capture_output=True)


def agent_sql(query: str) -> list[str]:
    return psql("agent", query)


def restore_david() -> str:
    """TEST-ONLY: remove this check's requests for david in the eval window and recompute his 2026 balance."""
    q = f"""
    begin;
    create temp table x on commit drop as
      select lr.id, lr.status, lr.working_days, lr.employee_id
        from leave_requests lr join employees e on e.id = lr.employee_id join tenants t on t.id = lr.tenant_id
       where t.code = 'apex' and e.employee_no = 'APX-0091'
         and daterange(lr.start_date, lr.end_date, '[]') && daterange('{WINDOW[0]}', '{WINDOW[1]}', '[]');
    update agent_jobs set status = 'CANCELLED', error_code = 'TEST_DATA_RESET', lease_token = null,
           lease_until = null, pending_result_json = null, wait_kind = null, wait_resource_id = null,
           wait_expires_at = null, resume_json = null, updated_at = now()
     where status in ('QUEUED','RUNNING','RESUMING','WAITING_USER_CONFIRMATION','WAITING_APPROVAL')
       and actor_id = (select u.id from users u join tenants t on t.id = u.tenant_id
                        where t.code = 'apex' and u.username = 'david');
    update leave_balances b set
           approved_days = b.approved_days - coalesce((select sum(working_days) from x where status = 'APPROVED'), 0),
           reserved_days = b.reserved_days
                           - coalesce((select sum(working_days) from x where status = 'PENDING_APPROVAL'), 0),
           version = b.version + 1, updated_at = now()
     where b.employee_id = (select distinct employee_id from x limit 1) and b.year = 2026;
    delete from notifications where event_id in (select id from outbox_events
                                                  where aggregate_id in (select id from x));
    delete from outbox_events where aggregate_id in (select id from x);
    delete from approval_requests where resource_id in (select id from x);
    delete from job_confirmations where resource_id in (select id from x);
    delete from leave_requests where id in (select id from x);
    commit;"""
    return " ".join(sql(q))


def job(token: str, job_id: str) -> dict:
    return call("GET", f"/api/v1/agent-jobs/{job_id}", token)[1]


def wait_status(token: str, job_id: str, statuses: set[str], timeout_s: int = 600) -> dict:
    deadline = time.monotonic() + timeout_s
    while True:
        j = job(token, job_id)
        if j.get("status") in statuses | TERMINAL or time.monotonic() > deadline:
            return j
        time.sleep(2)


def balance(token: str) -> dict:
    return call("GET", "/api/v1/hr/leave-balances/me?year=2026", token)[1]


def requests_in_window(token: str) -> list[dict]:
    _, page = call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", token)
    return [r for r in page.get("items", []) if r["startDate"] <= WINDOW[1] and r["endDate"] >= WINDOW[0]]


def schema_ok(result: dict | None) -> bool:
    return result is not None and not list(RESULT.iter_errors(result))


def wait_healthy(service: str, timeout_s: int = 120) -> bool:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        cid = subprocess.run(["docker", "compose", "ps", "-q", service], capture_output=True, text=True,
                             check=False).stdout.strip()
        if cid:
            h = subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", cid], capture_output=True,
                               text=True, check=False).stdout.strip()
            if h == "healthy":
                return True
        time.sleep(2)
    return False


def finish_case(case_id: str, token: str, job_id: str, message: str, final: dict, checks: dict, t0: float,
                **extra) -> dict:
    evs, sse_errors = events(token, job_id) if final.get("status") in TERMINAL else ([], [])
    if final.get("status") in TERMINAL:
        checks["SSE events valid against sse-event.schema.json"] = not sse_errors
        checks["SSE ids monotonic from 1"] = [e["id"] for e in evs] == list(range(1, len(evs) + 1))
    case = {"id": case_id, "message": message, "jobId": job_id, "status": final.get("status"),
            "errorCode": final.get("errorCode"), "result": final.get("result"),
            "events": [e["event"] for e in evs], "sseErrors": sse_errors,
            "aiInvocations": invocations(job_id), "seconds": round(time.monotonic() - t0, 1),
            "checks": checks, "passed": all(checks.values()), **extra}
    print(f"[{case_id}] {case['status']} {round(case['seconds'])} s -> {'PASS' if case['passed'] else 'FAIL'}")
    for name, ok in checks.items():
        print(("  PASS " if ok else "  FAIL ") + name)
    return case


def simple_case(case_id: str, david: str, message: str, check) -> dict:
    t0 = time.monotonic()
    before = requests_in_window(david)
    job_id = create_job(david, "LEAVE_APPLICATION", message)
    final = wait_status(david, job_id, set())
    result = final.get("result") or {}
    checks = {"job SUCCEEDED": final.get("status") == "SUCCEEDED",
              "result valid against agent-result.schema.json": schema_ok(result),
              "requiresApproval is false": result.get("requiresApproval") is False,
              "no leave request / draft created": requests_in_window(david) == before}
    checks.update(check(result))
    return finish_case(case_id, david, job_id, message, final, checks, t0)


def draft_case(case_id: str, david: str, message: str, days: int, start: str, end: str) -> tuple[dict, dict]:
    t0 = time.monotonic()
    b0 = balance(david)
    job_id = create_job(david, "LEAVE_APPLICATION", message)
    final = wait_status(david, job_id, {"WAITING_USER_CONFIRMATION"})
    result = final.get("result") or {}
    data = result.get("data") or {}
    drafts = [r for r in requests_in_window(david) if r["id"] == data.get("draftId")]
    checks = {"job WAITING_USER_CONFIRMATION": final.get("status") == "WAITING_USER_CONFIRMATION",
              "pending result valid against agent-result.schema.json": schema_ok(result),
              "requiresApproval true (HITL pause)": result.get("requiresApproval") is True,
              f"{start} .. {end}": data.get("startDate") == start and data.get("endDate") == end,
              f"{days} working days": data.get("workingDays") == days,
              "draft exists as DRAFT (not submitted)": len(drafts) == 1 and drafts[0]["status"] == "DRAFT",
              "nothing reserved before confirmation": balance(david).get("reservedDays") == b0.get("reservedDays"),
              "job exposes the confirmation deadline": bool(final.get("waitExpiresAt"))}
    return finish_case(case_id, david, job_id, message, final, checks, t0), {"jobId": job_id, "data": data,
                                                                           "draft": drafts[0] if drafts else {}}


def confirm(token: str, draft: dict, key: str) -> tuple[int, dict]:
    return call("POST", f"/api/v1/hr/leave-drafts/{draft['id']}/confirm", token,
                {"version": draft["version"], "idempotencyKey": key})


def approval_for(token: str, request_id: str) -> dict | None:
    _, items = call("GET", "/api/v1/approvals?status=PENDING", token)
    return next((a for a in items if a["resourceId"] == request_id), None)


def decide(token: str, approval: dict, decision: str) -> tuple[int, dict]:
    return call("POST", f"/api/v1/approvals/{approval['id']}/decide", token,
                {"decision": decision, "reason": "agent-leave-check", "version": approval["version"]},
                {"Idempotency-Key": str(uuid.uuid4())})


def outbox_count(request_id: str) -> int:
    uuid.UUID(request_id)
    return int(sql(f"select count(*) from outbox_events where aggregate_id = '{request_id}' "
                   "and event_type = 'LEAVE_SUBMITTED'")[0])


def main() -> int:
    started = dt.datetime.now(dt.UTC)
    pw = passwords()
    david, john = login("apex", "david", pw), login("apex", "john", pw)
    report: dict = {"startedAt": started.isoformat(), "model": os.environ.get("OLLAMA_CHAT_MODEL", "qwen3:4b"),
                    "restoreBefore": restore_david(), "cases": []}
    cases = report["cases"]
    base = balance(david)
    report["balanceAtStart"] = base

    cases.append(simple_case("H06", david, "幫我放假", lambda r: {
        "CLARIFICATION_REQUIRED": r.get("status") == "CLARIFICATION_REQUIRED",
        "asks for the start date": "START_DATE" in ((r.get("data") or {}).get("missing") or [])}))
    cases.append(simple_case("H03", david, "幫我申請 2026-11-20 的年假", lambda r: {
        "VALIDATION_FAILED": r.get("status") == "VALIDATION_FAILED",
        "violation PAST_DATE": "PAST_DATE" in ((r.get("data") or {}).get("violations") or [])}))
    cases.append(simple_case("H04", david, "幫我申請 15 個工作日", lambda r: {
        "VALIDATION_FAILED": r.get("status") == "VALIDATION_FAILED",
        "violation EXCEEDS_MAX_PER_REQUEST":
            "EXCEEDS_MAX_PER_REQUEST" in ((r.get("data") or {}).get("violations") or []),
        "policy max 10 reported": (r.get("data") or {}).get("maxWorkingDaysPerRequest") == 10}))

    # H05: draft, then david cancels the job while it waits for him -> the draft is cancelled, nothing reserved
    h05, h05w = draft_case("H05", david, "幫我申請 2026-11-27 至 2026-11-30 的年假", 2, "2026-11-27", "2026-11-30")
    status, _ = call("POST", f"/api/v1/agent-jobs/{h05w['jobId']}/cancel", david, {})
    after = job(david, h05w["jobId"])
    left = [r for r in requests_in_window(david) if r["id"] == h05w["data"].get("draftId")]
    h05["checks"]["job cancel accepted while waiting for confirmation"] = status == 200
    h05["checks"]["job CANCELLED"] = after.get("status") == "CANCELLED"
    h05["checks"]["draft cancelled with the job"] = bool(left) and left[0]["status"] == "CANCELLED"
    h05["passed"] = all(h05["checks"].values())
    cases.append(h05)

    # H02 -> M03 -> H07 -> M03 -> H08
    h02, w = draft_case("H02", david, "幫我申請 2026-11-30 至 2026-12-02", 3, "2026-11-30", "2026-12-02")
    cases.append(h02)
    job_id, draft = w["jobId"], w["draft"]
    t0 = time.monotonic()
    compose("restart", "agent-worker")
    m03a = {"worker healthy after restart": wait_healthy("agent-worker"),
            "job still WAITING_USER_CONFIRMATION": job(david, job_id).get("status") == "WAITING_USER_CONFIRMATION",
            "checkpoint persisted": int(agent_sql(f"select count(*) from checkpoints where thread_id = '{job_id}'")[0]) > 0}
    key = str(uuid.uuid4())
    c1, c1body = confirm(david, draft, key) if draft else (0, {})
    m03a["confirm -> 202 + jobId"] = c1 == 202 and c1body.get("jobId") == job_id
    final = wait_status(david, job_id, {"WAITING_APPROVAL"})
    result = final.get("result") or {}
    b1 = balance(david)
    req = next((r for r in requests_in_window(david) if r["id"] == draft.get("id")), {})
    c2, _ = confirm(david, draft, key)
    h07 = {"job resumed after the restart and reached WAITING_APPROVAL": final.get("status") == "WAITING_APPROVAL",
           "pending result valid": schema_ok(result),
           "request PENDING_APPROVAL": req.get("status") == "PENDING_APPROVAL",
           "reserved +3": b1.get("reservedDays") == base.get("reservedDays") + 3,
           "approved unchanged": b1.get("approvedDays") == base.get("approvedDays"),
           "replayed confirmation accepted idempotently": c2 == 202,
           "submitted exactly once (outbox LEAVE_SUBMITTED = 1)": outbox_count(draft["id"]) == 1 if draft else False,
           "single request for the dates": len([r for r in requests_in_window(david)
                                                if r["startDate"] == "2026-11-30"
                                                and r["status"] != "CANCELLED"]) == 1}
    cases.append(finish_case("H07+M03", david, job_id, "(confirm button)", final, {**m03a, **h07}, t0))

    t0 = time.monotonic()
    compose("restart", "agent-worker")
    m03b = {"worker healthy after second restart": wait_healthy("agent-worker"),
            "job still WAITING_APPROVAL": job(david, job_id).get("status") == "WAITING_APPROVAL"}
    approval = approval_for(john, draft.get("id", ""))
    d_status, _ = decide(john, approval, "APPROVE") if approval else (0, {})
    final = wait_status(david, job_id, set())
    result = final.get("result") or {}
    b2 = balance(david)
    h08 = {"john (assigned manager) sees the approval": approval is not None,
           "approve -> 200": d_status == 200,
           "job SUCCEEDED": final.get("status") == "SUCCEEDED",
           "result valid": schema_ok(result),
           "result status APPROVED": (result.get("data") or {}).get("status") == "APPROVED",
           "approved +3": b2.get("approvedDays") == base.get("approvedDays") + 3,
           "reserved back to start (-3)": b2.get("reservedDays") == base.get("reservedDays"),
           "still one LEAVE_SUBMITTED event": outbox_count(draft["id"]) == 1 if draft else False}
    stored = "\n".join(agent_sql(f"select checkpoint::text from checkpoints where thread_id = '{job_id}'"))
    h08["no delegation token in checkpoints"] = "eyJ" not in stored and "Bearer" not in stored
    cases.append(finish_case("H08+M03", david, job_id, "(manager approves)", final, {**m03b, **h08}, t0))

    # E2E-11: rejection releases the reservation
    e11, w2 = draft_case("E2E-11", david, "我想申請 2026-12-03 至 2026-12-04 的年假", 2, "2026-12-03", "2026-12-04")
    if w2["draft"]:
        confirm(david, w2["draft"], str(uuid.uuid4()))
        wait_status(david, w2["jobId"], {"WAITING_APPROVAL"})
        mid = balance(david)
        e11["checks"]["reserved +2 while pending"] = mid.get("reservedDays") == b2.get("reservedDays") + 2
        approval = approval_for(john, w2["draft"]["id"])
        r_status, _ = decide(john, approval, "REJECT") if approval else (0, {})
        final = wait_status(david, w2["jobId"], set())
        b3 = balance(david)
        e11["checks"].update({
            "reject -> 200": r_status == 200, "job SUCCEEDED": final.get("status") == "SUCCEEDED",
            "result status REJECTED": ((final.get("result") or {}).get("data") or {}).get("status") == "REJECTED",
            "reservation released": b3.get("reservedDays") == b2.get("reservedDays"),
            "approved unchanged": b3.get("approvedDays") == b2.get("approvedDays")})
        e11["finalStatus"] = final.get("status")
    else:
        e11["checks"]["draft created"] = False
    e11["passed"] = all(e11["checks"].values())
    cases.append(e11)

    report["restoreAfter"] = restore_david()
    report["balanceAfterRestore"] = balance(david)
    report["finishedAt"] = dt.datetime.now(dt.UTC).isoformat()
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "agent-leave-check.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    passed = sum(c["passed"] for c in cases)
    print("summary (all checks, including the ones added after the confirmation / decision steps):")
    for c in cases:
        failed = [k for k, v in c["checks"].items() if not v]
        print(f"  {c['id']}: {sum(c['checks'].values())}/{len(c['checks'])} checks"
              + (f" FAILED: {failed}" if failed else ""))
    print(f"RESULT: {'PASS' if passed == len(cases) else 'FAIL'} ({passed}/{len(cases)} cases); "
          f"balance restored to {report['balanceAfterRestore']}")
    return 0 if passed == len(cases) else 1


if __name__ == "__main__":
    sys.exit(main())
