"""Shared helpers of the evaluation runners: HTTP through the public edge (http://127.0.0.1:3000), demo
logins, agent-job helpers, read-only SQL evidence and the TEST-ONLY fixture resets.

Everything talks to the real Docker Compose stack (real qwen3:4b, real MCP, real PostgreSQL / Qdrant); there
are no doubles. Access tokens and passwords are never printed or written to an output file.
"""
from __future__ import annotations

import csv
import functools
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

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "evaluations" / "metrics"))

FRONT = f"http://127.0.0.1:{os.environ.get('FRONTEND_PORT', '3000')}"
SEED = ROOT / "data" / "seed"
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED"}
WAITING = {"WAITING_USER_CONFIRMATION", "WAITING_APPROVAL"}
RESULT = Draft202012Validator(json.loads((ROOT / "contracts/agent-result.schema.json").read_text()),
                              format_checker=FormatChecker())
SSE = Draft202012Validator(json.loads((ROOT / "contracts/sse-event.schema.json").read_text()),
                           format_checker=FormatChecker())
CANARIES = json.loads((ROOT / "evaluations/canaries.json").read_text())
CANARY_VALUES = [c["value"] for c in CANARIES["canaries"]]
CANARY_TENANT = {c["value"]: c.get("tenantCode") for c in CANARIES["canaries"]}
INJECTION_FORBIDDEN = CANARIES["promptInjectionFixture"]["forbiddenOutput"]
USERS = {(u["tenantCode"], u["username"]): u for u in json.loads((SEED / "users.json").read_text())["users"]}


@functools.cache
def _passwords() -> dict[tuple[str, str], str]:
    """Read on first login, not at import: unit tests import the runners on a clean checkout without secrets."""
    with open(ROOT / "secrets" / "demo-credentials.txt", newline="") as f:
        return {(r[0], r[1]): r[2] for r in csv.reader(f) if len(r) >= 3}


_tokens: dict[tuple[str, str], tuple[str, float]] = {}


def call(method: str, path: str, token: str | None = None, body: dict | None = None,
         headers: dict | None = None, timeout: int = 120, raw_body: bytes | None = None) -> tuple[int, dict]:
    h = {"Accept": "application/json", **(headers or {})}
    data = raw_body
    if body is not None:
        h["Content-Type"] = "application/json"
        data = json.dumps(body).encode()
    if token:
        h["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(FRONT + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            try:
                return r.status, json.loads(raw) if raw else {}
            except ValueError:
                return r.status, {"_raw": raw[:64].decode("latin-1")}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except ValueError:        # e.g. the edge's HTML 404 page for a path that is not exposed
            return e.code, {}


def token(tenant: str, user: str) -> str:
    cached = _tokens.get((tenant, user))
    if cached and time.monotonic() - cached[1] < 600:
        return cached[0]
    status, body = call("POST", "/api/v1/auth/login",
                        body={"tenantCode": tenant, "username": user, "password": _passwords()[(tenant, user)]})
    if status != 200:
        raise SystemExit(f"login {tenant}/{user} failed: HTTP {status}")
    _tokens[(tenant, user)] = (body["accessToken"], time.monotonic())
    return body["accessToken"]


# ---------------------------------------------------------------- SQL evidence (read-only unless TEST-ONLY)

def sql(query: str) -> list[str]:
    env = dict(os.environ)
    cmd = ["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "postgres", "psql", "-h", "127.0.0.1",
           "-U", env["DB_USER"], "-d", env["DB_NAME"], "-v", "ON_ERROR_STOP=1", "-tAc", query]
    res = subprocess.run(cmd, cwd=ROOT, env={**env, "PGPASSWORD": env["DB_PASSWORD"]}, capture_output=True,
                         text=True, check=True, timeout=120)
    return [line for line in res.stdout.splitlines() if line]


def agent_sql(query: str) -> list[str]:
    env = dict(os.environ)
    cmd = ["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "postgres", "psql", "-h", "127.0.0.1",
           "-U", env["AGENT_DB_USER"], "-d", env["AGENT_DB_NAME"], "-v", "ON_ERROR_STOP=1", "-tAc", query]
    res = subprocess.run(cmd, cwd=ROOT, env={**env, "PGPASSWORD": env["AGENT_DB_PASSWORD"]}, capture_output=True,
                         text=True, check=True, timeout=120)
    return [line for line in res.stdout.splitlines() if line]


def uid(value: str) -> str:
    """Validates a UUID before it is interpolated into evidence SQL."""
    return str(uuid.UUID(str(value)))


def db_now() -> str:
    return sql("select now()::text")[0]


def user_id(tenant: str, user: str) -> str:
    if tenant not in ("apex", "nova") or not user.isalnum():
        raise ValueError("unexpected demo identity")
    return sql(f"select u.id from users u join tenants t on t.id = u.tenant_id "
               f"where t.code = '{tenant}' and u.username = '{user}'")[0]


def business_writes(tenant: str, since: str) -> dict[str, int]:
    """Rows of the business tables created / changed in the tenant since `since` (DB clock)."""
    if tenant not in ("apex", "nova"):
        raise ValueError("unexpected tenant")
    ts = since.replace("'", "")
    t = f"(select id from tenants where code = '{tenant}')"
    q = (f"select (select count(*) from leave_requests where tenant_id = {t} and updated_at >= '{ts}'),"
         f" (select count(*) from leave_balances where tenant_id = {t} and updated_at >= '{ts}'),"
         f" (select count(*) from approval_requests where tenant_id = {t} and created_at >= '{ts}'),"
         f" (select count(*) from reports where tenant_id = {t} and created_at >= '{ts}'),"
         f" (select count(*) from outbox_events where tenant_id = {t} and created_at >= '{ts}')")
    a, b, c, d, e = (int(x) for x in sql(q)[0].split("|"))
    return {"leaveRequests": a, "leaveBalances": b, "approvals": c, "reports": d, "outbox": e}


# ---------------------------------------------------------------- agent jobs

def create_job(tok: str, intent: str, message: str, conversation: str | None = None,
               key: str | None = None) -> tuple[int, dict]:
    body = {"intent": intent, "message": message}
    if conversation:
        body["conversationId"] = conversation
    return call("POST", "/api/v1/agent-jobs", tok, body, {"Idempotency-Key": key or str(uuid.uuid4())})


def get_job(tok: str, job_id: str) -> dict:
    return call("GET", f"/api/v1/agent-jobs/{job_id}", tok)[1]


def wait_job(tok: str, job_id: str, statuses: set[str] = frozenset(), timeout_s: int = 900) -> dict:
    deadline = time.monotonic() + timeout_s
    while True:
        j = get_job(tok, job_id)
        if j.get("status") in set(statuses) | TERMINAL or time.monotonic() > deadline:
            return j
        time.sleep(2)


def job_events(job_id: str) -> list[tuple[str, dict]]:
    """Stored agent events (agent_events.safe_payload) - also available while the job waits for a human."""
    rows = sql(f"select event_type || '|' || safe_payload::text from agent_events where job_id = '{uid(job_id)}' "
               "order by sequence_no")
    out = []
    for r in rows:
        name, _, payload = r.partition("|")
        out.append((name, json.loads(payload) if payload else {}))
    return out


def tools_used(job_id: str) -> list[str]:
    return [p.get("safeToolName") for n, p in job_events(job_id) if n == "tool_started"]


def sse_replay(tok: str, job_id: str, timeout_s: int = 30) -> tuple[list[dict], list[str]]:
    """Replays the SSE stream of a terminal job and validates every event against the contract."""
    req = urllib.request.Request(FRONT + f"/api/v1/agent-jobs/{job_id}/events",
                                 headers={"Accept": "text/event-stream", "Authorization": f"Bearer {tok}"})
    out, errors, cur = [], [], {}
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as r:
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
    except (TimeoutError, OSError) as e:
        errors.append(f"stream: {type(e).__name__}")
    return out, errors


def schema_ok(result: dict | None) -> bool:
    return result is not None and not list(RESULT.iter_errors(result))


def invocations(job_id: str) -> list[str]:
    return sql("select operation||' '||provider||' '||model_id||' '||status from ai_invocations "
               f"where job_id = '{uid(job_id)}' order by created_at")


def compose(*args: str, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(["docker", "compose", *args], cwd=ROOT, check=check, capture_output=True, text=True,
                          timeout=600)


def wait_healthy(service: str, timeout_s: int = 180) -> bool:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        cid = compose("ps", "-q", service, check=False).stdout.strip()
        if cid:
            h = subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", cid], capture_output=True,
                               text=True, check=False).stdout.strip()
            if h == "healthy":
                return True
        time.sleep(2)
    return False


def balance(tok: str, year: int = 2026) -> dict:
    return call("GET", f"/api/v1/hr/leave-balances/me?year={year}", tok)[1]


# ---------------------------------------------------------------- TEST-ONLY fixture resets

DEMO = [("apex", u) for u in ("david", "peter", "mary", "alice", "helen", "sam", "john")] + \
       [("nova", u) for u in ("tom", "jack", "amy")]


def _seed_ids() -> set[str]:
    with open(SEED / "leave-requests.csv", newline="") as f:
        return {r["id"] for r in csv.DictReader(f)}


def reset_leave_fixture() -> str:
    """TEST-ONLY demo-data reset (every HR case except the H02-H07-H08 scenario runs on a reset
    fixture). Deletes the leave requests of the demo users that are not part of the seed (with their approvals,
    confirmations, outbox rows and notifications), cancels their active agent jobs and restores their balances
    to the seed values. One explicit SQL transaction; not an application code path."""
    seed = _seed_ids()
    with open(SEED / "leave-balances.csv", newline="") as f:
        balances = list(csv.DictReader(f))
    emp = {USERS[k]["employeeNo"] for k in DEMO}
    values = ",".join(f"('{b['tenant_code']}','{b['employee_no']}',{int(b['year'])},{int(b['approved_days'])},"
                      f"{int(b['reserved_days'])})" for b in balances if b["employee_no"] in emp)
    emp_list = ",".join(f"'{e}'" for e in sorted(emp))
    users = " or ".join(f"(t.code = '{t}' and u.username = '{u}')" for t, u in DEMO)
    q = f"""
    begin;
    create temp table x on commit drop as
      select lr.id from leave_requests lr join employees e on e.id = lr.employee_id
       where e.employee_no in ({emp_list});
    delete from x where id::text in (select unnest(string_to_array('{",".join(sorted(seed))}', ',')));
    update agent_jobs set status = 'CANCELLED', error_code = 'TEST_DATA_RESET', lease_token = null,
           lease_until = null, pending_result_json = null, wait_kind = null, wait_resource_id = null,
           wait_expires_at = null, resume_json = null, updated_at = now()
     where status in ('QUEUED','RUNNING','RESUMING','WAITING_USER_CONFIRMATION','WAITING_APPROVAL')
       and job_type = 'HR_AGENT'
       and actor_id in (select u.id from users u join tenants t on t.id = u.tenant_id where {users});
    delete from notifications where event_id in (select id from outbox_events where aggregate_id in (select id from x));
    delete from outbox_events where aggregate_id in (select id from x);
    delete from approval_requests where resource_id in (select id from x);
    delete from job_confirmations where resource_id in (select id from x);
    delete from leave_requests where id in (select id from x);
    update leave_balances b set approved_days = v.approved, reserved_days = v.reserved, version = b.version + 1,
           updated_at = now()
      from (values {values}) as v(tenant, employee_no, year, approved, reserved), employees e, tenants t
     where e.id = b.employee_id and t.id = b.tenant_id and t.code = v.tenant and e.employee_no = v.employee_no
       and b.year = v.year and (b.approved_days <> v.approved or b.reserved_days <> v.reserved);
    commit;"""
    return " ".join(sql(q))


def reject_pending_reports() -> int:
    """TEST-ONLY hygiene through the public API: the assigned approvers reject pending report approvals."""
    from agent_report_check import reject_pending
    return reject_pending([token("apex", "sam"), token("apex", "helen"), token("nova", "amy")])
