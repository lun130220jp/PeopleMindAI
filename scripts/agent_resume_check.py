"""Live crash -> lease recovery -> checkpoint resume check on the running stack.

1. david creates a LEAVE_BALANCE job; as soon as the worker has written the job's first checkpoint (the run is
   in progress) the agent-worker container is killed with SIGKILL (a real crash: no fail call, no cleanup).
2. The worker is started again. Spring's recovery sweep re-queues the job once the 180 s lease has expired
   (LEASE_EXPIRED, attempt < max) and the worker claims it as attempt 2.
3. Expected: the worker logs "resuming job_id=<id> attempt=2", the job SUCCEEDS, result.data equals
   GET /hr/leave-balances/me, the delegation token / raw message are absent from the stored checkpoints.

Real model, real MCP, real Postgres checkpointer - no doubles. Results: docs/evidence/m4/agent-resume-check.json.
Usage (from the repo root): scripts/agent-resume-check.sh
"""
from __future__ import annotations

import datetime as dt
import json
import os
import subprocess
import sys
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import (
    OUT,
    RESULT,
    call,
    create_job,
    login,
    passwords,
    sql,
    wait_job,
)
from pm_runtime import psql

MESSAGE = "我今年仲有幾多日年假? resume-check"


def agent_sql(query: str) -> list[str]:
    """Read-only query of the worker's own checkpoint DB (agent role, inside the postgres container)."""
    return psql("agent", query)


def compose(*args: str) -> None:
    subprocess.run(["docker", "compose", *args], check=True, capture_output=True)


def main() -> int:
    started = dt.datetime.now(dt.UTC)
    pw = passwords()
    david = login("apex", "david", pw)
    _, rest_annual = call("GET", "/api/v1/hr/leave-balances/me?year=2026", david)  # demo clock year
    job_id = create_job(david, "LEAVE_BALANCE", MESSAGE)
    uuid.UUID(job_id)
    report: dict = {"startedAt": started.isoformat(), "jobId": job_id, "checks": {}}

    # wait for the first checkpoint of this job, then crash the worker. The wait loop runs inside the postgres
    # container and the kill goes straight to the container id: with a warm model the whole job takes ~9 s, and the
    # regression run 1 killed a job that had already finished when polling via one `docker compose exec` per try.
    worker_id = subprocess.run(["docker", "compose", "ps", "-q", "agent-worker"], capture_output=True, text=True,
                               check=True).stdout.strip()
    env = {**os.environ}
    loop = (f"for i in $(seq 1 1200); do n=$(psql -h 127.0.0.1 -U \"$AU\" -d \"$AD\" -tAc "
            f"\"select count(*) from checkpoints where thread_id = '{job_id}'\"); "
            "[ \"$n\" != 0 ] && exit 0; sleep 0.1; done; exit 1")
    waited = subprocess.run(["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "-e", "AU", "-e", "AD", "postgres",
                             "sh", "-c", loop], env={**env, "PGPASSWORD": env["AGENT_DB_PASSWORD"],
                                                    "AU": env["AGENT_DB_USER"], "AD": env["AGENT_DB_NAME"]},
                            capture_output=True, text=True, check=False)
    if waited.returncode != 0:
        print("no checkpoint appeared within 120 s")
        return 1
    subprocess.run(["docker", "kill", "-s", "KILL", worker_id], check=True, capture_output=True)
    killed_at = dt.datetime.now(dt.UTC)
    before = agent_sql(f"select count(*) from checkpoints where thread_id = '{job_id}'")[0]
    state = sql(f"select status||' attempt='||attempt_count from agent_jobs where id = '{job_id}'")[0]
    print(f"worker killed with SIGKILL; checkpoints for job={before}; job={state}")
    report["afterKill"] = {"checkpoints": int(before), "job": state}
    compose("start", "agent-worker")

    job = wait_job(david, job_id, timeout_s=600)
    finished = dt.datetime.now(dt.UTC)
    logs = subprocess.run(["docker", "compose", "logs", "--no-log-prefix", "--since", killed_at.isoformat(),
                           "agent-worker"], check=False, capture_output=True, text=True).stdout
    lines = [ln for ln in logs.splitlines() if job_id in ln]
    attempts = sql(f"select attempt_count||' '||coalesce(error_code,'-') from agent_jobs where id = '{job_id}'")[0]
    result = job.get("result") or {}
    data = result.get("data") or {}
    stored = "\n".join(agent_sql(f"select checkpoint::text from checkpoints where thread_id = '{job_id}'"))
    token_like = "eyJ" in stored or "Bearer" in stored

    checks = {
        "job SUCCEEDED": job.get("status") == "SUCCEEDED",
        "result valid against agent-result.schema.json": not list(RESULT.iter_errors(result)),
        "attempt 2 after lease recovery": attempts.startswith("2 "),
        "worker resumed from the checkpoint": any("resuming job_id=" + job_id in ln and "attempt=2" in ln
                                                  for ln in lines),
        "result.data == REST balance": all(data.get(k) == rest_annual.get(k) for k in
                                           ("year", "entitlementDays", "approvedDays", "reservedDays",
                                            "availableDays")),
        "no token / raw message in checkpoints": not token_like and "resume-check" not in stored,
    }
    report.update({"finishedAt": finished.isoformat(), "seconds": round((finished - killed_at).total_seconds()),
                   "jobStatus": job.get("status"), "attemptAndLastErrorCode": attempts,
                   "workerLogLines": lines, "resultData": data, "checks": checks})
    for name, ok in checks.items():
        print(("PASS " if ok else "FAIL ") + name)
    for ln in lines:
        print("  log: " + ln)
    print(f"kill -> done: {report['seconds']} s; attempt/errorCode: {attempts}")
    (OUT / "agent-resume-check.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    ok = all(checks.values())
    print(("RESULT: PASS" if ok else "RESULT: FAIL") + f" ({sum(checks.values())}/{len(checks)})")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
