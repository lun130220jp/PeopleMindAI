"""Fake model outputs / Stub MCP tools: selection is model-produced, dispatch remains guarded."""

import json

import httpx
import pytest
from pydantic import ValidationError

from app.agents.balance_tool_selection import BALANCE_TOOL_SCHEMA
from app.graphs.hr_graph import ToolFailed
from app.model_gateway import ModelGateway, ModelUnavailable, StructuredOutputInvalid
from tests.unit.fakes import FakeGateway
from tests.unit.test_backend_and_gateway import client
from tests.unit.test_hr_graph import CONTRACTS, VALIDATOR, decision, run, tools


def action(year=2026):
    return {"name": "get_leave_balance", "arguments": {"year": year}}


@pytest.mark.parametrize("message", ["查我今年還有多少年假", "查我還有多少年假"])
async def test_fake_model_selects_a_real_tool_node_call_and_only_tool_facts_reach_the_result(message):
    gateway = FakeGateway(decision(year="NOT_MENTIONED"), action())
    tm = tools()
    result, _ = await run(message, gateway, tm)
    assert [c["purpose"] for c in gateway.calls] == ["INTENT_ROUTING", "TOOL_SELECTION"]
    prompt = json.loads(gateway.calls[1]["user"])
    assert prompt["resolvedYear"] == 2026
    assert [t["name"] for t in prompt["authorizedTools"]] == ["get_leave_balance"]
    assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2026}]
    assert tm["get_leave_status"].metadata["calls"] == []
    assert result["data"]["availableDays"] == 12
    assert list(VALIDATOR.iter_errors(result)) == []


@pytest.mark.parametrize(
    "output",
    [
        {"name": "approve_leave", "arguments": {"year": 2026}},
        {"name": "get_leave_status", "arguments": {"requestId": "x"}},
        {"name": "get_leave_balance", "arguments": {"year": 2026, "tenantId": "other"}},
        {**action(), "employeeId": "other"},
        {"name": "get_leave_balance", "arguments": {"year": "2026"}},
        {"name": "get_leave_balance", "arguments": {"year": True}},
        {"name": "get_leave_balance", "arguments": {"year": 2101}},
        {"answer": "You have 999 days"},
    ],
)
async def test_fake_unsafe_selection_cannot_reach_any_mcp_tool(output):
    tm = tools()
    with pytest.raises(ValidationError):
        await run("查我今年年假", FakeGateway(decision(), output), tm)
    assert all(not t.metadata["calls"] for t in tm.values())


async def test_fake_model_cannot_change_the_resolved_year():
    tm = tools()
    with pytest.raises(ToolFailed):
        await run("查我今年年假", FakeGateway(decision(), action(2025)), tm)
    assert all(not t.metadata["calls"] for t in tm.values())


async def test_missing_authorized_balance_tool_fails_before_selection():
    tm = tools()
    del tm["get_leave_balance"]
    gateway = FakeGateway(decision())
    with pytest.raises(ToolFailed):
        await run("查我今年年假", gateway, tm)
    assert len(gateway.calls) == 1
    assert tm["get_leave_status"].metadata["calls"] == []


@pytest.mark.parametrize("error", [ModelUnavailable(), StructuredOutputInvalid()])
async def test_fake_selector_failure_has_no_deterministic_tool_fallback(error):
    tm = tools()
    with pytest.raises(type(error)):
        await run("查我今年年假", FakeGateway(decision(), error), tm)
    assert all(not t.metadata["calls"] for t in tm.values())


async def test_stub_http_gateway_selects_then_dispatches_mcp_and_repairs_invalid_selection_once():
    calls = []
    outputs = iter([decision(), {"name": "approve_leave", "arguments": {}}, action()])

    def stub_generate(request):
        assert request.url.path == "/internal/v1/model/generate"
        calls.append(json.loads(request.content))
        return httpx.Response(200, json={"output": next(outputs)})

    backend = client(stub_generate)
    try:
        tm = tools()
        result, _ = await run("查我今年還有多少年假", ModelGateway(backend), tm)
        assert [c["purpose"] for c in calls] == ["INTENT_ROUTING", "TOOL_SELECTION", "STRUCTURED_REPAIR"]
        assert calls[1]["responseSchema"] == BALANCE_TOOL_SCHEMA
        assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2026}]
        assert result["data"]["availableDays"] == 12
    finally:
        await backend.aclose()


def test_selection_schema_matches_shared_contract_and_balance_tool_input():
    contract = json.loads((CONTRACTS / "balance-tool-call.schema.json").read_text())
    for key in ("$schema", "$id", "title", "description"):
        contract.pop(key)
    assert contract == BALANCE_TOOL_SCHEMA
    catalog = json.loads((CONTRACTS / "mcp-tools.json").read_text())
    balance = next(t for t in catalog["tools"] if t["name"] == "get_leave_balance")
    assert BALANCE_TOOL_SCHEMA["properties"]["arguments"] == balance["inputSchema"]
