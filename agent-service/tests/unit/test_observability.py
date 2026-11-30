"""tracing / structured logging of the agent processes."""

import json
import logging
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_mcp_adapters.interceptors import MCPToolCallRequest
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from app import observability
from app.mcp_client import DelegationToken, McpUnavailable, traced_calls

PARENT_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
PARENT_SPAN = "00f067aa0ba902b7"
TRACEPARENT = f"00-{PARENT_TRACE}-{PARENT_SPAN}-01"

_EXPORTER = InMemorySpanExporter()


@pytest.fixture(scope="module", autouse=True)
def sdk_provider():
    # one SDK provider per test process (the global provider can be set only once); spans go to memory
    provider = trace.get_tracer_provider()
    if not isinstance(provider, TracerProvider):
        provider = TracerProvider()
        trace.set_tracer_provider(provider)
    provider.add_span_processor(SimpleSpanProcessor(_EXPORTER))
    yield


@pytest.fixture(autouse=True)
def clear_spans():
    _EXPORTER.clear()
    yield


def _spans(name_prefix: str):
    return [s for s in _EXPORTER.get_finished_spans() if s.name.startswith(name_prefix)]


def test_job_span_continues_the_trace_of_the_creating_request():
    with observability.job_span("HR_AGENT", 2, TRACEPARENT) as span:
        observability.mark(span, "SUCCEEDED")
    (job,) = _spans("agent.job")
    assert format(job.context.trace_id, "032x") == PARENT_TRACE
    assert format(job.parent.span_id, "016x") == PARENT_SPAN
    assert job.attributes["peoplemind.job_type"] == "HR_AGENT"
    assert job.attributes["peoplemind.attempt"] == 2
    assert job.attributes["peoplemind.outcome"] == "SUCCEEDED"


@pytest.mark.parametrize("bad", [None, "", "garbage", "00-" + "0" * 32 + "-" + "0" * 16 + "-01"])
def test_missing_or_invalid_traceparent_starts_a_new_root(bad):
    assert observability.parent_context(bad) is None
    with observability.job_span("REPORT_AGENT", 1, bad):
        pass
    (job,) = _spans("agent.job")
    assert job.parent is None


def test_error_outcome_sets_error_status_with_code_only():
    with observability.job_span("HR_AGENT", 1, TRACEPARENT) as span:
        observability.mark(span, "FAILED", "MODEL_UNAVAILABLE")
    (job,) = _spans("agent.job")
    assert job.status.status_code == trace.StatusCode.ERROR
    assert job.status.description == "MODEL_UNAVAILABLE"
    assert job.attributes["peoplemind.error_code"] == "MODEL_UNAVAILABLE"


async def test_backend_calls_carry_the_current_traceparent():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["traceparent"] = request.headers.get("traceparent")
        return httpx.Response(204)

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(handler), event_hooks={"request": [observability.inject_hook]}
    ) as client:
        with observability.job_span("HR_AGENT", 1, TRACEPARENT) as span:
            await client.post("http://backend/internal/v1/jobs/x/heartbeat")
            current = format(span.get_span_context().span_id, "016x")
    assert seen["traceparent"] == f"00-{PARENT_TRACE}-{current}-01"


async def test_backend_client_installs_the_trace_hook():
    from app.backend_client import BackendClient
    from app.config import Settings

    settings = Settings(AGENT_SERVICE_SECRET="s" * 40, AGENT_DB_PASSWORD="p")
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["traceparent"] = request.headers.get("traceparent")
        return httpx.Response(204)

    client = BackendClient(settings, transport=httpx.MockTransport(handler))
    try:
        with observability.job_span("HR_AGENT", 1, TRACEPARENT):
            await client._http.post("/internal/v1/jobs/claim")
    finally:
        await client.aclose()
    assert seen["traceparent"].startswith(f"00-{PARENT_TRACE}-")


async def test_mcp_tool_call_gets_a_child_span_and_the_header():
    auth = DelegationToken("tok")
    headers = {}

    async def handler(request):
        # the adapter opens the MCP session inside the interceptor chain: the auth flow sees the tool span
        req = next(auth.auth_flow(httpx.Request("POST", "http://backend/internal/mcp")))
        headers.update(req.headers)
        return SimpleNamespace(isError=False, content=[])

    with observability.job_span("HR_AGENT", 1, TRACEPARENT):
        await traced_calls()(
            MCPToolCallRequest(name="get_leave_balance", args={"year": 2026}, server_name="p"), handler
        )
    (tool,) = _spans("mcp.call")
    assert tool.name == "mcp.call get_leave_balance"
    assert format(tool.context.trace_id, "032x") == PARENT_TRACE
    assert headers["traceparent"] == f"00-{PARENT_TRACE}-{format(tool.context.span_id, '016x')}-01"
    assert headers["authorization"] == "Bearer tok"
    # arguments never become span attributes
    assert all("2026" not in str(v) for v in tool.attributes.values())
    assert tool.attributes["peoplemind.outcome"] == "SUCCESS"


async def test_mcp_tool_error_and_unavailable_are_marked():
    async def tool_error(request):
        return SimpleNamespace(
            isError=True, content=[{"type": "text", "text": '{"errorCode":"SCOPE_DENIED"}'}]
        )

    async def down(request):
        raise McpUnavailable()

    await traced_calls()(MCPToolCallRequest(name="prepare_leave_draft", args={}, server_name="p"), tool_error)
    with pytest.raises(McpUnavailable):
        await traced_calls()(MCPToolCallRequest(name="get_leave_status", args={}, server_name="p"), down)
    spans = {s.name: s for s in _spans("mcp.call")}
    assert spans["mcp.call prepare_leave_draft"].attributes["peoplemind.error_code"] == "SCOPE_DENIED"
    assert spans["mcp.call get_leave_status"].attributes["peoplemind.error_code"] == "MCP_UNAVAILABLE"


def _record(msg: str, **extra) -> logging.LogRecord:
    rec = logging.LogRecord("peoplemind.worker", logging.INFO, __file__, 1, msg, (), None)
    for k, v in extra.items():
        setattr(rec, k, v)
    return rec


def test_json_log_line_has_the_spec_fields_and_the_trace_id():
    fmt = observability.JsonFormatter("peoplemind-agent-worker")
    with observability.job_span("HR_AGENT", 1, TRACEPARENT):
        line = fmt.format(
            _record(
                "job run finished",
                event="agent_job_run",
                operation="HR_AGENT",
                status="SUCCEEDED",
                duration_ms=1234,
                prompt="SECRET PROMPT",
            )
        )
    out = json.loads(line)
    assert out["service.name"] == "peoplemind-agent-worker"
    assert out["log.level"] == "INFO"
    assert out["@timestamp"].endswith("Z")
    assert out["traceId"] == PARENT_TRACE
    assert len(out["spanId"]) == 16
    assert out["operation"] == "HR_AGENT" and out["status"] == "SUCCEEDED" and out["duration_ms"] == 1234
    # only allow-listed extras are written
    assert "prompt" not in out and "SECRET PROMPT" not in line


def test_json_log_drops_exception_messages_and_tracebacks():
    fmt = observability.JsonFormatter("svc")
    try:
        raise ValueError("employee john@apex.example salary 99999")
    except ValueError:
        import sys

        rec = logging.LogRecord("x", logging.ERROR, __file__, 1, "failed", (), sys.exc_info())
    line = fmt.format(rec)
    assert json.loads(line)["error.type"] == "ValueError"
    assert "john@apex.example" not in line and "Traceback" not in line


def test_rerank_api_continues_the_spring_trace(monkeypatch):
    from app import main
    from app.config import get_settings

    monkeypatch.setenv("AGENT_SERVICE_SECRET", "a" * 64)
    monkeypatch.setenv("AGENT_DB_PASSWORD", "x")
    monkeypatch.setenv("RERANKER_API_SECRET", "r" * 64)
    get_settings.cache_clear()
    client = TestClient(main.app)
    resp = client.post("/internal/v1/rerank", headers={"traceparent": TRACEPARENT}, json={})
    assert resp.status_code in (401, 403, 422, 503)
    (server,) = _spans("POST /internal/v1/rerank")
    assert format(server.context.trace_id, "032x") == PARENT_TRACE
    assert format(server.parent.span_id, "016x") == PARENT_SPAN
    assert server.attributes["http.response.status_code"] == resp.status_code
    client.get("/health")
    assert not _spans("GET /health")
    # FastAPI's native telemetry is disabled: exactly one server span, no dependency / endpoint spans
    assert not _spans("fastapi.")
    assert server.attributes["http.route"] == "/internal/v1/rerank" and "url.path" not in server.attributes
    # an unknown path never becomes a span name
    client.get("/internal/v1/x-unknown-4bf92f35")
    assert _spans("GET unmatched") and not _spans("GET /internal/v1/x-unknown")
    get_settings.cache_clear()
