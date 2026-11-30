import asyncio
import json
import uuid
from datetime import UTC, datetime, timedelta

import httpx
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.errors import GraphRecursionError

from app.backend_client import BackendClient, BackendError, LeaseLost
from app.graphs.hr_graph import ToolFailed
from app.mcp_client import McpUnavailable
from app.model_gateway import StructuredOutputInvalid
from app.schemas import JobClaim
from app.worker import Worker, error_code_of
from tests.unit.fakes import TEST_TOKEN, FakeBalanceGateway, FakeGateway, stub_tool
from tests.unit.test_backend_and_gateway import claim_body, settings

RESULT = {
    "schemaVersion": "1.0",
    "intent": "UNSUPPORTED",
    "status": "UNSUPPORTED",
    "message": "m",
    "data": None,
    "citations": [],
    "requiresApproval": False,
    "warnings": [],
}


class Recorder:
    """TEST-ONLY scripted internal API."""

    def __init__(self, routes: dict[str, tuple[int, dict]]):
        self.routes = routes
        self.calls: list[tuple[str, dict]] = []

    def __call__(self, req: httpx.Request) -> httpx.Response:
        action = req.url.path.rsplit("/", 1)[-1]
        self.calls.append((action, json.loads(req.content or b"{}")))
        route = self.routes.get(action, (200, {}))
        if isinstance(route, list):  # scripted sequence; the last answer repeats
            route = route.pop(0) if len(route) > 1 else route[0]
        status, body = route
        return httpx.Response(status, json=body)

    def actions(self):
        return [a for a, _ in self.calls]


def worker(rec: Recorder, execute, **cfg) -> Worker:
    s = settings().model_copy(
        update={
            "job_heartbeat_seconds": cfg.get("hb", 30),
            "agent_hr_max_run_seconds": cfg.get("max_run", 30),
        }
    )
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(rec)))
    w._execute = execute  # TEST-ONLY: the graph itself is covered by test_hr_graph
    return w


def claim(**over) -> JobClaim:
    return JobClaim.model_validate(claim_body(**over))


async def test_success_completes_with_the_fenced_lease():
    rec = Recorder({"complete": (200, {"status": "SUCCEEDED"})})

    async def ok(c, lease, token):
        return RESULT

    assert await worker(rec, ok).run_job(claim()) == "SUCCEEDED"
    action, body = rec.calls[-1]
    assert action == "complete" and body["result"] == RESULT and body["executionVersion"] == 1


async def test_failures_are_reported_with_allow_listed_codes():
    for exc, code in (
        (StructuredOutputInvalid(), "STRUCTURED_OUTPUT_INVALID"),
        (McpUnavailable(), "MCP_UNAVAILABLE"),
        (ToolFailed("SCOPE_DENIED"), "TOOL_FAILED"),
        (GraphRecursionError(), "NODE_LIMIT_EXCEEDED"),
        (BackendError(429, "MODEL_CALL_LIMIT_EXCEEDED"), "NODE_LIMIT_EXCEEDED"),
        (RuntimeError("secret detail"), "AGENT_INTERNAL_ERROR"),
    ):
        rec = Recorder({})

        async def boom(c, lease, token, e=exc):
            raise e

        assert await worker(rec, boom).run_job(claim()) == "FAILED"
        assert rec.calls[-1] == (
            "fail",
            {"leaseToken": claim().leaseToken.__str__(), "executionVersion": 1, "errorCode": code},
        )


async def test_lease_lost_stops_without_writing():
    rec = Recorder({})

    async def lost(c, lease, token):
        raise LeaseLost(409, "LEASE_LOST")

    assert await worker(rec, lost).run_job(claim()) == "LEASE_LOST"
    assert "complete" not in rec.actions() and "fail" not in rec.actions()


async def test_rejected_result_is_not_retried_or_failed_twice():
    rec = Recorder(
        {
            "complete": (
                422,
                {"errorCode": "RESULT_VALIDATION_FAILED", "violations": [{"code": "FACT_MISMATCH"}]},
            )
        }
    )

    async def ok(c, lease, token):
        return RESULT

    assert await worker(rec, ok).run_job(claim()) == "REJECTED"
    assert rec.actions() == ["complete"]


async def test_heartbeat_loss_cancels_the_run():
    rec = Recorder({"heartbeat": (409, {"errorCode": "LEASE_LOST"})})
    cancelled = asyncio.Event()

    async def slow(c, lease, token):
        try:
            await asyncio.sleep(10)
        except asyncio.CancelledError:
            cancelled.set()
            raise

    assert await worker(rec, slow, hb=0.05).run_job(claim()) == "LEASE_LOST"
    assert cancelled.is_set() and "fail" not in rec.actions() and "complete" not in rec.actions()


async def test_token_is_refreshed_in_place_before_expiry():
    soon = (datetime.now(UTC) + timedelta(seconds=30)).isoformat()
    later = (datetime.now(UTC) + timedelta(minutes=10)).isoformat()
    rec = Recorder(
        {
            "heartbeat": (200, {"leaseUntil": later}),
            "delegation-token": (200, {"delegationToken": "fresh-token", "delegationTokenExpiresAt": later}),
            "complete": (200, {}),
        }
    )
    seen = []

    async def ok(c, lease, token):
        await asyncio.sleep(0.2)
        seen.append(token._token)
        return RESULT

    assert await worker(rec, ok, hb=0.05).run_job(claim(delegationTokenExpiresAt=soon)) == "SUCCEEDED"
    assert "delegation-token" in rec.actions() and seen == ["fresh-token"]


async def test_run_timeout_fails_the_job():
    rec = Recorder({})

    async def hang(c, lease, token):
        await asyncio.sleep(10)

    assert await worker(rec, hang, max_run=0.1).run_job(claim()) == "FAILED"
    assert rec.calls[-1][1]["errorCode"] == "AGENT_INTERNAL_ERROR"


def test_unknown_error_codes_never_leak():
    assert error_code_of(ValueError("x")) == "AGENT_INTERNAL_ERROR"
    assert error_code_of(BackendError(400, "PROMPT_TOO_LARGE")) == "AGENT_INTERNAL_ERROR"


async def test_transient_heartbeat_error_is_retried_until_the_lease_deadline(monkeypatch):
    """one ReadTimeout / 503 must not kill the keeper (and so the run)."""
    monkeypatch.setattr("app.worker.HEARTBEAT_RETRY_SECONDS", 0.02)
    later = (datetime.now(UTC) + timedelta(minutes=3)).isoformat()
    failures = {"n": 0}
    base = Recorder({"heartbeat": (200, {"leaseUntil": later}), "complete": (200, {})})

    def flaky(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/heartbeat") and failures["n"] < 2:
            failures["n"] += 1
            if failures["n"] == 1:
                raise httpx.ReadTimeout("TEST-ONLY timeout", request=req)
            return httpx.Response(503, json={"errorCode": "HTTP_503"})
        return base(req)

    s = settings().model_copy(update={"job_heartbeat_seconds": 0.05, "agent_hr_max_run_seconds": 30})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(flaky)))

    async def ok(c, lease, token):
        await asyncio.sleep(0.4)
        return RESULT

    w._execute = ok  # TEST-ONLY
    assert await w.run_job(claim(leaseUntil=later, delegationTokenExpiresAt=later)) == "SUCCEEDED"
    assert failures["n"] == 2 and "heartbeat" in base.actions()


async def test_heartbeat_gives_up_when_the_lease_cannot_be_kept():
    expired = (datetime.now(UTC) - timedelta(seconds=1)).isoformat()

    def down(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/heartbeat"):
            raise httpx.ConnectError("TEST-ONLY down", request=req)
        return httpx.Response(200, json={})

    s = settings().model_copy(update={"job_heartbeat_seconds": 0.05, "agent_hr_max_run_seconds": 5})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(down)))

    async def slow(c, lease, token):
        await asyncio.sleep(10)

    w._execute = slow  # TEST-ONLY
    # the keeper stops -> the run is cancelled and failed (Spring's recovery would also requeue it)
    later = (datetime.now(UTC) + timedelta(minutes=10)).isoformat()
    assert await w.run_job(claim(leaseUntil=expired, delegationTokenExpiresAt=later)) == "FAILED"


async def test_lost_complete_response_and_crashing_jobs_do_not_kill_the_worker():
    rec = Recorder({})

    def no_complete(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/complete"):
            raise httpx.ReadError("TEST-ONLY reset", request=req)
        return rec(req)

    s = settings()
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(no_complete)))

    async def ok(c, lease, token):
        return RESULT

    w._execute = ok  # TEST-ONLY
    assert await w.run_job(claim()) == "UNKNOWN"  # Spring's lease recovery settles the job

    claims = [claim(), None]

    async def fake_claim():
        if not claims:
            w.stop()
            return None
        return claims.pop(0)

    async def crash(c):
        raise RuntimeError("TEST-ONLY crash")

    w.backend.claim = fake_claim  # TEST-ONLY
    w.run_job = crash  # TEST-ONLY
    s2 = s.model_copy(update={"job_poll_interval_ms": 200})
    w.settings = s2
    await asyncio.wait_for(w.run_forever(), timeout=5)  # returns normally after the crash


# --- real graph + checkpointer (TEST-ONLY tools and gateway; the backend is a MockTransport) ---------------

BALANCE = {
    "year": 2026,
    "entitlementDays": 15,
    "approvedDays": 3,
    "reservedDays": 0,
    "availableDays": 12,
    "balanceVersion": 4,
}
DECISION = {"intent": "LEAVE_BALANCE", "yearReference": "THIS_YEAR", "aboutAnotherPerson": False}


def graph_worker(monkeypatch, rec: Recorder, saver, gateway, balance):
    tools = {
        "get_leave_balance": stub_tool("get_leave_balance", balance),
        "get_leave_status": stub_tool("get_leave_status", lambda a: {}),
    }
    seen_tokens = []

    def fake_build_client(url, auth, timeout):
        seen_tokens.append(auth._token)
        return object()

    async def fake_load_tools(client, timeout_seconds=None):
        # tools/list is bounded by the MCP call timeout (audit AUD-E6)
        assert timeout_seconds == settings().mcp_call_timeout_seconds
        return tools

    monkeypatch.setattr("app.worker.build_client", fake_build_client)
    monkeypatch.setattr("app.worker.load_tools", fake_load_tools)
    s = settings().model_copy(update={"job_heartbeat_seconds": 30})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(rec)), checkpointer=saver)
    w.gateway = gateway  # TEST-ONLY: the Spring Model Gateway is exercised by the live check
    return w, seen_tokens


def dump(saver) -> str:
    return repr(list(saver.storage.items())) + repr(list(saver.writes.items()))


async def test_checkpoints_of_a_real_run_hold_neither_token_nor_message(monkeypatch):
    """run_job end to end with a claim carrying the delegation token."""
    rec = Recorder({"complete": (200, {"status": "SUCCEEDED"})})
    saver = InMemorySaver()
    w, seen = graph_worker(
        monkeypatch, rec, saver, FakeBalanceGateway(DECISION), lambda a: {**BALANCE, "year": a["year"]}
    )
    c = claim(
        delegationToken=TEST_TOKEN, input={"intent": "LEAVE_BALANCE", "message": "leave left MSG-MARK-91"}
    )
    assert await w.run_job(c) == "SUCCEEDED"
    assert seen == [TEST_TOKEN]  # the MCP client did get the token ...
    stored = dump(saver)
    assert (
        saver.storage and TEST_TOKEN not in stored and "Bearer" not in stored
    )  # ... the checkpoints did not
    assert "MSG-MARK-91" not in stored and str(c.leaseToken) not in stored
    assert rec.calls[-1][1]["result"]["data"]["availableDays"] == 12


async def test_a_reclaimed_job_resumes_from_its_checkpoint(monkeypatch):
    """ 'Agent Worker Crash -> Lease Recovery + Checkpoint Resume'."""
    saver = InMemorySaver()
    calls = {"n": 0}

    def balance(a):
        calls["n"] += 1
        if calls["n"] == 1:
            raise RuntimeError("TEST-ONLY worker crash inside the tool step")
        return {**BALANCE, "year": a["year"]}

    gateway = FakeBalanceGateway(DECISION)  # one routing + selection: resume must not plan again
    rec = Recorder({"complete": (200, {"status": "SUCCEEDED"})})
    w, _ = graph_worker(monkeypatch, rec, saver, gateway, balance)
    first = claim(attempt=1)
    assert await w.run_job(first) == "FAILED"
    snap = await build_graph_state(saver, first.jobId)
    assert snap.next  # stopped before finishing: tools still pending
    second = claim(attempt=2, executionVersion=2, leaseToken=str(uuid.uuid4()))
    assert await w.run_job(second) == "SUCCEEDED"
    assert len(gateway.calls) == 2 and calls["n"] == 2
    assert rec.calls[-1][1]["executionVersion"] == 2


async def test_a_finished_thread_is_rerun_from_fresh_data(monkeypatch):
    saver = InMemorySaver()
    values = iter([5, 12])
    gateway = FakeBalanceGateway(DECISION, DECISION)
    rec = Recorder({"complete": (200, {"status": "SUCCEEDED"})})
    w, _ = graph_worker(
        monkeypatch,
        rec,
        saver,
        gateway,
        lambda a: {**BALANCE, "availableDays": next(values), "approvedDays": 3, "year": a["year"]},
    )
    assert await w.run_job(claim()) == "SUCCEEDED"
    # the result never reached Spring (lost response) -> the job is re-queued and claimed again
    assert await w.run_job(claim(attempt=2, executionVersion=2)) == "SUCCEEDED"
    assert len(gateway.calls) == 4 and rec.calls[-1][1]["result"]["data"]["availableDays"] == 12


async def build_graph_state(saver, job_id):
    from app.graphs.hr_graph import HrDeps, build_hr_graph

    graph = build_hr_graph(
        HrDeps(
            FakeGateway(),
            None,
            {
                "get_leave_balance": stub_tool("get_leave_balance", dict),
                "get_leave_status": stub_tool("get_leave_status", dict),
            },
        ),
        checkpointer=saver,
    )
    return await graph.aget_state({"configurable": {"thread_id": str(job_id)}})


async def test_a_run_stopped_after_the_tool_step_is_rerun_not_resumed(monkeypatch):
    """resuming into ``validate`` would reuse the previous execution's (possibly stale) tool data."""
    from tests.unit.fakes import StubToolError

    saver = InMemorySaver()
    calls = {"n": 0}

    def balance(a):
        calls["n"] += 1
        if calls["n"] == 1:
            raise StubToolError("TOOL_TIMEOUT")
        return {**BALANCE, "year": a["year"]}

    gateway = FakeBalanceGateway(DECISION, DECISION)
    rec = Recorder({"complete": (200, {"status": "SUCCEEDED"})})
    w, _ = graph_worker(monkeypatch, rec, saver, gateway, balance)
    first = claim(attempt=1)
    assert await w.run_job(first) == "FAILED"
    snap = await build_graph_state(saver, first.jobId)
    assert "validate" in snap.next
    assert await w.run_job(claim(attempt=2, executionVersion=2)) == "SUCCEEDED"
    assert len(gateway.calls) == 4 and calls["n"] == 2  # routed, selected and fetched again
    assert rec.calls[-1][1]["result"]["data"]["availableDays"] == 12


# ---: HITL suspend / resume through the worker (ADR-017) ----------------------------------------------------

APP_SCOPES = ["mcp:tools", "hr:read", "knowledge:read", "leave:draft"]
APP_INPUT = {
    "intent": "LEAVE_APPLICATION",
    "message": "幫我申請 2026-11-30 至 2026-12-02",
    "conversationId": None,
    "reportParameters": None,
}


def app_worker(monkeypatch, rec: Recorder, saver, gateway, **tool_over):
    from tests.unit.test_hr_leave_graph import tool_set

    tools = tool_set(**tool_over)

    async def fake_load_tools(client, timeout_seconds=None):
        return tools

    monkeypatch.setattr("app.worker.build_client", lambda url, auth, timeout: object())
    monkeypatch.setattr("app.worker.load_tools", fake_load_tools)
    s = settings().model_copy(update={"job_heartbeat_seconds": 30})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(rec)), checkpointer=saver)
    w.gateway = gateway
    return w, tools


def app_routes():
    from tests.unit.test_hr_leave_graph import APPROVAL_ID, DRAFT_ID

    return {
        "suspend": (200, {"jobId": "x", "status": "WAITING_USER_CONFIRMATION"}),
        "leave": (
            200,
            {
                "requestId": DRAFT_ID,
                "status": "PENDING_APPROVAL",
                "approvalId": APPROVAL_ID,
                "workingDays": 3,
                "replayed": False,
                "violations": [],
            },
        ),
        "complete": (200, {"status": "SUCCEEDED"}),
    }


def app_claim(n: int, resume=None):
    return claim(
        attempt=1,
        executionVersion=n,
        leaseToken=str(uuid.uuid4()),
        scopes=APP_SCOPES,
        input=APP_INPUT,
        resume=resume,
    )


async def test_application_pauses_twice_and_resumes_only_with_spring_decisions(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, DRAFT_ID, confirm, decided, ext

    saver = InMemorySaver()
    gateway = FakeGateway(APP, ext())  # routing + extraction happen ONCE for the whole application
    rec = Recorder(app_routes())
    w, tools = app_worker(monkeypatch, rec, saver, gateway)
    assert await w.run_job(app_claim(1)) == "SUSPENDED"
    action, body = rec.calls[-1]
    assert action == "suspend" and body["waitFor"] == "USER_CONFIRMATION" and body["resourceId"] == DRAFT_ID
    assert body["result"]["status"] == "WAITING_USER_CONFIRMATION" and body["executionVersion"] == 1
    assert "leave" not in rec.actions()  # not submitted before the confirmation
    # the employee confirms in the UI -> Spring re-queues the job with the recorded decision
    assert await w.run_job(app_claim(2, confirm())) == "SUSPENDED"
    assert rec.actions().count("leave") == 1
    finalize = next(b for a, b in rec.calls if a == "leave")
    assert (
        finalize["approvalId"] == confirm()["approvalId"]
        and finalize["idempotencyKey"] == confirm()["idempotencyKey"]
    )
    assert rec.calls[-1][1]["waitFor"] == "MANAGER_APPROVAL" and rec.calls[-1][1]["executionVersion"] == 2
    assert await w.run_job(app_claim(3, decided())) == "SUCCEEDED"
    assert rec.calls[-1][0] == "complete" and rec.calls[-1][1]["result"]["data"]["status"] == "APPROVED"
    assert len(gateway.calls) == 2 and len(tools["prepare_leave_draft"].metadata["calls"]) == 1
    assert rec.actions().count("leave") == 1


async def test_m03_lost_suspend_replays_the_same_pause_without_a_second_draft(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, ext

    saver = InMemorySaver()
    routes = app_routes()
    routes["suspend"] = (503, {"errorCode": "SERVICE_UNAVAILABLE"})
    rec = Recorder(routes)
    gateway = FakeGateway(APP, ext())
    w, tools = app_worker(monkeypatch, rec, saver, gateway)
    assert await w.run_job(app_claim(1)) == "UNKNOWN"  # 5xx: Spring recovers the lease later
    rec.routes["suspend"] = app_routes()["suspend"]
    assert await w.run_job(app_claim(2)) == "SUSPENDED"  # lease expired -> re-queued without resume
    assert len(gateway.calls) == 2 and len(tools["prepare_leave_draft"].metadata["calls"]) == 1
    assert rec.actions().count("suspend") == 2


async def test_a_crash_during_submit_continues_and_finalize_replays(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, confirm, ext

    saver = InMemorySaver()
    routes = app_routes()
    rec = Recorder(routes)
    w, _ = app_worker(monkeypatch, rec, saver, FakeGateway(APP, ext()))
    assert await w.run_job(app_claim(1)) == "SUSPENDED"
    monkeypatch.setattr("app.backend_client.FINALIZE_RETRY_SECONDS", 0)
    rec.routes["leave"] = (500, {"errorCode": "INTERNAL"})  # Spring keeps failing after it committed
    assert await w.run_job(app_claim(2, confirm())) == "FAILED"
    assert rec.actions().count("leave") == 3  # bounded retries of the idempotent finalize, then the job fails
    rec.routes["leave"] = (200, {**app_routes()["leave"][1], "replayed": True})
    # the lease-expiry re-queue keeps the recorded decision; the graph continues at submit (no new pause needed)
    assert await w.run_job(app_claim(3, confirm())) == "SUSPENDED"
    assert rec.actions().count("leave") == 4 and rec.calls[-1][1]["waitFor"] == "MANAGER_APPROVAL"


async def test_a_transient_finalize_error_is_retried_not_failed(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, confirm, ext

    monkeypatch.setattr("app.backend_client.FINALIZE_RETRY_SECONDS", 0)
    routes = app_routes()
    ok = routes["leave"]
    routes["leave"] = [(503, {"errorCode": "UNAVAILABLE"}), (200, {**ok[1], "replayed": True})]
    rec = Recorder(routes)
    w, _ = app_worker(monkeypatch, rec, InMemorySaver(), FakeGateway(APP, ext()))
    assert await w.run_job(app_claim(1)) == "SUSPENDED"
    assert await w.run_job(app_claim(2, confirm())) == "SUSPENDED"
    assert rec.actions().count("leave") == 2 and "fail" not in rec.actions()
    assert rec.calls[-1][1]["waitFor"] == "MANAGER_APPROVAL"


async def test_a_finalize_conflict_is_not_retried(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, confirm, ext

    routes = app_routes()
    routes["leave"] = (409, {"errorCode": "CONFIRMATION_STALE"})
    rec = Recorder(routes)
    w, _ = app_worker(monkeypatch, rec, InMemorySaver(), FakeGateway(APP, ext()))
    assert await w.run_job(app_claim(1)) == "SUSPENDED"
    assert await w.run_job(app_claim(2, confirm())) == "FAILED"
    assert rec.actions().count("leave") == 1 and rec.calls[-1][1]["errorCode"] == "TOOL_FAILED"


async def test_a_finalize_replay_of_a_decided_request_reports_it(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, confirm, ext

    routes = app_routes()
    routes["leave"] = (200, {**routes["leave"][1], "status": "APPROVED", "replayed": True})
    rec = Recorder(routes)
    w, _ = app_worker(monkeypatch, rec, InMemorySaver(), FakeGateway(APP, ext()))
    assert await w.run_job(app_claim(1)) == "SUSPENDED"
    assert await w.run_job(app_claim(2, confirm())) == "SUCCEEDED"
    final = rec.calls[-1]
    assert final[0] == "complete" and final[1]["result"]["status"] == "COMPLETED"
    assert final[1]["result"]["data"]["status"] == "APPROVED"
    assert "suspend" not in rec.actions()[1:]


async def test_a_resume_without_a_checkpoint_fails_closed(monkeypatch):
    from tests.unit.test_hr_leave_graph import confirm

    rec = Recorder(app_routes())
    w, tools = app_worker(monkeypatch, rec, InMemorySaver(), FakeGateway())
    assert await w.run_job(app_claim(2, confirm())) == "FAILED"
    assert rec.calls[-1] == ("fail", {**rec.calls[-1][1], "errorCode": "CHECKPOINT_MISSING"})
    assert "leave" not in rec.actions() and tools["prepare_leave_draft"].metadata["calls"] == []
    w.checkpointer = None
    assert await w.run_job(app_claim(3, confirm())) == "FAILED"
    assert rec.calls[-1][1]["errorCode"] == "CHECKPOINT_MISSING"


async def test_a_rejected_suspend_is_not_failed_again(monkeypatch):
    from tests.unit.test_hr_leave_graph import APP, ext

    routes = app_routes()
    routes["suspend"] = (
        422,
        {"errorCode": "RESULT_VALIDATION_FAILED", "violations": [{"code": "FACT_MISMATCH"}]},
    )
    rec = Recorder(routes)
    w, _ = app_worker(monkeypatch, rec, InMemorySaver(), FakeGateway(APP, ext()))
    assert await w.run_job(app_claim(1)) == "REJECTED"
    assert "fail" not in rec.actions()


# ---: report jobs through the worker (ADR-018) -------------------------------------------------------------

REPORT_SCOPES = ["mcp:tools", "report:read", "knowledge:read", "report:draft"]


def report_claim(n: int, resume=None):
    from tests.unit.test_report_graph import PARAMS

    return claim(
        attempt=1,
        executionVersion=n,
        leaseToken=str(uuid.uuid4()),
        jobType="REPORT_AGENT",
        scopes=REPORT_SCOPES,
        resume=resume,
        input={
            "intent": "REPORT_GENERATION",
            "message": "生成 2026-10 HR 月報",
            "conversationId": None,
            "reportParameters": PARAMS,
        },
    )


def report_worker(monkeypatch, rec: Recorder, saver, gateway, **tool_over):
    from tests.unit.test_report_graph import tool_set

    tools = tool_set(**tool_over)

    async def fake_load_tools(client, timeout_seconds=None):
        return tools

    monkeypatch.setattr("app.worker.build_client", lambda url, auth, timeout: object())
    monkeypatch.setattr("app.worker.load_tools", fake_load_tools)
    s = settings().model_copy(update={"job_heartbeat_seconds": 30})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(rec)), checkpointer=saver)
    w.gateway = gateway
    return w, tools


async def test_report_job_pauses_for_approval_and_publishes_only_after_the_recorded_decision(monkeypatch):
    from tests.unit.test_report_graph import GOOD, REPORT_ID, approved

    saver = InMemorySaver()
    gateway = FakeGateway(GOOD)  # the writer runs ONCE; the resumed run never writes again
    rec = Recorder(
        {
            "suspend": (200, {"jobId": "x", "status": "WAITING_APPROVAL"}),
            "report": (
                200,
                {"reportId": REPORT_ID, "reportVersion": 1, "status": "PUBLISHED", "replayed": False},
            ),
            "complete": (200, {"status": "SUCCEEDED"}),
        }
    )
    w, tools = report_worker(monkeypatch, rec, saver, gateway)
    assert await w.run_job(report_claim(1)) == "SUSPENDED"
    action, body = rec.calls[-1]
    assert action == "suspend" and body["waitFor"] == "REPORT_APPROVAL" and body["resourceId"] == REPORT_ID
    assert "report" not in rec.actions()
    assert await w.run_job(report_claim(2, approved())) == "SUCCEEDED"
    finalize = next(b for a, b in rec.calls if a == "report")
    assert (
        finalize["approvalId"] == approved()["approvalId"]
        and finalize["idempotencyKey"] == approved()["idempotencyKey"]
        and finalize["reportId"] == REPORT_ID
        and finalize["executionVersion"] == 2
    )
    assert rec.calls[-1][0] == "complete" and rec.calls[-1][1]["result"]["data"]["status"] == "PUBLISHED"
    assert len(gateway.calls) == 1 and len(tools["prepare_report_draft"].metadata["calls"]) == 1
    assert len(tools["get_department_statistics"].metadata["calls"]) == 1


async def test_report_validation_failure_is_an_allow_listed_code(monkeypatch):
    from tests.unit.test_report_graph import FABRICATED, rejected_draft

    rec = Recorder({})
    w, _ = report_worker(
        monkeypatch,
        rec,
        InMemorySaver(),
        FakeGateway(FABRICATED, FABRICATED),
        prepare_report_draft=rejected_draft("LITERAL_NUMBER"),
    )
    assert await w.run_job(report_claim(1)) == "FAILED"
    assert rec.calls[-1][0] == "fail" and rec.calls[-1][1]["errorCode"] == "REPORT_VALIDATION_FAILED"


def test_report_error_codes_and_resume_mapping():
    from app.graphs.report_graph import ReportFailed
    from app.worker import RESUME_ANSWERS, WORKER_ERRORS

    assert error_code_of(ReportFailed("REPORT_NOT_PERMITTED")) == "REPORT_NOT_PERMITTED"
    assert {"REPORT_VALIDATION_FAILED", "REPORT_NOT_PERMITTED"} <= WORKER_ERRORS
    assert RESUME_ANSWERS["REPORT_DECISION"] == "REPORT_APPROVAL"


async def test_report_jobs_use_the_report_run_limit():
    rec = Recorder({})

    async def slow(c, lease, token):
        await asyncio.sleep(0.3)
        return RESULT

    s = settings().model_copy(update={"agent_hr_max_run_seconds": 30, "agent_report_max_run_seconds": 0.1})
    w = Worker(s, backend=BackendClient(s, transport=httpx.MockTransport(rec)))
    w._execute = slow
    assert await w.run_job(report_claim(1)) == "FAILED"
    assert rec.calls[-1][1]["errorCode"] == "AGENT_INTERNAL_ERROR"
