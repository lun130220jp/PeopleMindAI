"""Payload-confidentiality regressions; all external model / MCP results are test-only stubs."""

import asyncio
import logging
from types import SimpleNamespace

import pytest
from langchain_mcp_adapters.interceptors import MCPToolCallRequest

from app import observability
from app.mcp_client import traced_calls
from tests.unit.test_backend_and_gateway import LEASE, Decision, gateway


def test_operation_logs_success_and_duration(caplog):
    caplog.set_level(logging.INFO)
    with observability.operation_log(logging.getLogger("peoplemind.test"), "test.operation"):
        pass
    records = [r for r in caplog.records if getattr(r, "operation", None) == "test.operation"]
    assert [r.status for r in records] == ["STARTED", "SUCCESS"]
    assert records[-1].duration_ms >= 0


@pytest.mark.parametrize("exc", [RuntimeError("PRIVATE_EXCEPTION"), asyncio.CancelledError("PRIVATE_CANCEL")])
def test_failure_and_cancellation_propagate_without_logging_exception_content(caplog, exc):
    caplog.set_level(logging.INFO)
    with (
        pytest.raises(type(exc)),
        observability.operation_log(logging.getLogger("peoplemind.test"), "test.operation"),
    ):
        raise exc
    records = [r for r in caplog.records if getattr(r, "operation", None) == "test.operation"]
    assert records[-1].status == ("CANCELLED" if isinstance(exc, asyncio.CancelledError) else "FAILED")
    assert all(r.exc_info is None for r in records)
    assert "PRIVATE_" not in caplog.text


async def test_stub_mcp_error_logs_outcome_without_arguments_or_tool_body(caplog):
    caplog.set_level(logging.INFO)

    async def stub_handler(request):
        return SimpleNamespace(isError=True, content=[{"type": "text", "text": "PRIVATE_TOOL_RESULT"}])

    await traced_calls()(
        MCPToolCallRequest(name="get_leave_balance", args={"question": "PRIVATE_ARGUMENT"}, server_name="p"),
        stub_handler,
    )
    assert "mcp.call get_leave_balance" in caplog.text and "status=ERROR" in caplog.text
    assert "PRIVATE_" not in caplog.text


async def test_unknown_mcp_name_does_not_become_log_content(caplog):
    caplog.set_level(logging.INFO)

    async def stub_handler(request):
        return SimpleNamespace(isError=False, content=[])

    await traced_calls()(MCPToolCallRequest(name="PRIVATE_TOOL_NAME", args={}, server_name="p"), stub_handler)
    assert "mcp.call unknown" in caplog.text
    assert "PRIVATE_" not in caplog.text


async def test_stub_model_logs_repair_and_success_without_prompt_schema_or_output(caplog):
    caplog.set_level(logging.INFO)
    model, calls = gateway(
        [
            (422, {"errorCode": "STRUCTURED_OUTPUT_INVALID"}),
            (200, {"output": {"intent": "PRIVATE_OUTPUT"}}),
        ]
    )
    result = await model.structured(
        LEASE,
        purpose="INTENT_ROUTING",
        system="PRIVATE_SYSTEM",
        user="PRIVATE_USER",
        schema={"description": "PRIVATE_SCHEMA"},
        model=Decision,
    )
    assert result.intent == "PRIVATE_OUTPUT" and len(calls) == 2
    assert "STRUCTURED_REPAIR" in caplog.text and "status=SUCCESS" in caplog.text
    assert "PRIVATE_" not in caplog.text
