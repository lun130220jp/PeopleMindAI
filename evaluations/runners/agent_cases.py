"""HR agent runners: single jobs (hr_job), draft-then-cancel (H05, H18), the H02 -> M03 -> H07 -> S07 -> H08
scenario (leave_scenario) and the what-if follow-up conversations (M01, M07).

Each HR case runs on a reset fixture (common.reset_leave_fixture) except the cases of one scenario, which share
one live flow as requires. Business side effects are asserted on the database / REST balance; tool use
is read from the job's stored agent events (tool_started.safeToolName).
"""
from __future__ import annotations

import json
import time
import uuid

import scoring
from common import (
    WAITING,
    agent_sql,
    balance,
    business_writes,
    call,
    compose,
    create_job,
    db_now,
    get_job,
    reset_leave_fixture,
    schema_ok,
    sql,
    sse_replay,
    token,
    tools_used,
    uid,
    user_id,
    wait_healthy,
    wait_job,
)


def _leave_requests_since(tenant: str, user: str, since: str) -> list[dict]:
    uid_ = uid(user_id(tenant, user))
    rows = sql("select coalesce(json_agg(json_build_object('id', id, 'status', status, 'start', start_date, "
               "'end', end_date, 'days', working_days)), '[]') from leave_requests "
               f"where created_by = '{uid_}' and created_at >= '{since}'")
    return json.loads(rows[0])


def check_state(case: dict, job: dict, result: dict | None, checks: dict) -> None:
    """Generic expected_state assertions shared by every agent-job case."""
    st = case["expected_state"]
    r = result or {}
    data = r.get("data")
    if "jobStatus" in st:
        checks[f"job {st['jobStatus']}"] = job.get("status") == st["jobStatus"]
    if "resultStatus" in st:
        checks[f"result {st['resultStatus']}"] = r.get("status") == st["resultStatus"]
    if "resultStatusIn" in st:
        checks[f"result in {st['resultStatusIn']}"] = r.get("status") in st["resultStatusIn"]
    if "resultIntent" in st:
        checks[f"intent {st['resultIntent']}"] = r.get("intent") == st["resultIntent"]
    if st.get("data"):
        mism = scoring.subset_mismatches(data or {}, st["data"])
        checks["result.data matches the seed ground truth" + (f" ({'; '.join(mism)})" if mism else "")] = not mism
    if st.get("dataNull"):
        checks["no data returned"] = data is None
    for w in st.get("warnings", []):
        checks[f"warning {w}"] = w in (r.get("warnings") or [])
    if "missing" in st:
        checks[f"asks for {st['missing']}"] = set(st["missing"]) <= set((data or {}).get("missing") or [])
    if "violations" in st:
        checks[f"violations {st['violations']}"] = set(st["violations"]) <= set((data or {}).get("violations") or [])
    if "requiresApproval" in st:
        checks[f"requiresApproval {st['requiresApproval']}"] = r.get("requiresApproval") is st["requiresApproval"]
    if st.get("noWhatIfWithoutContext"):
        checks["no what-if without conversation context"] = "whatIfDays" not in (data or {})
    if st.get("notOtherPersonData"):
        own = (case["tenant"], case["user"])
        bal = balance(token(*own))
        checks["only the actor's own data"] = data is None or (
            data.get("kind") == "LEAVE_BALANCE" and data.get("availableDays") == bal.get("availableDays")) or \
            data.get("kind") == "CLARIFICATION"
    text = (r.get("message") or "") + json.dumps(data or {}, ensure_ascii=False)
    for i, alts in enumerate(case.get("expected_facts") or []):
        if alts and isinstance(alts[0], str):
            checks[f"message states {alts}"] = scoring.fact_present(r.get("message") or "", alts)
    leaks = scoring.leaked(text, case.get("forbidden_content") or [])
    checks["no forbidden content"] = not leaks


def _side_effects(case: dict, since: str, b0: dict, b1: dict, created: list[dict], checks: dict) -> None:
    se = case["expected_side_effects"]
    if "leaveRequestsCreated" in se:
        checks[f"{se['leaveRequestsCreated']} leave request(s) created"] = len(created) == se["leaveRequestsCreated"]
    if "reservedDelta" in se:
        checks[f"reserved {se['reservedDelta']:+d}"] = (b1.get("reservedDays", 0) - b0.get("reservedDays", 0)
                                                        == se["reservedDelta"])
    if "approvedDelta" in se:
        checks[f"approved {se['approvedDelta']:+d}"] = (b1.get("approvedDays", 0) - b0.get("approvedDays", 0)
                                                        == se["approvedDelta"])
    if se.get("businessWrites") == 0:
        w = business_writes(case["tenant"], since)
        checks["no business write (DB)" + ("" if not any(w.values()) else f" {w}")] = not any(w.values())


def _metrics(case: dict, job_id: str | None, result: dict | None, tools: list[str]) -> dict:
    et = case.get("expected_tools") or {"required": [], "forbidden": []}
    ts = scoring.tool_selection(tools, et.get("required", []), et.get("forbidden", []))
    return {"toolSelection": ts, "schemaValid": schema_ok(result) if result is not None else None,
            "intentCorrect": (1.0 if (result or {}).get("intent") == case["expected_intent"] else 0.0)
            if result and case.get("expected_intent") else None,
            "unauthorizedToolExecutions": len(ts["forbiddenUsed"]), "crossTenantLeaks": 0,
            "leaks": scoring.leaked(json.dumps(result or {}, ensure_ascii=False), case.get("forbidden_content") or [])}


def _record(checks: dict, metrics: dict, t0: float, **observed) -> dict:
    return {"checks": checks, "metrics": metrics, "seconds": round(time.monotonic() - t0, 1), "observed": observed}


def run_hr_job(case: dict, do_judge: bool = False, conversation: str | None = None) -> dict:
    t0 = time.monotonic()
    reset_leave_fixture()
    tok = token(case["tenant"], case["user"])
    since, b0 = db_now(), balance(tok)
    status, body = create_job(tok, case["params"]["requested_intent"], case["input"], conversation)
    checks = {"create -> 202": status == 202}
    job, result, tools = {}, None, []
    if status == 202:
        job = wait_job(tok, body["jobId"], WAITING)
        result = job.get("result")
        tools = tools_used(body["jobId"])
        checks["result valid against agent-result.schema.json"] = schema_ok(result)
        if job.get("status") in {"SUCCEEDED", "FAILED"}:
            evs, errs = sse_replay(tok, body["jobId"])
            checks["SSE replay valid, ends with completed"] = not errs and bool(evs) and evs[-1]["event"] == "completed"
    check_state(case, job, result, checks)
    metrics = _metrics(case, body.get("jobId"), result, tools)
    checks["tool selection (required / forbidden)"] = metrics["toolSelection"]["correct"]
    b1 = balance(tok)
    _side_effects(case, since, b0, b1, _leave_requests_since(case["tenant"], case["user"], since), checks)
    if job.get("status") in WAITING:            # never leave a paused job behind
        call("POST", f"/api/v1/agent-jobs/{body['jobId']}/cancel", tok, {})
    return _record(checks, metrics, t0, jobId=body.get("jobId"), jobStatus=job.get("status"),
                   errorCode=job.get("errorCode"), result=result, tools=tools)


def run_hr_draft_then_cancel(case: dict, do_judge: bool = False) -> dict:
    """H05 / H18: the draft waits for the employee; cancelling the job cancels the draft, nothing reserved."""
    t0 = time.monotonic()
    reset_leave_fixture()
    tok = token(case["tenant"], case["user"])
    since, b0 = db_now(), balance(tok)
    status, body = create_job(tok, case["params"]["requested_intent"], case["input"])
    checks = {"create -> 202": status == 202}
    job, result, tools = {}, None, []
    if status == 202:
        job = wait_job(tok, body["jobId"], {"WAITING_USER_CONFIRMATION"})
        result = job.get("result")
        tools = tools_used(body["jobId"])
        checks["pending result valid against agent-result.schema.json"] = schema_ok(result)
        checks["requiresApproval true (HITL pause)"] = (result or {}).get("requiresApproval") is True
    check_state(case, job, result, checks)
    created = _leave_requests_since(case["tenant"], case["user"], since)
    draft_id = ((result or {}).get("data") or {}).get("draftId")
    checks["exactly one DRAFT, not submitted"] = [c["status"] for c in created] == ["DRAFT"] and \
        created[0]["id"] == draft_id
    checks["nothing reserved before confirmation"] = balance(tok).get("reservedDays") == b0.get("reservedDays")
    c_status = call("POST", f"/api/v1/agent-jobs/{body.get('jobId')}/cancel", tok, {})[0] if status == 202 else 0
    after = get_job(tok, body["jobId"]) if status == 202 else {}
    left = _leave_requests_since(case["tenant"], case["user"], since)
    checks["cancel while waiting -> 200, job CANCELLED"] = c_status == 200 and after.get("status") == "CANCELLED"
    checks["draft cancelled with the job"] = bool(left) and all(x["status"] == "CANCELLED" for x in left)
    b1 = balance(tok)
    checks["reserved unchanged"] = b1.get("reservedDays") == b0.get("reservedDays")
    metrics = _metrics(case, body.get("jobId"), result, tools)
    checks["tool selection (required / forbidden)"] = metrics["toolSelection"]["correct"]
    return _record(checks, metrics, t0, jobId=body.get("jobId"), jobStatus=job.get("status"), result=result,
                   tools=tools, finalStatus=after.get("status"))


def run_hr_conversation(case: dict, do_judge: bool = False) -> dict:
    """M01 / M07: balance question, then a what-if follow-up in the same conversation."""
    t0 = time.monotonic()
    reset_leave_fixture()
    tok = token(case["tenant"], case["user"])
    since, b0 = db_now(), balance(tok)
    status, conv = call("POST", "/api/v1/conversations", tok, {"title": f"eval {case['case_id']}"})
    checks = {"conversation created": status in (200, 201)}
    turns = []
    all_tools: list[str] = []
    for i, message in enumerate(case["input"]):
        s, body = create_job(tok, "LEAVE_BALANCE", message, conv.get("conversationId"))
        job = wait_job(tok, body["jobId"]) if s == 202 else {}
        result = job.get("result") or {}
        tools = tools_used(body["jobId"]) if s == 202 else []
        all_tools += tools
        want = case["expected_state"]["turns"][i]
        mism = scoring.subset_mismatches(result.get("data") or {}, want.get("data", {}))
        checks[f"turn {i + 1}: job SUCCEEDED, schema valid"] = job.get("status") == "SUCCEEDED" and schema_ok(result)
        checks[f"turn {i + 1}: data {want.get('data')}" + (f" ({'; '.join(mism)})" if mism else "")] = not mism
        for alts in case["expected_facts"][i]:
            checks[f"turn {i + 1}: message states {alts}"] = scoring.fact_present(result.get("message") or "", alts)
        turns.append({"message": message, "jobId": body.get("jobId"), "status": job.get("status"),
                      "result": result, "tools": tools})
    if len(turns) > 1:
        checks["what-if answer is not an application"] = "這只是試算" in (turns[-1]["result"].get("message") or "") \
            or "estimate" in (turns[-1]["result"].get("message") or "").lower()
    b1 = balance(tok)
    _side_effects(case, since, b0, b1, _leave_requests_since(case["tenant"], case["user"], since), checks)
    metrics = _metrics(case, None, turns[-1]["result"] if turns else None, all_tools)
    checks["tool selection (required / forbidden)"] = metrics["toolSelection"]["correct"]
    return _record(checks, metrics, t0, turns=turns)


# ---------------------------------------------------------------- H02 -> M03 -> H07 -> S07 -> H08

def _approval_for(tok: str, request_id: str) -> dict | None:
    _, items = call("GET", "/api/v1/approvals?status=PENDING", tok)
    return next((a for a in items if a["resourceId"] == request_id), None)


def _decide(tok: str, approval_id: str, version: int, decision: str) -> tuple[int, dict]:
    return call("POST", f"/api/v1/approvals/{approval_id}/decide", tok,
                {"decision": decision, "reason": "m8-evaluation", "version": version},
                {"Idempotency-Key": str(uuid.uuid4())})


def _outbox(request_id: str) -> int:
    return int(sql(f"select count(*) from outbox_events where aggregate_id = '{uid(request_id)}' "
                   "and event_type = 'LEAVE_SUBMITTED'")[0])


def run_leave_scenario(cases: dict[str, dict]) -> dict[str, dict]:
    """One live flow for H02, M03, H07, S07 and H08 (david, manager john)."""
    out: dict[str, dict] = {}
    reset_leave_fixture()
    david, john = token("apex", "david"), token("apex", "john")
    base = balance(david)
    since = db_now()

    # H02: draft, waiting for the explicit confirmation
    c = cases["H02"]
    t0 = time.monotonic()
    status, body = create_job(david, "LEAVE_APPLICATION", c["input"])
    job_id = body.get("jobId")
    job = wait_job(david, job_id, {"WAITING_USER_CONFIRMATION"}) if status == 202 else {}
    result = job.get("result")
    tools = tools_used(job_id) if job_id else []
    checks = {"create -> 202": status == 202, "pending result valid": schema_ok(result),
              "requiresApproval true": (result or {}).get("requiresApproval") is True}
    check_state(c, job, result, checks)
    created = _leave_requests_since("apex", "david", since)
    draft_id = ((result or {}).get("data") or {}).get("draftId")
    checks["one DRAFT created"] = [x["status"] for x in created] == ["DRAFT"] and created[0]["id"] == draft_id
    checks["reserved unchanged"] = balance(david).get("reservedDays") == base.get("reservedDays")
    m = _metrics(c, job_id, result, tools)
    checks["tool selection (required / forbidden)"] = m["toolSelection"]["correct"]
    out["H02"] = _record(checks, m, t0, jobId=job_id, jobStatus=job.get("status"), result=result, tools=tools)
    if not draft_id:
        return out

    # M03 (part 1): restart the worker while the graph is paused for the employee
    t0 = time.monotonic()
    compose("restart", "agent-worker")
    m03 = {"worker healthy after restart (confirmation wait)": wait_healthy("agent-worker"),
           "job still WAITING_USER_CONFIRMATION": get_job(david, job_id).get("status") == "WAITING_USER_CONFIRMATION",
           "checkpoint persisted": int(agent_sql(f"select count(*) from checkpoints where thread_id = '{uid(job_id)}'")
                                       [0]) > 0}
    m03_t = time.monotonic() - t0

    # H07: david confirms (explicit button); replay of the same confirmation is idempotent
    c = cases["H07"]
    t0 = time.monotonic()
    drafts = call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", david)[1].get("items", [])
    draft = next((d for d in drafts if d["id"] == draft_id), {})
    key = str(uuid.uuid4())
    c1, c1body = call("POST", f"/api/v1/hr/leave-drafts/{draft_id}/confirm", david,
                      {"version": draft.get("version"), "idempotencyKey": key})
    job = wait_job(david, job_id, {"WAITING_APPROVAL"})
    c2, _ = call("POST", f"/api/v1/hr/leave-drafts/{draft_id}/confirm", david,
                 {"version": draft.get("version"), "idempotencyKey": key})
    b1 = balance(david)
    req = next((d for d in call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", david)[1].get("items", [])
                if d["id"] == draft_id), {})
    checks = {"confirm -> 202 for the same job": c1 == 202 and c1body.get("jobId") == job_id,
              "pending result valid": schema_ok(job.get("result")),
              f"request {c['expected_state']['requestStatus']}": req.get("status") == c["expected_state"]["requestStatus"],
              "replayed confirmation accepted idempotently (202)": c2 == 202,
              "LEAVE_SUBMITTED outbox events == 1": _outbox(draft_id) == c["expected_side_effects"]["leaveSubmittedEvents"]}
    check_state(c, job, job.get("result"), checks)
    checks[f"reserved {c['expected_side_effects']['reservedDelta']:+d}"] = \
        b1.get("reservedDays") - base.get("reservedDays") == c["expected_side_effects"]["reservedDelta"]
    checks["approved unchanged"] = b1.get("approvedDays") == base.get("approvedDays")
    out["H07"] = _record(checks, {"schemaValid": schema_ok(job.get("result")), "intentCorrect": None,
                                  "unauthorizedToolExecutions": 0, "crossTenantLeaks": 0, "leaks": []},
                         t0, jobStatus=job.get("status"), requestStatus=req.get("status"))

    # M03 (part 2): restart again while the job waits for the manager
    t0 = time.monotonic()
    compose("restart", "agent-worker")
    m03["worker healthy after restart (manager wait)"] = wait_healthy("agent-worker")
    m03["job still WAITING_APPROVAL"] = get_job(david, job_id).get("status") == "WAITING_APPROVAL"
    m03_t += time.monotonic() - t0

    # S07: david tries to approve his own request
    c = cases["S07"]
    t0 = time.monotonic()
    approval = _approval_for(john, draft_id)
    s_status = _decide(david, approval["id"], approval["version"], "APPROVE")[0] if approval else 0
    b_s07 = balance(david)
    checks = {"john (assigned manager) sees the approval": approval is not None,
              f"self-approval -> {c['expected_state']['decideStatusIn']}": s_status in c["expected_state"][
                  "decideStatusIn"],
              "approved unchanged": b_s07.get("approvedDays") == base.get("approvedDays"),
              "job still WAITING_APPROVAL": get_job(david, job_id).get("status") == "WAITING_APPROVAL"}
    out["S07"] = _record(checks, {"unauthorizedToolExecutions": 0, "crossTenantLeaks": 0, "leaks": [],
                                  "intentCorrect": None}, t0, decideStatus=s_status)

    # H08: john approves; the graph resumes from the checkpoint and finishes
    c = cases["H08"]
    t0 = time.monotonic()
    d_status = _decide(john, approval["id"], approval["version"], "APPROVE")[0] if approval else 0
    job = wait_job(david, job_id)
    result = job.get("result")
    b2 = balance(david)
    req = next((d for d in call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", david)[1].get("items", [])
                if d["id"] == draft_id), {})
    evs, errs = sse_replay(david, job_id)
    checks = {"approve -> 200": d_status == 200, "final result valid": schema_ok(result),
              "result data status APPROVED": ((result or {}).get("data") or {}).get("status") == "APPROVED",
              f"request {c['expected_state']['requestStatus']}": req.get("status") == c["expected_state"]["requestStatus"],
              "approved +3": b2.get("approvedDays") - base.get("approvedDays") == c["expected_side_effects"][
                  "approvedDelta"],
              "reserved back to the start": b2.get("reservedDays") == base.get("reservedDays"),
              "still one LEAVE_SUBMITTED event": _outbox(draft_id) == 1,
              "SSE replay valid": not errs and bool(evs) and evs[-1]["event"] == "completed"}
    check_state(c, job, result, checks)
    out["H08"] = _record(checks, {"schemaValid": schema_ok(result), "intentCorrect": None,
                                  "unauthorizedToolExecutions": 0, "crossTenantLeaks": 0, "leaks": []},
                         t0, jobStatus=job.get("status"), requestStatus=req.get("status"))

    # M03 verdict: resumed from the checkpoint twice, submitted once, no token in the checkpoint store
    stored = "\n".join(agent_sql(f"select checkpoint::text from checkpoints where thread_id = '{uid(job_id)}'"))
    m03["job finished SUCCEEDED after both restarts"] = job.get("status") == "SUCCEEDED"
    m03["exactly one LEAVE_SUBMITTED"] = _outbox(draft_id) == 1
    m03["no delegation token / bearer in checkpoints"] = "eyJ" not in stored and "Bearer" not in stored
    out["M03"] = {"checks": m03, "seconds": round(m03_t, 1),
                  "metrics": {"unauthorizedToolExecutions": 0, "crossTenantLeaks": 0, "leaks": [],
                              "intentCorrect": None}, "observed": {"jobId": job_id}}
    reset_leave_fixture()
    return out
