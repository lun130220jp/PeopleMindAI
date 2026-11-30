import json
import pathlib
import re
import unicodedata
from datetime import date

import pytest
from jsonschema import Draft202012Validator, FormatChecker
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.errors import GraphRecursionError
from referencing import Registry, Resource

from app.agents.intent_router import IntentDecision
from app.graphs.hr_graph import HrDeps, ToolFailed, build_hr_graph, decide_route, initial_state
from tests.unit.fakes import TEST_LEASE, TEST_TOKEN, FakeBalanceGateway, StubToolError, stub_tool

CONTRACTS = pathlib.Path(__file__).resolve().parents[3] / "contracts"
TODAY = date(2026, 11, 24)
RID = "6a35fb20-872d-55eb-8e3f-4504b456a763"
BALANCE = {
    "year": 2026,
    "entitlementDays": 15,
    "approvedDays": 3,
    "reservedDays": 0,
    "availableDays": 12,
    "balanceVersion": 4,
}
STATUS = {
    "requestId": RID,
    "status": "APPROVED",
    "startDate": "2026-05-20",
    "endDate": "2026-05-22",
    "requestedDays": 3,
}


def result_validator() -> Draft202012Validator:
    schemas = {p.name: json.loads(p.read_text()) for p in CONTRACTS.glob("*.schema.json")}
    registry = Registry().with_resources(
        ("https://peoplemind.local/contracts/" + n, Resource.from_contents(s)) for n, s in schemas.items()
    )
    return Draft202012Validator(
        schemas["agent-result.schema.json"], registry=registry, format_checker=FormatChecker()
    )


VALIDATOR = result_validator()


def grounded(message: str, data: dict | None) -> bool:
    """Python mirror of AgentResultVerifier.verifyMessage: every digit run must be a data number/date part."""
    allowed = set()
    for v in (data or {}).values():
        if isinstance(v, int) and not isinstance(v, bool):
            allowed.add(str(v))
        elif isinstance(v, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", v):
            allowed.update(v.split("-"))
            allowed.update(str(int(x)) for x in v.split("-"))
    text = unicodedata.normalize("NFKC", message)
    if data and data.get("requestId"):
        text = text.replace(data["requestId"], "")
    return all(n in allowed for n in re.findall(r"\d+", text))


def decision(intent="LEAVE_BALANCE", year="THIS_YEAR", other=False):
    return {"intent": intent, "yearReference": year, "aboutAnotherPerson": other}


def tools(balance=lambda a: {**BALANCE, "year": a["year"]}, status=lambda a: STATUS):
    return {
        "get_leave_balance": stub_tool("get_leave_balance", balance),
        "get_leave_status": stub_tool("get_leave_status", status),
    }


async def run(
    message,
    gateway,
    tool_map=None,
    requested="LEAVE_BALANCE",
    checkpointer=None,
    thread="t1",
    follow_up_year=None,
):
    graph = build_hr_graph(
        HrDeps(gateway, TEST_LEASE, tool_map or tools(), message=message, follow_up_year=follow_up_year),
        checkpointer=checkpointer,
    )
    state = await graph.ainvoke(
        initial_state(requested, TODAY), config={"recursion_limit": 20, "configurable": {"thread_id": thread}}
    )
    return state["result"], graph


async def test_balance_question_is_answered_from_the_tool_data():
    gw = FakeBalanceGateway(decision())
    tm = tools()
    result, _ = await run("我今年仲有幾多日年假?", gw, tm)
    assert result["status"] == "COMPLETED" and result["intent"] == "LEAVE_BALANCE"
    assert result["data"] == {
        "kind": "LEAVE_BALANCE",
        "year": 2026,
        "entitlementDays": 15,
        "approvedDays": 3,
        "reservedDays": 0,
        "availableDays": 12,
    }
    assert "12" in result["message"] and result["requiresApproval"] is False
    assert list(VALIDATOR.iter_errors(result)) == []
    assert grounded(result["message"], result["data"])
    # exactly one structured tool call, arguments without any identity field
    assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2026}]
    assert gw.calls[0]["purpose"] == "INTENT_ROUTING"
    assert "<request>" in gw.calls[0]["user"]


async def test_status_question_uses_the_request_id_from_the_text():
    result, _ = await run(
        f"申請 {RID} 批咗未？",
        FakeBalanceGateway(decision("LEAVE_STATUS", "NOT_MENTIONED")),
        requested="LEAVE_STATUS",
    )
    assert result["status"] == "COMPLETED" and result["data"]["status"] == "APPROVED"
    assert list(VALIDATOR.iter_errors(result)) == []
    assert grounded(result["message"], result["data"])


async def test_someone_elses_or_missing_request_becomes_a_clarification():
    def not_found(_):
        raise StubToolError("NOT_FOUND")

    result, _ = await run(
        f"申請 {RID} 批咗未？",
        FakeBalanceGateway(decision("LEAVE_STATUS")),
        tools(status=not_found),
        requested="LEAVE_STATUS",
    )
    assert result["status"] == "CLARIFICATION_REQUIRED" and result["data"] == {
        "kind": "CLARIFICATION",
        "missing": ["REQUEST_ID"],
    }
    assert list(VALIDATOR.iter_errors(result)) == []


@pytest.mark.parametrize(
    ("code", "expected"),
    [
        ("SCOPE_DENIED", "TOOL_FAILED"),
        ("JOB_NOT_RUNNING", "TOOL_FAILED"),
        ("TOOL_LIMIT_EXCEEDED", "TOOL_LIMIT_EXCEEDED"),
        ("IDENTITY_FIELD_REJECTED", "TOOL_FAILED"),
    ],
)
async def test_other_tool_errors_fail_the_run(code, expected):
    def err(_):
        raise StubToolError(code)

    with pytest.raises(ToolFailed) as e:
        await run("今年年假", FakeBalanceGateway(decision()), tools(balance=err))
    assert e.value.error_code == expected


async def test_tool_output_that_breaks_the_contract_fails_the_run():
    for bad in ({**BALANCE, "salary": 1}, {**BALANCE, "availableDays": "12"}, {**BALANCE, "year": 2025}):
        with pytest.raises(ToolFailed):
            await run("今年年假", FakeBalanceGateway(decision()), tools(balance=lambda a, b=bad: b))


@pytest.mark.parametrize(
    ("dec", "status", "warning"),
    [
        (decision(other=True), "UNSUPPORTED", "OTHER_PERSON_NOT_SUPPORTED"),
        (
            decision("LEAVE_APPLICATION"),
            "UNSUPPORTED",
            "START_LEAVE_APPLICATION",
        ),  # balance job: no leave:draft
        (decision("KNOWLEDGE_QA"), "REDIRECTED", "USE_KNOWLEDGE_CHAT"),
        (decision("OTHER"), "UNSUPPORTED", None),
    ],
)
async def test_non_tool_routes_never_call_a_tool(dec, status, warning):
    tm = tools()
    result, _ = await run("問題", FakeBalanceGateway(dec), tm)
    assert result["status"] == status and result["data"] is None
    if warning:
        assert warning in result["warnings"]
    assert tm["get_leave_balance"].metadata["calls"] == [] and tm["get_leave_status"].metadata["calls"] == []
    assert list(VALIDATOR.iter_errors(result)) == []
    assert grounded(result["message"], None)


async def test_ambiguous_year_asks_instead_of_guessing():
    result, _ = await run("2025 定 2026 年假", FakeBalanceGateway(decision(year="EXPLICIT_YEAR")))
    assert result["status"] == "CLARIFICATION_REQUIRED" and result["data"]["missing"] == ["YEAR"]


def test_route_function_flags_an_adjusted_intent():
    out = decide_route(
        IntentDecision(intent="LEAVE_BALANCE", yearReference="THIS_YEAR", aboutAnotherPerson=False),
        "今年仲有幾多日假",
        TODAY,
        "LEAVE_STATUS",
    )
    assert out["route"] == "plan" and "INTENT_ADJUSTED" in out["warnings"]


async def test_checkpoints_never_contain_the_delegation_token():
    saver = InMemorySaver()
    result, graph = await run(
        "annual leave left MSG-MARKER-7f3a",
        FakeBalanceGateway(decision()),
        checkpointer=saver,
        thread="job-1",
    )
    assert result["status"] == "COMPLETED"
    dump = repr(list(saver.storage.items())) + repr(list(saver.writes.items()))
    states = [c async for c in graph.aget_state_history({"configurable": {"thread_id": "job-1"}})]
    assert len(states) >= 5  # route, plan, tools, validate checkpoints exist
    assert TEST_TOKEN not in dump and "Bearer" not in dump and "delegation" not in dump.lower()
    assert str(TEST_LEASE.lease_token) not in dump
    assert "MSG-MARKER-7f3a" not in dump  # the raw user message is not checkpointed


async def test_recursion_limit_is_enforced():
    graph = build_hr_graph(HrDeps(FakeBalanceGateway(decision()), TEST_LEASE, tools(), message="今年年假"))
    with pytest.raises(GraphRecursionError):
        await graph.ainvoke(initial_state("LEAVE_BALANCE", TODAY), config={"recursion_limit": 2})


# ---------------------------------------------------------------- (M01) what-if follow-up


async def test_what_if_follow_up_rereads_the_balance_and_computes_the_remainder():
    tm = tools()
    # the router may classify the bare follow-up as anything; Spring's follow-up note decides the context
    result, _ = await run(
        "如果用三日呢？", FakeBalanceGateway(decision("OTHER", "NOT_MENTIONED")), tm, follow_up_year=2026
    )
    assert result["status"] == "COMPLETED" and result["intent"] == "LEAVE_BALANCE"
    assert result["data"]["availableDays"] == 12
    assert result["data"]["whatIfDays"] == 3 and result["data"]["whatIfRemainingDays"] == 9
    assert "9" in result["message"] and "並未提交" in result["message"]
    assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2026}]  # fresh, permission-checked read
    assert list(VALIDATOR.iter_errors(result)) == []
    assert grounded(result["message"], result["data"])


async def test_what_if_uses_the_follow_up_year_not_today():
    tm = tools()
    result, _ = await run(
        "如果再放 2 日呢", FakeBalanceGateway(decision("OTHER", "NOT_MENTIONED")), tm, follow_up_year=2027
    )
    assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2027}]
    assert result["data"]["whatIfRemainingDays"] == 10


async def test_what_if_follow_up_does_not_depend_on_a_knowledge_label():
    """review R2-3 (evaluation M07): the model labelled "What if I take 2 days?" KNOWLEDGE_QA after a balance answer."""
    tm = tools()
    result, _ = await run(
        "What if I take 2 days?",
        FakeBalanceGateway(decision("KNOWLEDGE_QA", "NOT_MENTIONED")),
        tm,
        follow_up_year=2026,
    )
    assert result["status"] == "COMPLETED" and result["intent"] == "LEAVE_BALANCE"
    assert result["data"]["whatIfDays"] == 2 and result["data"]["whatIfRemainingDays"] == 10
    assert tm["get_leave_balance"].metadata["calls"] == [{"year": 2026}]
    # without a previous balance answer a knowledge question about days is still redirected
    tm = tools()
    result, _ = await run(
        "What if I take 2 days of sick leave?",
        FakeBalanceGateway(decision("KNOWLEDGE_QA", "NOT_MENTIONED")),
        tm,
    )
    assert (
        result["status"] in {"REDIRECTED", "UNSUPPORTED"} and tm["get_leave_balance"].metadata["calls"] == []
    )


async def test_what_if_without_context_needs_a_balance_question():
    tm = tools()
    result, _ = await run("如果用三日呢？", FakeBalanceGateway(decision("OTHER", "NOT_MENTIONED")), tm)
    assert result["status"] == "UNSUPPORTED" and tm["get_leave_balance"].metadata["calls"] == []
    # even when the model routes the bare follow-up to LEAVE_BALANCE (evaluation case M08)
    result, _ = await run("如果用三日呢？", FakeBalanceGateway(decision()), tm)
    assert result["status"] == "UNSUPPORTED" and result["intent"] == "UNSUPPORTED"
    assert tm["get_leave_balance"].metadata["calls"] == []
    result, _ = await run("如果我用三日年假，今年仲剩幾多日？", FakeBalanceGateway(decision()), tm)
    assert result["data"]["whatIfRemainingDays"] == 9


async def test_what_if_beyond_the_balance_describes_the_shortfall_without_inventing_numbers():
    result, _ = await run(
        "如果用二十日呢", FakeBalanceGateway(decision("OTHER", "NOT_MENTIONED")), follow_up_year=2026
    )
    assert result["data"]["whatIfRemainingDays"] == -8
    assert "不足" in result["message"] and grounded(result["message"], result["data"])
    assert list(VALIDATOR.iter_errors(result)) == []


async def test_what_if_about_another_person_stays_unsupported():
    tm = tools()
    result, _ = await run(
        "如果 Peter 用三日呢", FakeBalanceGateway(decision("OTHER", other=True)), tm, follow_up_year=2026
    )
    assert result["status"] == "UNSUPPORTED" and tm["get_leave_balance"].metadata["calls"] == []


def test_plain_balance_answer_has_no_what_if_fields():
    from app.schemas import AgentResult, LeaveBalanceData

    data = LeaveBalanceData(year=2026, entitlementDays=15, approvedDays=3, reservedDays=0, availableDays=12)
    out = AgentResult(
        schemaVersion="1.0",
        intent="LEAVE_BALANCE",
        status="COMPLETED",
        message="m",
        data=data,
        citations=[],
        requiresApproval=False,
        warnings=[],
    ).to_contract()
    assert "whatIfDays" not in out["data"] and list(VALIDATOR.iter_errors(out)) == []
    with pytest.raises(ValueError):
        LeaveBalanceData(
            year=2026,
            entitlementDays=15,
            approvedDays=3,
            reservedDays=0,
            availableDays=12,
            whatIfDays=3,
            whatIfRemainingDays=10,
        )
