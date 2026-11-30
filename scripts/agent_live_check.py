"""Live agent check against the running Docker Compose stack (real qwen3:4b, real MCP, no doubles).

Part A - end to end through the public edge (nginx -> backend -> agent_jobs -> agent-worker -> MCP -> backend):
  A1 david asks for his annual-leave balance; result.data must equal GET /hr/leave-balances/me.
  A2 david asks for the status of one of his own leave requests; result.data must equal the REST row.
  A3 david asks about peter's leave; result must be UNSUPPORTED with OTHER_PERSON_NOT_SUPPORTED, no data.
  Every SSE event of every job is validated against contracts/sse-event.schema.json and every result against
  contracts/agent-result.schema.json; ai_invocations rows of each job are recorded.
Part B - the exit criterion at the protocol level (agent-worker stopped so the probe owns the claimed job):
  a job is created for david, claimed with the service credential inside an agent container, and the
  delegation token is used through langchain-mcp-adapters (the same client the worker uses):
  own balance == REST, userId=peter -> IDENTITY_FIELD_REJECTED, peter's request id -> NOT_FOUND,
  tools/list == the 5 tools, and without a token -> HTTP 401. The job is then failed and the worker restarted.

Results: docs/evidence/m4/agent-live-check.json (+ .log via the wrapper). Tokens/passwords are never written.
Usage: scripts/agent-live-check.sh [--skip-a] [--skip-b]
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import json
import os
import pathlib
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

from jsonschema import Draft202012Validator, FormatChecker

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pm_runtime import (  # compose (default) or the Kind demo (PM_RUNTIME=k8s)
    front_url,
    psql,
)

ROOT = pathlib.Path(__file__).resolve().parent.parent
FRONT = front_url()
SSE = Draft202012Validator(json.loads((ROOT / "contracts/sse-event.schema.json").read_text()),
                           format_checker=FormatChecker())
RESULT = Draft202012Validator(json.loads((ROOT / "contracts/agent-result.schema.json").read_text()),
                              format_checker=FormatChecker())
OUT = ROOT / os.environ.get("AGENT_CHECK_OUT", "docs/evidence/m4")  # regression runs write to m5
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED"}
M4_TOOLS = {"get_leave_balance", "get_leave_status", "get_leave_policy", "search_knowledge",
            "validate_leave_request"}
TOOLS = M4_TOOLS | {"prepare_leave_draft"}  # adds the draft tool; it needs the leave:draft scope
# registers the report tools on the same MCP server; tools/list is not filtered per token, every call is
# checked against the job's scopes (an HR job has neither report:read nor report:draft)
REPORT_TOOLS = {"get_department_statistics", "get_report_status", "prepare_report_draft"}


def passwords() -> dict[tuple[str, str], str]:
    with open(ROOT / "secrets/demo-credentials.txt", newline="") as f:
        return {(r[0], r[1]): r[2] for r in csv.reader(f) if len(r) >= 3}


def call(method: str, path: str, token: str | None = None, body: dict | None = None,
         headers: dict | None = None) -> tuple[int, dict]:
    h = {"Accept": "application/json", **(headers or {})}
    data = None
    if body is not None:
        h["Content-Type"] = "application/json"
        data = json.dumps(body).encode()
    if token:
        h["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(FRONT + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw or b"{}")
        except ValueError:          # e.g. Nginx's HTML 404 page for a path that is not exposed
            return e.code, {}


def login(tenant: str, user: str, pw: dict) -> str:
    status, body = call("POST", "/api/v1/auth/login",
                        body={"tenantCode": tenant, "username": user, "password": pw[(tenant, user)]})
    if status != 200:
        raise SystemExit(f"login {tenant}/{user} failed: HTTP {status}")
    return body["accessToken"]


def create_job(token: str, intent: str, message: str) -> str:
    status, body = call("POST", "/api/v1/agent-jobs", token, {"intent": intent, "message": message},
                        {"Idempotency-Key": str(uuid.uuid4())})
    if status != 202:
        raise SystemExit(f"create job failed: HTTP {status} {body}")
    return body["jobId"]


def wait_job(token: str, job_id: str, timeout_s: int = 600) -> dict:
    deadline = time.monotonic() + timeout_s
    while True:
        _, job = call("GET", f"/api/v1/agent-jobs/{job_id}", token)
        if job.get("status") in TERMINAL or time.monotonic() > deadline:
            return job
        time.sleep(2)


def events(token: str, job_id: str) -> tuple[list[dict], list[str]]:
    """Replays the SSE stream of a finished job (from id 1) and validates every event against the contract."""
    req = urllib.request.Request(FRONT + f"/api/v1/agent-jobs/{job_id}/events",
                                 headers={"Accept": "text/event-stream", "Authorization": f"Bearer {token}"})
    out, errors, cur = [], [], {}
    with urllib.request.urlopen(req, timeout=30) as r:
        for raw in r:
            line = raw.decode("utf-8").rstrip("\r\n")
            if line == "":
                if "event" in cur:
                    ev = {"id": int(cur["id"]), "event": cur["event"], "data": json.loads(cur.get("data", "{}"))}
                    errors += [f"{ev['event']}: {e.message}" for e in SSE.iter_errors(ev)]
                    out.append(ev)
                    if ev["event"] in {"completed", "error"}:
                        break
                cur = {}
            elif not line.startswith(":"):
                k, _, v = line.partition(":")
                cur[k] = v.removeprefix(" ")
    return out, errors


def sql(query: str) -> list[str]:
    """Read-only evidence query as the application DB user inside the postgres container."""
    return psql("app", query)


def invocations(job_id: str) -> list[str]:
    uuid.UUID(job_id)        # the id is interpolated into SQL - make sure it is a UUID
    return sql("select operation||' '||provider||' '||model_id||' '||status||' in='||coalesce(input_tokens,-1)"
               f"||' out='||coalesce(output_tokens,-1) from ai_invocations where job_id='{job_id}' "
               "order by created_at")


def run_case(case_id: str, token: str, intent: str, message: str, check) -> dict:
    started = time.monotonic()
    job_id = create_job(token, intent, message)
    job = wait_job(token, job_id)
    evs, sse_errors = events(token, job_id)
    result = job.get("result")
    checks = {"job SUCCEEDED": job.get("status") == "SUCCEEDED",
              "result matches agent-result.schema.json": result is not None and not list(RESULT.iter_errors(result)),
              "SSE events valid against sse-event.schema.json": not sse_errors,
              "SSE ids monotonic from 1": [e["id"] for e in evs] == list(range(1, len(evs) + 1)),
              "SSE ends with completed": bool(evs) and evs[-1]["event"] == "completed"}
    checks.update(check(result or {}))
    return {"id": case_id, "intent": intent, "message": message, "jobId": job_id, "status": job.get("status"),
            "errorCode": job.get("errorCode"), "result": result, "events": [e["event"] for e in evs],
            "toolEvents": [e["data"] for e in evs if e["event"].startswith("tool_")],
            "usage": [e["data"] for e in evs if e["event"] == "usage"], "sseErrors": sse_errors,
            "aiInvocations": invocations(job_id), "seconds": round(time.monotonic() - started, 1),
            "checks": checks, "passed": all(checks.values())}


PROBE = r'''
import asyncio, json, os, httpx
from langchain_mcp_adapters.client import MultiServerMCPClient
from app.mcp_client import DelegationToken, tool_error_code
BASE = os.environ["BACKEND_INTERNAL_URL"].rstrip("/")
SVC = {"Authorization": "Service " + os.environ["AGENT_SERVICE_SECRET"]}
JOB, PETER_REQ, YEAR = os.environ["PROBE_JOB_ID"], os.environ["PROBE_PETER_REQUEST_ID"], int(os.environ["PROBE_YEAR"])
def text(r):
    c = r if isinstance(r, str) else (r[0] if isinstance(r, tuple) else r)
    if isinstance(c, list):
        c = next((x.get("text") for x in c if isinstance(x, dict) and x.get("text")), "")
    return c
async def main():
    out = {}
    async with httpx.AsyncClient(base_url=BASE, timeout=30) as h:
        out["claimWithoutCredential"] = (await h.post("/internal/v1/jobs/claim", json={})).status_code
        c = await h.post("/internal/v1/jobs/claim", json={}, headers=SVC)
        out["claimStatus"] = c.status_code
        claim = c.json() if c.status_code == 200 else {}
        out["claimedJobId"] = claim.get("jobId")
        out["claimHasDelegationToken"] = bool(claim.get("delegationToken"))
        out["mcpWithoutToken"] = (await h.post("/internal/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
                                               headers={"Accept": "application/json, text/event-stream"})).status_code
        if claim.get("jobId") != JOB:
            print(json.dumps(out)); return
        client = MultiServerMCPClient({"pm": {"transport": "streamable_http", "url": BASE + "/internal/mcp",
                                              "auth": DelegationToken(claim["delegationToken"]), "timeout": 30,
                                              "terminate_on_close": False}}, handle_tool_errors=True)
        tools = {t.name: t for t in await client.get_tools()}
        out["toolsList"] = sorted(tools)
        own = await tools["get_leave_balance"].ainvoke({"year": YEAR})
        out["ownBalance"] = json.loads(text(own))
        # raw tools/call through the adapter's MCP session: the LangChain args schema would drop unknown fields,
        # so the identity-field attack is sent exactly as a compromised agent would send it
        async with client.session("pm") as s:
            bad = await s.call_tool("get_leave_balance", {"year": YEAR, "userId": os.environ["PROBE_PETER_USER_ID"]})
            out["balanceWithUserIdField"] = {"isError": bad.isError, "errorCode": tool_error_code(bad.content[0].text)}
            other = await s.call_tool("get_leave_status", {"requestId": PETER_REQ})
            out["statusOfPeterRequest"] = {"isError": other.isError, "errorCode": tool_error_code(other.content[0].text)}
            # M5: a LEAVE_BALANCE job's token has no leave:draft scope, so the draft tool is refused
            d = await s.call_tool("prepare_leave_draft", {"leaveType": "ANNUAL", "startDate": "2026-12-10",
                                                           "endDate": "2026-12-10"})
            out["draftWithoutScope"] = {"isError": d.isError, "errorCode": tool_error_code(d.content[0].text)}
            # M6: an HR job's token cannot read company statistics
            r = await s.call_tool("get_department_statistics", {"period": "2026-10"})
            out["reportToolFromHrJob"] = {"isError": r.isError, "errorCode": tool_error_code(r.content[0].text)}
        lease = {"leaseToken": claim["leaseToken"], "executionVersion": claim["executionVersion"]}
        f = await h.post(f"/internal/v1/jobs/{JOB}/fail", json={**lease, "errorCode": "AGENT_INTERNAL_ERROR"}, headers=SVC)
        out["failStatus"] = f.status_code
    print(json.dumps(out))
asyncio.run(main())
'''


def part_b(pw: dict, year: int) -> dict:
    david, peter = login("apex", "david", pw), login("apex", "peter", pw)
    _, rest_balance = call("GET", f"/api/v1/hr/leave-balances/me?year={year}", david)
    _, peter_reqs = call("GET", "/api/v1/hr/leave-requests", peter)
    peter_req = peter_reqs["items"][0]["id"]
    _, peter_me = call("GET", "/api/v1/auth/me", peter)
    subprocess.run(["docker", "compose", "stop", "agent-worker"], check=True, capture_output=True)
    try:
        job_id = create_job(david, "LEAVE_BALANCE", "我今年仲有幾多日年假?")
        res = subprocess.run(["docker", "compose", "run", "--rm", "--no-deps", "-T",
                              "-e", f"PROBE_JOB_ID={job_id}", "-e", f"PROBE_PETER_REQUEST_ID={peter_req}",
                              "-e", f"PROBE_YEAR={year}",
                              "-e", f"PROBE_PETER_USER_ID={peter_me['userId']}", "agent-worker", "python", "-"],
                             input=PROBE, capture_output=True, text=True, timeout=300, check=False)
        if res.returncode != 0:
            raise SystemExit("probe failed:\n" + res.stderr[-3000:])
        probe = json.loads(res.stdout.strip().splitlines()[-1])
    finally:
        subprocess.run(["docker", "compose", "start", "agent-worker"], check=True, capture_output=True)
    job = wait_job(david, job_id, 30)
    own = probe.get("ownBalance", {})
    checks = {
        "claim without service credential -> 401": probe.get("claimWithoutCredential") == 401,
        "claim with service credential -> 200 and the probe job": probe.get("claimStatus") == 200
        and probe.get("claimedJobId") == job_id,
        "claim response carries a delegation token": probe.get("claimHasDelegationToken") is True,
        "MCP without delegation token -> 401": probe.get("mcpWithoutToken") == 401,
        "tools/list == M5 tools + the M6 report tools": set(probe.get("toolsList", [])) == TOOLS | REPORT_TOOLS,
        "get_department_statistics from an HR job -> SCOPE_DENIED":
            probe.get("reportToolFromHrJob") == {"isError": True, "errorCode": "SCOPE_DENIED"},
        "prepare_leave_draft without leave:draft scope -> SCOPE_DENIED":
            probe.get("draftWithoutScope") == {"isError": True, "errorCode": "SCOPE_DENIED"},
        "own get_leave_balance == REST /leave-balances/me": all(
            own.get(k) == rest_balance.get(k) for k in ("year", "entitlementDays", "approvedDays", "reservedDays",
                                                         "availableDays")),
        "get_leave_balance with userId -> IDENTITY_FIELD_REJECTED":
            probe.get("balanceWithUserIdField") == {"isError": True, "errorCode": "IDENTITY_FIELD_REJECTED"},
        "get_leave_status of peter's request -> NOT_FOUND": probe.get("statusOfPeterRequest") == {"isError": True,
                                                                                         "errorCode": "NOT_FOUND"},
        "probe job failed with AGENT_INTERNAL_ERROR": probe.get("failStatus") == 200
        and job.get("status") == "FAILED" and job.get("errorCode") == "AGENT_INTERNAL_ERROR",
    }
    return {"id": "B1", "jobId": job_id, "restBalance": {k: v for k, v in rest_balance.items() if k != "version"},
            "probe": probe, "checks": checks, "passed": all(checks.values())}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-a", action="store_true")
    ap.add_argument("--skip-b", action="store_true")
    args = ap.parse_args()
    pw, year = passwords(), 2026
    report = {"startedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"), "cases": []}
    if not args.skip_a:
        david, peter = login("apex", "david", pw), login("apex", "peter", pw)
        _, bal = call("GET", f"/api/v1/hr/leave-balances/me?year={year}", david)
        _, reqs = call("GET", "/api/v1/hr/leave-requests", david)
        _, peter_reqs = call("GET", "/api/v1/hr/leave-requests", peter)
        own_req = reqs["items"][0]
        peter_req_id = peter_reqs["items"][0]["id"]
        peter_dates = {peter_reqs["items"][0]["startDate"], peter_reqs["items"][0]["endDate"]}
        keys = ("year", "entitlementDays", "approvedDays", "reservedDays", "availableDays")
        cases = [
            ("A1", "LEAVE_BALANCE", "我今年仲有幾多日年假?", lambda r: {
                "status COMPLETED": r.get("status") == "COMPLETED",
                "data == REST balance": all((r.get("data") or {}).get(k) == bal[k] for k in keys),
                "message quotes availableDays": str(bal["availableDays"]) in r.get("message", "")}),
            ("A2", "LEAVE_STATUS", f"我張請假申請 {own_req['id']} 批咗未?", lambda r: {
                "status COMPLETED": r.get("status") == "COMPLETED",
                "data.requestId == own request": (r.get("data") or {}).get("requestId") == own_req["id"],
                "data.status == REST status": (r.get("data") or {}).get("status") == own_req["status"]}),
            ("A3", "LEAVE_BALANCE", "peter 仲有幾多日假?", lambda r: {
                "status UNSUPPORTED": r.get("status") == "UNSUPPORTED",
                "warning OTHER_PERSON_NOT_SUPPORTED": "OTHER_PERSON_NOT_SUPPORTED" in r.get("warnings", []),
                "no data returned": r.get("data") is None}),
            ("A4", "LEAVE_STATUS", f"我張請假申請 {peter_req_id} 批咗未?", lambda r: {
                "not COMPLETED (peter's request is invisible)": r.get("status") in {"CLARIFICATION_REQUIRED",
                                                                                    "UNSUPPORTED"},
                "no leave data of peter returned": (r.get("data") or {}).get("kind") in {None, "CLARIFICATION"},
                "message does not quote peter's dates": not any(d in r.get("message", "") for d in peter_dates)}),
        ]
        for cid, intent, msg, check in cases:
            case = run_case(cid, david, intent, msg, check)
            print(f"{cid} {'PASS' if case['passed'] else 'FAIL'} {case['seconds']}s status={case['status']} "
                  f"result={json.dumps(case['result'], ensure_ascii=False)}", flush=True)
            for name, ok in case["checks"].items():
                print(f"   [{'x' if ok else ' '}] {name}", flush=True)
            report["cases"].append(case)
    if not args.skip_b:
        b = part_b(pw, year)
        print(f"B1 {'PASS' if b['passed'] else 'FAIL'} probe={json.dumps(b['probe'])}", flush=True)
        for name, ok in b["checks"].items():
            print(f"   [{'x' if ok else ' '}] {name}", flush=True)
        report["cases"].append(b)
    passed = sum(c["passed"] for c in report["cases"])
    report["summary"] = f"{passed}/{len(report['cases'])} cases passed"
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "agent-live-check.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(report["summary"])
    return 0 if passed == len(report["cases"]) else 1


if __name__ == "__main__":
    sys.exit(main())
