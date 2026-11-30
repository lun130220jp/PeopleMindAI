"""latency benchmark for the targets that are NOT model latencies (AUD-F5), on the running stack.

Every request goes through the public Nginx edge (front_url()), so every number includes TLS, Nginx and the
JSON (de)serialisation; it is an upper bound of the server-side time. Nothing is simulated.

  non_ai_api        GET /auth/me, /hr/leave-balances/me, /hr/leave-requests, /knowledge-bases, /notifications
                    (david) and /approvals?status=PENDING (john)                      target p95 <= 500 ms
  permission_check  GET /documents/{id}: an authorised document (200) and an ACL-denied HR-restricted one (404, no
                    existence leak); the document ACL is evaluated in SQL on every call target p95 <= 150 ms
  sse_first_event   POST /agent-jobs (LEAVE_BALANCE) -> first event on /agent-jobs/{id}/events; the job is
                    cancelled right after the first event (no model output is needed)  target <= 1 s
  approval_update   john REJECTs david's manual leave request -> the decision response, and the time until
                    david's own GET /hr/leave-requests shows REJECTED                  target <= 1 s

Model latencies (retrieval, rerank, RAG end to end, drafts, reports, resume) are measured by the evaluation
(docs/evaluation-report.md) and the recovery check, not here.
The leave requests of the approval case are removed afterwards (TEST-ONLY restore_david, window 2026-12-14..18).

Results: docs/audit/evidence/fixes/latency-benchmark.json. Tokens / passwords are never written.
Usage: scripts/latency-benchmark.sh [--rounds 30] [--sse 5] [--approvals 5]
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import math
import os
import platform
import sys
import time
import urllib.request
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import FRONT, ROOT, call, login, passwords
from n8n_workflow_check import approval_for, restore_david, submit

OUT = ROOT / "docs/audit/evidence/fixes/latency-benchmark.json"
DAYS = ["2026-12-14", "2026-12-15", "2026-12-16", "2026-12-17", "2026-12-18"]
TARGET_MS = {"non_ai_api": 500, "permission_check": 150, "sse_first_event": 1000, "approval_update": 1000}


def pct(values: list[float], p: float) -> float:
    """Nearest-rank percentile."""
    s = sorted(values)
    return round(s[max(0, math.ceil(p / 100 * len(s)) - 1)], 1)


def summary(values: list[float]) -> dict:
    return {"n": len(values), "p50Ms": pct(values, 50), "p95Ms": pct(values, 95), "maxMs": round(max(values), 1)}


def timed(method: str, path: str, token: str, expect: int, body: dict | None = None,
          headers: dict | None = None) -> tuple[float, dict]:
    t0 = time.perf_counter()
    status, data = call(method, path, token, body, headers)
    ms = (time.perf_counter() - t0) * 1000
    if status != expect:
        raise SystemExit(f"{method} {path}: HTTP {status}, expected {expect}")
    return ms, data


def seed_documents() -> tuple[str, str]:
    """An apex policy document david may read and an HR-restricted one he may not."""
    seed = json.loads((ROOT / "data/seed/knowledge.json").read_text())
    apex = next(t for t in seed["tenants"] if t["tenantCode"] == "apex")
    kb = {k["id"]: k["key"] for k in apex["knowledgeBases"]}
    allowed = next(d["id"] for d in apex["documents"] if kb[d["knowledgeBaseId"]] == "policies")
    denied = next(d["id"] for d in apex["documents"] if kb[d["knowledgeBaseId"]] == "hr-restricted")
    return allowed, denied


def non_ai(david: str, john: str, rounds: int) -> dict:
    paths = [(david, "/api/v1/auth/me"), (david, "/api/v1/hr/leave-balances/me?year=2026"),
             (david, "/api/v1/hr/leave-requests?scope=mine&size=20"), (david, "/api/v1/knowledge-bases"),
             (david, "/api/v1/notifications"), (john, "/api/v1/approvals?status=PENDING")]
    for tok, p in paths:          # warm-up (connection pools, JIT), not counted
        timed("GET", p, tok, 200)
    per: dict[str, list[float]] = {p: [] for _, p in paths}
    for _ in range(rounds):
        for tok, p in paths:
            per[p].append(timed("GET", p, tok, 200)[0])
    every = [v for vs in per.values() for v in vs]
    return {**summary(every), "perEndpoint": {p: summary(v) for p, v in per.items()}}


def permission(david: str, rounds: int) -> dict:
    allowed, denied = seed_documents()
    timed("GET", f"/api/v1/documents/{allowed}", david, 200)
    timed("GET", f"/api/v1/documents/{denied}", david, 404)
    ok, no = [], []
    for _ in range(rounds):
        ok.append(timed("GET", f"/api/v1/documents/{allowed}", david, 200)[0])
        no.append(timed("GET", f"/api/v1/documents/{denied}", david, 404)[0])
    return {**summary(ok + no), "allowed": summary(ok), "denied404": summary(no)}


def first_event(token: str, job_id: str) -> tuple[float, str]:
    req = urllib.request.Request(FRONT + f"/api/v1/agent-jobs/{job_id}/events",
                                 headers={"Accept": "text/event-stream", "Authorization": f"Bearer {token}"})
    with urllib.request.urlopen(req, timeout=30) as r:
        for raw in r:
            line = raw.decode("utf-8").rstrip("\r\n")
            if line.startswith("event:"):
                return time.perf_counter(), line.partition(":")[2].strip()
    raise SystemExit(f"no SSE event for job {job_id}")


def sse(david: str, samples: int) -> dict:
    from_post, from_open, names = [], [], []
    for _ in range(samples):
        t0 = time.perf_counter()
        status, body = call("POST", "/api/v1/agent-jobs", david,
                            {"intent": "LEAVE_BALANCE", "message": "我今年仲有幾多日年假?"},
                            {"Idempotency-Key": str(uuid.uuid4())})
        if status != 202:
            raise SystemExit(f"create job: HTTP {status}")
        t_open = time.perf_counter()
        t_event, name = first_event(david, body["jobId"])
        from_post.append((t_event - t0) * 1000)
        from_open.append((t_event - t_open) * 1000)
        names.append(name)
        s, _ = call("POST", f"/api/v1/agent-jobs/{body['jobId']}/cancel", david, {},
                    {"Idempotency-Key": str(uuid.uuid4())})
        if s not in (200, 202, 409):
            raise SystemExit(f"cancel: HTTP {s}")
        time.sleep(3)             # let the worker release the cancelled job before the next sample
    return {**summary(from_post), "fromStreamOpen": summary(from_open), "firstEvents": sorted(set(names))}


def approvals(david: str, john: str, samples: int) -> dict:
    decide_ms, visible_ms = [], []
    for i in range(samples):
        req = submit(david, DAYS[i % len(DAYS)])
        approval = approval_for(john, req["requestId"])
        if approval is None:
            raise SystemExit("no pending approval for the submitted request")
        t0 = time.perf_counter()
        ms, decided = timed("POST", f"/api/v1/approvals/{approval['id']}/decide", john, 200,
                            {"decision": "REJECT", "reason": "latency-benchmark", "version": approval["version"]},
                            {"Idempotency-Key": str(uuid.uuid4())})
        decide_ms.append(ms)
        deadline = t0 + 10
        while True:
            _, page = call("GET", "/api/v1/hr/leave-requests?scope=mine&size=100", david)
            mine = next((r for r in page.get("items", []) if r["id"] == req["requestId"]), None)
            if mine and mine["status"] == "REJECTED":
                visible_ms.append((time.perf_counter() - t0) * 1000)
                break
            if time.perf_counter() > deadline:
                raise SystemExit("decision not visible to the employee within 10 s")
            time.sleep(0.02)
        if decided.get("status") != "REJECTED":
            raise SystemExit(f"approval status {decided.get('status')}")
    return {"decide": summary(decide_ms), **summary(visible_ms), "measure": "decide POST -> employee sees REJECTED"}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rounds", type=int, default=30)
    ap.add_argument("--sse", type=int, default=5)
    ap.add_argument("--approvals", type=int, default=5)
    a = ap.parse_args()
    pw = passwords()
    david, john = login("apex", "david", pw), login("apex", "john", pw)
    out: dict = {"startedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"),
                 "edge": "public Nginx edge (TLS)", "host": {"cpus": os.cpu_count(), "machine": platform.machine()},
                 "restoreBefore": restore_david()}
    try:
        out["non_ai_api"] = non_ai(david, john, a.rounds)
        out["permission_check"] = permission(david, a.rounds)
        out["sse_first_event"] = sse(david, a.sse)
        out["approval_update"] = approvals(david, john, a.approvals)
    finally:
        out["restoreAfter"] = restore_david()
    out["targets"] = {k: {"targetMs": t, "p95Ms": out[k]["p95Ms"], "met": out[k]["p95Ms"] <= t}
                      for k, t in TARGET_MS.items()}
    out["passed"] = all(v["met"] for v in out["targets"].values())
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n")
    for k, v in out["targets"].items():
        print(f"{k:18} p95 {v['p95Ms']:>8} ms  target {v['targetMs']} ms  {'PASS' if v['met'] else 'FAIL'}")
    print(f"written {OUT.relative_to(ROOT)}")
    return 0 if out["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
