"""leave application graph (H02, H08, ADR-017) with TEST-ONLY tools, gateway and backend."""

import uuid
from datetime import date

import pytest
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command

from app.graphs.hr_graph import HrDeps, ToolFailed, build_hr_graph, initial_state
from tests.unit.fakes import TEST_LEASE, FakeGateway, StubToolError, stub_tool
from tests.unit.test_hr_graph import VALIDATOR, grounded

TODAY = date(2026, 11, 24)
DRAFT_ID = "0b6f7f53-4f8e-4f43-9d47-4c1a1f2a7a10"
CONF_ID = str(uuid.uuid4())
KEY = str(uuid.uuid4())
APPROVAL_ID = str(uuid.uuid4())
POLICY = {
    "leaveType": "ANNUAL",
    "facts": {
        "minWorkingDays": 1,
        "maxWorkingDaysPerRequest": 10,
        "workingDays": "MON-FRI",
        "timezone": "Asia/Hong_Kong",
    },
    "documentReferences": [],
}
BALANCE = {
    "year": 2026,
    "entitlementDays": 15,
    "approvedDays": 3,
    "reservedDays": 0,
    "availableDays": 12,
    "balanceVersion": 4,
}
APP = {"intent": "LEAVE_APPLICATION", "yearReference": "NOT_MENTIONED", "aboutAnotherPerson": False}
SCOPES = frozenset({"leave:read", "leave:validate", "leave:draft"})


def ext(start="EXPLICIT_DATE", end="EXPLICIT_DATE", leave="NOT_MENTIONED"):
    return {
        "leaveType": leave,
        "startReference": start,
        "startWeekday": "NONE",
        "endReference": end,
        "endWeekday": "NONE",
    }


def working_days(a):
    s, e = date.fromisoformat(a["startDate"]), date.fromisoformat(a["endDate"])
    return sum(1 for i in range((e - s).days + 1) if date.fromordinal(s.toordinal() + i).weekday() < 5)


def validate(a):
    days = working_days(a)
    violations = []
    if date.fromisoformat(a["startDate"]) < TODAY:
        violations.append("PAST_DATE")
    if days > 10:
        violations.append("EXCEEDS_MAX_PER_REQUEST")
    return {"valid": not violations, "workingDays": days, "violations": violations, "balanceVersion": 4}


def draft(a):
    d = working_days(a)
    return {
        "draftId": DRAFT_ID,
        "leaveType": "ANNUAL",
        "startDate": a["startDate"],
        "endDate": a["endDate"],
        "validatedDays": d,
        "availableDaysBefore": 12,
        "availableDaysAfter": 12 - d,
        "excludedDates": [],
        "managerDisplayName": "John",
        "balanceVersion": 4,
        "draftVersion": 0,
        "requiredConfirmation": True,
        "expiresAt": "2026-12-01T00:00:00Z",
    }


def status(a, value="APPROVED"):
    return {
        "requestId": a["requestId"],
        "status": value,
        "startDate": "2026-11-30",
        "endDate": "2026-12-02",
        "requestedDays": 3,
    }


def tool_set(**over):
    behaviours = {
        "get_leave_policy": lambda a: POLICY,
        "get_leave_balance": lambda a: {**BALANCE, "year": a["year"]},
        "validate_leave_request": validate,
        "prepare_leave_draft": draft,
        "get_leave_status": status,
    }
    behaviours.update(over)
    return {name: stub_tool(name, b) for name, b in behaviours.items()}


class FakeBackend:
    """TEST-ONLY stand-in for the Spring finalize endpoint."""

    def __init__(self, response=None, error=None):
        self.calls = []
        self.response = response or {
            "requestId": DRAFT_ID,
            "status": "PENDING_APPROVAL",
            "approvalId": APPROVAL_ID,
            "workingDays": 3,
            "replayed": False,
            "violations": [],
        }
        self.error = error

    async def finalize_leave(self, lease, *, draft_id, approval_id, idempotency_key):
        self.calls.append((draft_id, approval_id, idempotency_key))
        if self.error:
            raise self.error
        return self.response


def graph(gateway, tools=None, backend=None, scopes=SCOPES, saver="memory", message=""):
    cp = InMemorySaver() if saver == "memory" else saver
    deps = HrDeps(
        gateway,
        TEST_LEASE,
        tools or tool_set(),
        message=message,
        backend=backend or FakeBackend(),
        scopes=scopes,
        can_pause=cp is not None,
    )
    return build_hr_graph(deps, checkpointer=cp), deps


CONFIG = {"recursion_limit": 30, "configurable": {"thread_id": "job-1"}}


async def start(message, extraction, **kw):
    g, deps = graph(FakeGateway(APP, extraction), message=message, **kw)
    state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=CONFIG)
    return g, deps, state


def confirm():
    return {
        "kind": "USER_CONFIRMATION",
        "approvalId": CONF_ID,
        "decision": "CONFIRMED",
        "idempotencyKey": KEY,
    }


def decided(value="APPROVED"):
    return {"kind": "MANAGER_DECISION", "approvalId": APPROVAL_ID, "decision": value, "idempotencyKey": None}


def assert_contract(result):
    errors = [e.message for e in VALIDATOR.iter_errors(result)]
    assert not errors, errors
    assert grounded(result["message"], result["data"]), result["message"]


async def test_h02_prepares_a_draft_and_pauses_for_confirmation_without_submitting():
    backend = FakeBackend()
    tools = tool_set()
    _, _, state = await start("幫我申請 2026-11-30 至 2026-12-02", ext(), tools=tools, backend=backend)
    (intr,) = state["__interrupt__"]
    assert intr.value["waitFor"] == "USER_CONFIRMATION" and intr.value["resourceId"] == DRAFT_ID
    result = intr.value["result"]
    assert_contract(result)
    assert result["status"] == "WAITING_USER_CONFIRMATION" and result["requiresApproval"] is True
    assert result["data"]["workingDays"] == 3 and result["data"]["availableDaysAfter"] == 9
    assert "3 個工作天" in result["message"]
    assert backend.calls == []  # nothing submitted before the human confirmation
    assert tools["prepare_leave_draft"].metadata["calls"] == [
        {"leaveType": "ANNUAL", "startDate": "2026-11-30", "endDate": "2026-12-02"}
    ]


async def test_h07_h08_confirmation_submits_once_then_waits_for_and_reports_the_manager_decision():
    backend = FakeBackend()
    g, _, _ = await start("幫我申請 2026-11-30 至 2026-12-02", ext(), backend=backend)
    state = await g.ainvoke(Command(resume=confirm()), config=CONFIG)
    assert backend.calls == [(DRAFT_ID, CONF_ID, KEY)]
    (intr,) = state["__interrupt__"]
    assert intr.value["waitFor"] == "MANAGER_APPROVAL" and intr.value["resourceId"] == DRAFT_ID
    pending = intr.value["result"]
    assert_contract(pending)
    assert pending["status"] == "WAITING_APPROVAL" and pending["data"]["status"] == "PENDING_APPROVAL"
    state = await g.ainvoke(Command(resume=decided()), config=CONFIG)
    result = state["result"]
    assert_contract(result)
    assert (result["status"], result["intent"], result["data"]["status"]) == (
        "COMPLETED",
        "LEAVE_APPLICATION",
        "APPROVED",
    )
    assert result["requiresApproval"] is False and len(backend.calls) == 1


async def test_e2e11_rejection_is_reported():
    tools = tool_set(get_leave_status=lambda a: status(a, "REJECTED"))
    g, _, _ = await start("2026-11-30 至 2026-12-02", ext(), tools=tools)
    await g.ainvoke(Command(resume=confirm()), config=CONFIG)
    state = await g.ainvoke(Command(resume=decided("REJECTED")), config=CONFIG)
    assert state["result"]["data"]["status"] == "REJECTED" and "已退回" in state["result"]["message"]


async def test_a_resume_of_the_wrong_kind_never_submits():
    backend = FakeBackend()
    g, _, _ = await start("2026-11-30 至 2026-12-02", ext(), backend=backend)
    with pytest.raises(ToolFailed):
        await g.ainvoke(Command(resume=decided()), config=CONFIG)  # a manager decision is not a confirmation
    with pytest.raises(ToolFailed):
        await g.ainvoke(
            Command(resume={"kind": "USER_CONFIRMATION", "approvalId": CONF_ID, "decision": "CONFIRMED"}),
            config=CONFIG,
        )  # no idempotency key
    with pytest.raises(ToolFailed):
        await g.ainvoke(Command(resume="確認"), config=CONFIG)  # free text is never a confirmation
    assert backend.calls == []


async def test_h03_past_date_is_a_validation_failure_without_a_draft():
    tools = tool_set()
    _, _, state = await start(
        "幫我申請 2026-11-20 的年假", ext(end="NOT_MENTIONED", leave="ANNUAL"), tools=tools
    )
    result = state["result"]
    assert_contract(result)
    assert result["status"] == "VALIDATION_FAILED" and result["data"]["violations"] == ["PAST_DATE"]
    assert result["data"]["availableDays"] == 12 and result["requiresApproval"] is False
    assert tools["prepare_leave_draft"].metadata["calls"] == [] and "__interrupt__" not in state


async def test_h04_duration_above_the_policy_maximum_fails_without_dates():
    tools = tool_set()
    _, _, state = await start(
        "幫我申請 15 個工作日", ext(start="NOT_MENTIONED", end="NOT_MENTIONED"), tools=tools
    )
    result = state["result"]
    assert_contract(result)
    d = result["data"]
    assert result["status"] == "VALIDATION_FAILED" and d["violations"] == ["EXCEEDS_MAX_PER_REQUEST"]
    assert (d["requestedWorkingDays"], d["maxWorkingDaysPerRequest"], d["startDate"], d["availableDays"]) == (
        15,
        10,
        None,
        None,
    )
    assert "10" in result["message"] and "15" in result["message"]
    assert tools["validate_leave_request"].metadata["calls"] == []


async def test_a_duration_within_the_maximum_asks_for_the_dates():
    _, _, state = await start("請 3 日假", ext(start="NOT_MENTIONED", end="NOT_MENTIONED"))
    assert state["result"]["status"] == "CLARIFICATION_REQUIRED"
    assert state["result"]["data"]["missing"] == ["START_DATE", "END_DATE"]


async def test_h05_friday_to_monday_is_two_working_days():
    _, _, state = await start("2026-11-27 至 2026-11-30", ext())
    assert state["__interrupt__"][0].value["result"]["data"]["workingDays"] == 2


async def test_h06_vague_request_asks_for_dates_and_creates_nothing():
    tools = tool_set()
    other = {"intent": "OTHER", "yearReference": "NOT_MENTIONED", "aboutAnotherPerson": False}
    g, _ = graph(
        FakeGateway(other, ext(start="NOT_MENTIONED", end="NOT_MENTIONED")), tools=tools, message="幫我放假"
    )
    state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=CONFIG)
    result = state["result"]
    assert_contract(result)
    assert result["status"] == "CLARIFICATION_REQUIRED" and result["data"]["missing"] == [
        "START_DATE",
        "END_DATE",
    ]
    assert all(t.metadata["calls"] == [] for t in tools.values())


async def test_a_balance_job_cannot_create_a_draft():
    tools = tool_set()
    g, _ = graph(
        FakeGateway(APP), tools=tools, scopes=frozenset({"leave:read"}), message="2026-11-30 至 2026-12-02"
    )
    state = await g.ainvoke(initial_state("LEAVE_BALANCE", TODAY), config=CONFIG)
    assert state["result"]["status"] == "UNSUPPORTED"
    assert "START_LEAVE_APPLICATION" in state["result"]["warnings"]
    assert tools["prepare_leave_draft"].metadata["calls"] == []


async def test_without_a_durable_checkpointer_the_application_is_not_offered():
    g, _ = graph(FakeGateway(APP), saver=None, message="2026-11-30 至 2026-12-02")
    state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY))
    assert state["result"]["status"] == "UNSUPPORTED" and state["result"]["warnings"] == [
        "FEATURE_NOT_AVAILABLE"
    ]


async def test_sick_leave_is_not_supported():
    _, _, state = await start("2026-11-30 病假", ext(end="NOT_MENTIONED", leave="SICK"))
    assert state["result"]["status"] == "UNSUPPORTED"
    assert state["result"]["warnings"] == ["LEAVE_TYPE_NOT_SUPPORTED"]


async def test_another_persons_application_is_refused():
    g, _ = graph(FakeGateway({**APP, "aboutAnotherPerson": True}), message="幫 Peter 申請 2026-11-30")
    state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=CONFIG)
    assert state["result"]["warnings"] == ["OTHER_PERSON_NOT_SUPPORTED"]


async def test_rules_failing_at_submission_report_fresh_java_facts():
    backend = FakeBackend(
        {
            "requestId": DRAFT_ID,
            "status": "CANCELLED",
            "approvalId": None,
            "workingDays": 3,
            "replayed": False,
            "violations": ["INSUFFICIENT_BALANCE"],
        }
    )
    rounds = iter(
        [
            {"valid": True, "workingDays": 3, "violations": [], "balanceVersion": 4},
            {"valid": False, "workingDays": 3, "violations": ["INSUFFICIENT_BALANCE"], "balanceVersion": 5},
        ]
    )
    tools = tool_set(
        validate_leave_request=lambda a: next(rounds),
        get_leave_balance=lambda a: {**BALANCE, "availableDays": 1, "year": a["year"]},
    )
    g, _, _ = await start("2026-11-30 至 2026-12-02", ext(), tools=tools, backend=backend)
    state = await g.ainvoke(Command(resume=confirm()), config=CONFIG)
    result = state["result"]
    assert_contract(result)
    assert result["status"] == "VALIDATION_FAILED" and result["data"]["violations"] == [
        "INSUFFICIENT_BALANCE"
    ]
    assert "__interrupt__" not in state


async def test_a_business_conflict_on_finalize_fails_the_run():
    from app.backend_client import BackendError

    g, _, _ = await start(
        "2026-11-30 至 2026-12-02", ext(), backend=FakeBackend(error=BackendError(409, "CONFIRMATION_STALE"))
    )
    with pytest.raises(ToolFailed):
        await g.ainvoke(Command(resume=confirm()), config=CONFIG)


async def test_a_draft_tool_error_fails_closed():
    def refuse(a):
        raise StubToolError("DRAFT_ALREADY_EXISTS")

    with pytest.raises(ToolFailed):
        await start("2026-11-30 至 2026-12-02", ext(), tools=tool_set(prepare_leave_draft=refuse))


async def test_a_draft_for_other_dates_than_asked_is_rejected():
    with pytest.raises(ToolFailed):
        await start(
            "2026-11-30 至 2026-12-02",
            ext(),
            tools=tool_set(prepare_leave_draft=lambda a: {**draft(a), "endDate": "2026-12-04"}),
        )


async def test_checkpoints_hold_no_raw_message():
    saver = InMemorySaver()
    await start("幫我申請 2026-11-30 至 2026-12-02 MSG-MARK-77", ext(), saver=saver)
    stored = repr(list(saver.storage.items())) + repr(list(saver.writes.items()))
    assert "MSG-MARK-77" not in stored
