"""Live recovery check (Retry / Lease / Outbox recovery) on the running stack.

Real model, real MCP, real PostgreSQL checkpointer, real n8n - no doubles.

  R1 Lease recovery   scripts/agent_resume_check.py: the agent-worker is SIGKILLed while a job runs; Spring's
                      recovery sweep re-queues it after the lease expires (LEASE_EXPIRED) and the worker resumes
                      from the checkpoint as attempt 2. Additionally: job_recovery_total increases in Prometheus.
  R2 Outbox retry     n8n is paused (a hung dependency); a leave submission's LEAVE_SUBMITTED delivery times out
                      and is rescheduled with back-off (FAILED, attempt 1, workflow_delivery_failures_total +1);
                      n8n is unpaused and the next attempt delivers it; the manager gets exactly one notification.
  R3 Checkpoint x10 ten times: the HR agent drafts a 2-day leave
                      request and waits for the user's confirmation; the worker is restarted (odd runs: docker
                      restart / SIGTERM, even runs: SIGKILL + start); david confirms; the job resumes from the
                      checkpoint to WAITING_APPROVAL with exactly one submitted request, one LEAVE_SUBMITTED
                      event and reserved +2. A replayed confirmation (same idempotency key) is accepted without a
                      second submission. The run's data is then removed (TEST-ONLY restore, as in the n8n check).

Results: docs/evidence/m8/recovery-check.json. Tokens / passwords are never written.
Usage: scripts/recovery-check.sh [--runs 10] [--skip-r1] [--skip-r2]
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import math
import os
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_leave_check import balance, confirm, outbox_count, wait_status
from agent_live_check import ROOT, call, create_job, login, passwords, sql
from agent_resume_check import agent_sql
from n8n_workflow_check import recipients_of, restore_david, submit, wait_event

OUT = ROOT / "docs/evidence/m8"
PROM = "http://127.0.0.1:9090"


def compose(*args: str) -> None:
    subprocess.run(["docker", "compose", *args], check=True, capture_output=True)


def prom_sum(expr: str) -> float:
    url = f"{PROM}/api/v1/query?query={urllib.parse.quote(expr)}"
    try:
        with urllib.request.urlopen(url, timeout=10) as r:
            res = json.loads(r.read())["data"]["result"]
    except OSError:
        return float("nan")
    return sum(float(x["value"][1]) for x in res)


def wait_scrape() -> None:
    time.sleep(20)  # one 15 s scrape interval + margin


def healthy(service: str, timeout_s: int = 180) -> bool:
    cid = subprocess.run(["docker", "compose", "ps", "-q", service], capture_output=True, text=True, check=False).stdout.strip()
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        s = subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", cid], capture_output=True,
                           text=True, check=False).stdout.strip()
        if s == "healthy":
            return True
        time.sleep(2)
    return False


def r1_lease_recovery() -> dict:
    before = prom_sum("sum(job_recovery_total)")
    t0 = time.monotonic()
    env = {**os.environ, "AGENT_CHECK_OUT": "docs/evidence/m8"}
    result_file = OUT / "agent-resume-check.json"
    result_file.unlink(missing_ok=True)  # never read a previous run's result
    res = subprocess.run([sys.executable, str(ROOT / "scripts/agent_resume_check.py")], env=env, cwd=ROOT,
                         capture_output=True, text=True, check=False)
    report = json.loads(result_file.read_text()) if result_file.exists() else {}
    wait_scrape()
    after = prom_sum("sum(job_recovery_total)")
    checks = {"agent_resume_check exited 0": res.returncode == 0,
              "agent_resume_check wrote its checks": bool(report.get("checks")),
              **report.get("checks", {}), "job_recovery_total increased": after > (0 if math.isnan(before) else before)}
    return {"id": "R1", "seconds": round(time.monotonic() - t0, 1), "jobId": report.get("jobId"),
            "killToResultSeconds": report.get("seconds"), "attemptAndLastErrorCode": report.get("attemptAndLastErrorCode"),
            "jobRecoveryTotal": {"before": before, "after": after}, "checks": checks, "passed": all(checks.values())}


def r2_outbox_retry(david: str, john_tenant_user: str = "apex/john") -> dict:
    t0 = time.monotonic()
    restore = restore_david()
    before = prom_sum("sum(workflow_delivery_failures_total)")
    compose("pause", "n8n")
    paused_at = time.monotonic()
    try:
        leave = submit(david, "2026-12-17")
        failed = wait_event(leave["requestId"], "LEAVE_SUBMITTED", {"FAILED", "DEAD_LETTER"}, timeout_s=90)
    finally:
        compose("unpause", "n8n")
    paused_s = round(time.monotonic() - paused_at, 1)
    delivered = wait_event(leave["requestId"], "LEAVE_SUBMITTED", {"DELIVERED", "DEAD_LETTER"}, timeout_s=180)
    time.sleep(5)  # the n8n callback that writes the notification follows the 2xx of the webhook
    recipients = recipients_of(delivered["id"]) if delivered else []
    wait_scrape()
    after = prom_sum("sum(workflow_delivery_failures_total)")
    checks = {
        "first delivery failed while n8n was paused (FAILED, rescheduled)": bool(failed) and failed["status"] == "FAILED",
        "failure recorded with an error code": bool(failed) and bool(failed.get("error")),
        "delivered after n8n came back": bool(delivered) and delivered["status"] == "DELIVERED",
        "more than one attempt": bool(delivered) and delivered["attempts"] >= 2,
        "manager notified exactly once": recipients.count(john_tenant_user) == 1,
        "workflow_delivery_failures_total increased": after > (0 if math.isnan(before) else before),
    }
    out = {"id": "R2", "seconds": round(time.monotonic() - t0, 1), "pausedSeconds": paused_s,
           "failedState": failed and {k: failed[k] for k in ("status", "attempts", "error")},
           "finalState": delivered and {k: delivered[k] for k in ("status", "attempts", "error")},
           "recipients": recipients, "workflowDeliveryFailuresTotal": {"before": before, "after": after},
           "restoreBefore": restore, "checks": checks, "passed": all(checks.values())}
    out["restoreAfter"] = restore_david()
    return out


def mine_in_window(token: str) -> list[dict]:
    """david's requests overlapping the n8n-check window 2026-12-14..18 (the window restore_david cleans)."""
    _, page = call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", token)
    return [r for r in page.get("items", []) if r["startDate"] <= "2026-12-18" and r["endDate"] >= "2026-12-14"]


def r3_once(run: int, pw: dict) -> dict:
    t0 = time.monotonic()
    david = login("apex", "david", pw)  # fresh token per run (30 min TTL)
    restore_david()
    base = balance(david)
    job_id = create_job(david, "LEAVE_APPLICATION", "幫我申請 2026-12-15 至 2026-12-16 的年假")
    waiting = wait_status(david, job_id, {"WAITING_USER_CONFIRMATION"})
    data = (waiting.get("result") or {}).get("data") or {}
    draft = next((r for r in mine_in_window(david) if r["id"] == data.get("draftId")), {})
    cps_before = int(agent_sql(f"select count(*) from checkpoints where thread_id = '{uuid.UUID(job_id)}'")[0])
    mode = "restart" if run % 2 else "sigkill"
    if mode == "restart":
        compose("restart", "agent-worker")
    else:
        cid = subprocess.run(["docker", "compose", "ps", "-q", "agent-worker"], capture_output=True, text=True,
                             check=True).stdout.strip()
        subprocess.run(["docker", "kill", "-s", "KILL", cid], check=True, capture_output=True)
        compose("start", "agent-worker")
    worker_ok = healthy("agent-worker")
    still = wait_status(david, job_id, {"WAITING_USER_CONFIRMATION"}, timeout_s=5)
    key = str(uuid.uuid4())
    c1, c1body = confirm(david, draft, key) if draft else (0, {})
    final = wait_status(david, job_id, {"WAITING_APPROVAL", "FAILED"})
    c2, _ = confirm(david, draft, key) if draft else (0, {})
    b1 = balance(david)
    live = [r for r in mine_in_window(david) if r["startDate"] == "2026-12-15" and r["status"] != "CANCELLED"]
    attempts = sql(f"select attempt_count from agent_jobs where id = '{uuid.UUID(job_id)}'")[0]
    checks = {
        "draft waiting for confirmation (2 working days)": waiting.get("status") == "WAITING_USER_CONFIRMATION"
        and data.get("workingDays") == 2 and bool(draft),
        "checkpoint stored before the restart": cps_before > 0,
        f"worker healthy after {mode}": worker_ok,
        "job still WAITING_USER_CONFIRMATION after the restart": still.get("status") == "WAITING_USER_CONFIRMATION",
        "confirm -> 202 + same jobId": c1 == 202 and c1body.get("jobId") == job_id,
        "resumed to WAITING_APPROVAL": final.get("status") == "WAITING_APPROVAL",
        "replayed confirmation accepted idempotently": c2 == 202,
        "exactly one submitted request": len(live) == 1 and live[0]["status"] == "PENDING_APPROVAL",
        "exactly one LEAVE_SUBMITTED event": outbox_count(draft["id"]) == 1 if draft else False,
        "reserved +2": b1.get("reservedDays") == base.get("reservedDays") + 2,
    }
    out = {"run": run, "mode": mode, "jobId": job_id, "attempt": attempts, "checkpointsBeforeRestart": cps_before,
           "seconds": round(time.monotonic() - t0, 1), "checks": checks, "passed": all(checks.values())}
    out["restore"] = restore_david()
    print(f"  R3 run {run} ({mode}): {'PASS' if out['passed'] else 'FAIL'} {out['seconds']} s "
          + str([k for k, v in checks.items() if not v]))
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--runs", type=int, default=10)
    ap.add_argument("--skip-r1", action="store_true")
    ap.add_argument("--skip-r2", action="store_true")
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    pw = passwords()
    david = login("apex", "david", pw)
    result: dict = {"startedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds")}
    if not args.skip_r1:
        result["R1"] = r1_lease_recovery()
        print(f"R1 lease recovery: {'PASS' if result['R1']['passed'] else 'FAIL'} {result['R1']['checks']}")
    if not args.skip_r2:
        result["R2"] = r2_outbox_retry(david)
        print(f"R2 outbox retry: {'PASS' if result['R2']['passed'] else 'FAIL'} {result['R2']['checks']}")
    runs = [r3_once(i, pw) for i in range(1, args.runs + 1)]
    result["R3"] = {"runs": runs, "passedRuns": sum(r["passed"] for r in runs), "totalRuns": len(runs),
                    "passed": bool(runs) and all(r["passed"] for r in runs)}  # --runs 0 is not a pass
    print(f"R3 checkpoint resume: {result['R3']['passedRuns']}/{result['R3']['totalRuns']}")
    result["finishedAt"] = dt.datetime.now(dt.UTC).isoformat(timespec="seconds")
    result["passed"] = all(result[k]["passed"] for k in ("R1", "R2", "R3") if k in result)
    (OUT / "recovery-check.json").write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n")
    print("RESULT", "PASS" if result["passed"] else "FAIL")
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
