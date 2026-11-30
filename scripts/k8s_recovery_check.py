"""Live pod recovery check on the Kind demo.

The same assertions as the compose recovery check (scripts/recovery_check.py), but the worker is disrupted
the Kubernetes way. Real model, real MCP, real PostgreSQL checkpointer - no doubles.

  K1 Lease recovery   (one run, mid-job) a LEAVE_BALANCE job runs; as soon as its first checkpoint exists the
                      agent-worker container is SIGKILLed through the node's container runtime (a real crash: no SIGTERM, no
                      cleanup); the kubelet restarts the container in place. Spring's recovery sweep re-queues
                      the job after the 180 s lease (LEASE_EXPIRED) and the worker resumes it as attempt 2.
  K3 Checkpoint x10 (case M03, "Checkpoint 10/10") ten times: the HR agent drafts a 2-day leave
                      request and PAUSES at the confirmation interrupt (state only in the PostgreSQL checkpoint);
                      while it is paused the worker pod is disrupted (odd runs: `kubectl delete pod` - graceful
                      SIGTERM, the Deployment creates a NEW pod; even runs: SIGKILL of the container - in-place
                      restart with restartCount + 1); david confirms; the replacement worker must log
                      "resuming job_id=... after ..." (only possible after loading the stored interrupt) and the
                      thread must gain checkpoints; the job resumes from the checkpoint to WAITING_APPROVAL with
                      exactly one submitted request, one LEAVE_SUBMITTED event and reserved +2. A replayed
                      confirmation (same idempotency key) is accepted without a second submission. The run's data
                      is then removed (TEST-ONLY restore, as in the checks).

Results: docs/evidence/m9/k8s-recovery-check.json. Tokens / passwords are never written.
Usage: PM_RUNTIME=k8s PM_FRONT_URL=http://127.0.0.1:3080 scripts/k8s-recovery-check.sh [--runs 10] [--skip-k1]
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import subprocess
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_leave_check import balance, confirm, outbox_count, wait_status
from agent_live_check import (
    RESULT,
    ROOT,
    call,
    create_job,
    login,
    passwords,
    sql,
    wait_job,
)
from agent_resume_check import agent_sql
from n8n_workflow_check import restore_david
from pm_runtime import K8S_NAMESPACE, K8S_POSTGRES_POD, RUNTIME

OUT = ROOT / "docs/evidence/m9"
NODE = os.environ.get("PM_KIND_NODE", "peoplemind-control-plane")
WORKER = "app.kubernetes.io/name=agent-worker"


def kubectl(*args: str, check: bool = True) -> str:
    return subprocess.run(["kubectl", "-n", K8S_NAMESPACE, *args], capture_output=True, text=True,
                          check=check).stdout.strip()


def worker_pod() -> dict:
    """The single running agent-worker pod (name, uid, container id, restart count, ready)."""
    pods = json.loads(kubectl("get", "pods", "-l", WORKER, "-o", "json"))["items"]
    live = [p for p in pods if not p["metadata"].get("deletionTimestamp")]
    if len(live) != 1:
        return {}
    p = live[0]
    cs = next((c for c in p["status"].get("containerStatuses", []) if c["name"] == "agent-worker"), {})
    return {"name": p["metadata"]["name"], "uid": p["metadata"]["uid"],
            "containerId": cs.get("containerID", "").removeprefix("containerd://"),
            "restarts": cs.get("restartCount", 0), "ready": bool(cs.get("ready"))}


def container_pid(container_id: str) -> str:
    """Host PID (inside the Kind node) of a container, via the node's CRI (crictl)."""
    return subprocess.run(["docker", "exec", NODE, "crictl", "inspect", "--output", "go-template",
                           "--template", "{{.info.pid}}", container_id],
                          capture_output=True, text=True, check=True).stdout.strip()


def sigkill(pid: str) -> None:
    if not pid.isdigit() or int(pid) <= 1:
        raise RuntimeError(f"refusing to kill pid {pid!r}")
    subprocess.run(["docker", "exec", NODE, "kill", "-KILL", pid], check=True, capture_output=True)


def wait_worker(pred, timeout_s: int = 300) -> dict:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        p = worker_pod()
        if p and p["ready"] and pred(p):
            return p
        time.sleep(2)
    return {}


def disrupt(mode: str) -> tuple[dict, dict]:
    """delete: graceful pod deletion -> new pod; sigkill: container SIGKILL -> in-place restart."""
    before = worker_pod()
    if mode == "delete":
        kubectl("delete", "pod", before["name"], "--wait=false")
        after = wait_worker(lambda p: p["uid"] != before["uid"])
    else:
        sigkill(container_pid(before["containerId"]))
        after = wait_worker(lambda p: p["uid"] == before["uid"] and p["restarts"] > before["restarts"])
    return before, after


def mine_in_window(token: str) -> list[dict]:
    """david's requests overlapping the n8n-check window 2026-12-14..18 (the window restore_david cleans)."""
    _, page = call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", token)
    return [r for r in page.get("items", []) if r["startDate"] <= "2026-12-18" and r["endDate"] >= "2026-12-14"]


def k1_lease_recovery(pw: dict) -> dict:
    t0 = time.monotonic()
    david = login("apex", "david", pw)
    _, rest = call("GET", "/api/v1/hr/leave-balances/me?year=2026", david)
    before = worker_pod()
    pid = container_pid(before["containerId"])  # resolved up front: with a warm model the job takes ~9 s
    job_id = create_job(david, "LEAVE_BALANCE", "我今年仲有幾多日年假? k8s-resume-check")
    uuid.UUID(job_id)
    # wait for the job's first checkpoint inside the postgres pod (password from the pod's own environment)
    loop = ('export PGPASSWORD="$AGENT_DB_PASSWORD"; for i in $(seq 1 1200); do '
            'n=$(psql -h 127.0.0.1 -U "$AGENT_DB_USER" -d "$AGENT_DB_NAME" -tAc '
            '"select count(*) from checkpoints where thread_id = \'$1\'"); '
            '[ "$n" != 0 ] && exit 0; sleep 0.1; done; exit 1')
    waited = subprocess.run(["kubectl", "-n", K8S_NAMESPACE, "exec", K8S_POSTGRES_POD, "-c", "postgres", "--",
                             "sh", "-c", loop, "sh", job_id], capture_output=True, text=True, check=False)
    if waited.returncode != 0:
        return {"id": "K1", "jobId": job_id, "checks": {"checkpoint appeared": False}, "passed": False}
    now = worker_pod()
    if now.get("containerId") != before["containerId"]:  # container replaced while waiting: never kill a stale PID
        return {"id": "K1", "jobId": job_id, "checks": {"same worker container at kill time": False},
                "passed": False}
    sigkill(pid)
    killed_at = dt.datetime.now(dt.UTC)
    state = sql(f"select status||' attempt='||attempt_count from agent_jobs where id = '{job_id}'")[0]
    after = wait_worker(lambda p: p["uid"] == before["uid"] and p["restarts"] > before["restarts"])
    job = wait_job(david, job_id, timeout_s=600)
    logs = kubectl("logs", f"pod/{before['name']}", "-c", "agent-worker",
                   f"--since-time={killed_at.isoformat(timespec='seconds')}", check=False)
    lines = [ln for ln in logs.splitlines() if job_id in ln]
    attempts = sql(f"select attempt_count||' '||coalesce(error_code,'-') from agent_jobs where id = '{job_id}'")[0]
    result = job.get("result") or {}
    data = result.get("data") or {}
    stored = "\n".join(agent_sql(f"select checkpoint::text from checkpoints where thread_id = '{job_id}'"))
    checks = {
        "job RUNNING when the container was killed": state.startswith("RUNNING"),
        "container restarted in place (restartCount + 1)": bool(after),
        "job SUCCEEDED": job.get("status") == "SUCCEEDED",
        "result valid against agent-result.schema.json": not list(RESULT.iter_errors(result)),
        "attempt 2 after lease recovery": attempts.startswith("2 "),
        "worker resumed from the checkpoint": any("resuming job_id=" + job_id in ln and "attempt=2" in ln
                                                  for ln in lines),
        "result.data == REST balance": all(data.get(k) == rest.get(k) for k in
                                           ("year", "entitlementDays", "approvedDays", "reservedDays",
                                            "availableDays")),
        "no token / raw message in checkpoints": "eyJ" not in stored and "Bearer" not in stored
        and "k8s-resume-check" not in stored,
    }
    return {"id": "K1", "jobId": job_id, "seconds": round(time.monotonic() - t0, 1),
            "killToResultSeconds": round((dt.datetime.now(dt.UTC) - killed_at).total_seconds()),
            "jobAtKill": state, "attemptAndLastErrorCode": attempts, "workerLogLines": lines,
            "restartCount": {"before": before["restarts"], "after": after.get("restarts")},
            "checks": checks, "passed": all(checks.values())}


def k3_once(run: int, pw: dict) -> dict:
    t0 = time.monotonic()
    david = login("apex", "david", pw)  # fresh token per run (30 min TTL)
    restore_david()
    base = balance(david)
    job_id = create_job(david, "LEAVE_APPLICATION", "幫我申請 2026-12-15 至 2026-12-16 的年假")
    waiting = wait_status(david, job_id, {"WAITING_USER_CONFIRMATION"})
    data = (waiting.get("result") or {}).get("data") or {}
    draft = next((r for r in mine_in_window(david) if r["id"] == data.get("draftId")), {})
    cps_before = int(agent_sql(f"select count(*) from checkpoints where thread_id = '{uuid.UUID(job_id)}'")[0])
    mode = "delete" if run % 2 else "sigkill"
    pod_before, pod_after = disrupt(mode)
    still = wait_status(david, job_id, {"WAITING_USER_CONFIRMATION"}, timeout_s=5)
    key = str(uuid.uuid4())
    c1, c1body = confirm(david, draft, key) if draft else (0, {})
    final = wait_status(david, job_id, {"WAITING_APPROVAL", "FAILED"})
    cps_after = int(agent_sql(f"select count(*) from checkpoints where thread_id = '{uuid.UUID(job_id)}'")[0])
    # the replacement worker logs this line only after it loaded the stored interrupt (worker.py: no snapshot ->
    # CheckpointMissing, no pending interrupt -> a different line), so it proves the resume used the checkpoint
    worker_log = kubectl("logs", f"pod/{pod_after.get('name')}", "-c", "agent-worker", check=False) if pod_after else ""
    resumed_lines = [ln for ln in worker_log.splitlines() if f"resuming job_id={job_id} after" in ln]
    c2, _ = confirm(david, draft, key) if draft else (0, {})
    b1 = balance(david)
    live = [r for r in mine_in_window(david) if r["startDate"] == "2026-12-15" and r["status"] != "CANCELLED"]
    attempts = sql(f"select attempt_count from agent_jobs where id = '{uuid.UUID(job_id)}'")[0]
    disruption_ok = bool(pod_after) and (
        pod_after["uid"] != pod_before["uid"] if mode == "delete"
        else pod_after["restarts"] == pod_before["restarts"] + 1)
    checks = {
        "draft waiting for confirmation (2 working days)": waiting.get("status") == "WAITING_USER_CONFIRMATION"
        and data.get("workingDays") == 2 and bool(draft),
        "checkpoint stored before the disruption": cps_before > 0,
        ("new worker pod Ready" if mode == "delete" else "container restarted in place, Ready"): disruption_ok,
        "job still WAITING_USER_CONFIRMATION after the disruption":
            still.get("status") == "WAITING_USER_CONFIRMATION",
        "confirm -> 202 + same jobId": c1 == 202 and c1body.get("jobId") == job_id,
        "resumed to WAITING_APPROVAL": final.get("status") == "WAITING_APPROVAL",
        "replacement worker resumed from the stored interrupt": len(resumed_lines) == 1,
        "checkpoint thread continued (more checkpoints after the resume)": cps_after > cps_before,
        "replayed confirmation accepted idempotently": c2 == 202,
        "exactly one submitted request": len(live) == 1 and live[0]["status"] == "PENDING_APPROVAL",
        "exactly one LEAVE_SUBMITTED event": outbox_count(draft["id"]) == 1 if draft else False,
        "reserved +2": b1.get("reservedDays") == base.get("reservedDays") + 2,
    }
    out = {"run": run, "mode": mode, "jobId": job_id, "attempt": attempts, "checkpointsBeforeDisruption": cps_before,
           "checkpointsAfterResume": cps_after, "workerResumeLogLines": resumed_lines,
           "pod": {"before": pod_before.get("name"), "after": pod_after.get("name"),
                   "restartsBefore": pod_before.get("restarts"), "restartsAfter": pod_after.get("restarts")},
           "seconds": round(time.monotonic() - t0, 1), "checks": checks, "passed": all(checks.values())}
    out["restore"] = restore_david()
    print(f"  K3 run {run} ({mode}): {'PASS' if out['passed'] else 'FAIL'} {out['seconds']} s "
          + str([k for k, v in checks.items() if not v]), flush=True)
    return out


def main() -> int:
    if RUNTIME != "k8s":
        print("set PM_RUNTIME=k8s (this check drives the Kind demo)")
        return 2
    ap = argparse.ArgumentParser()
    ap.add_argument("--runs", type=int, default=10)
    ap.add_argument("--skip-k1", action="store_true")
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    pw = passwords()
    result: dict = {"startedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"), "runtime": "kind",
                    "node": NODE, "namespace": K8S_NAMESPACE}
    if not args.skip_k1:
        result["K1"] = k1_lease_recovery(pw)
        print(f"K1 lease recovery: {'PASS' if result['K1']['passed'] else 'FAIL'} {result['K1']['checks']}",
              flush=True)
    runs = [k3_once(i, pw) for i in range(1, args.runs + 1)]
    result["K3"] = {"runs": runs, "passedRuns": sum(r["passed"] for r in runs), "totalRuns": len(runs),
                    "passed": bool(runs) and all(r["passed"] for r in runs)}  # --runs 0 is not a pass
    print(f"K3 checkpoint resume: {result['K3']['passedRuns']}/{result['K3']['totalRuns']}")
    result["finishedAt"] = dt.datetime.now(dt.UTC).isoformat(timespec="seconds")
    result["passed"] = all(result[k]["passed"] for k in ("K1", "K3") if k in result)
    (OUT / "k8s-recovery-check.json").write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n")
    print("RESULT", "PASS" if result["passed"] else "FAIL")
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
