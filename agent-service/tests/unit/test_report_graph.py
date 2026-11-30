"""report graph (ADR-018) with TEST-ONLY tools, gateway and backend.

The fixtures mirror the Apex October 2026 golden numbers (R01-R06), but the graph never computes them: they are
the TEST-ONLY tool output standing in for Java's SQL snapshot. What is tested here is the orchestration - which
tools run with which arguments, that the model only writes placeholder text, that metricReferences are exact
snapshot values, the one repair, the HITL pause and that only a recorded human decision publishes.
"""

import json
import re
import unicodedata
import uuid
from datetime import date

import pytest
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command

from app.agents.report_writer import (
    PLACEHOLDER,
    Fact,
    WriterOutput,
    build_summary,
    normalise,
    prompt_facts,
    resolve_period,
    writer_prompt,
)
from app.backend_client import BackendError
from app.graphs.hr_graph import ToolFailed
from app.graphs.report_graph import (
    ReportDeps,
    ReportFailed,
    build_report_graph,
    decide_route,
    decision_message,
    initial_state,
)
from tests.unit.fakes import TEST_LEASE, FakeGateway, StubToolError, stub_tool
from tests.unit.test_hr_graph import VALIDATOR

TODAY = date(2026, 11, 24)
REPORT_ID = "6f0c2a59-8a51-4a1e-9f5e-2b9c4a3d7e11"
SNAPSHOT_ID = "1d2c3b4a-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
APPROVAL_ID = str(uuid.uuid4())
PUBLISH_KEY = str(uuid.uuid4())
DOC_1 = "8424e125-1f60-5c0c-acf2-a2988775dfcb"
DOC_2 = "740ab3fa-53d1-5c42-b2b0-f8d5554d1b0c"
GEN_SCOPES = frozenset({"mcp:tools", "report:read", "knowledge:read", "report:draft"})
PARAMS = {"reportId": REPORT_ID, "template": "HR_MONTHLY", "period": "2026-10", "departmentId": None}


def fact(key, display, value, numeric=True):
    return {"key": key, "display": display, "value": value, "numeric": numeric}


FACTS = [
    fact("period.current", "2026-10", None, False),
    fact("period.previous", "2026-09", None, False),
    fact("scope.name", "Apex Trading Limited", None, False),
    fact("headcount.current", "120", 120),
    fact("headcount.previous", "112", 112),
    fact("headcount.change", "+8", 8),
    fact("headcount.changePct", "+7.14%", 7.14),
    fact("newJoiners.current", "11", 11),
    fact("departures.current", "3", 3),
    fact("leaveUsageDays.current", "106", 106),
    fact("leaveUsageDays.previous", "90", 90),
    fact("leaveUsageDays.changePct", "+17.78%", 17.78),
    fact("headcountGrowth", "+7.14%", 7.14),
    fact("dept.IT.name", "Information Technology", None, False),
    fact("dept.IT.headcount.change", "+7", 7),
    fact("dept.IT.leaveUsageDays.changePct", "N/A", None),
    fact("headcount.topIncrease.department", "Information Technology", None, False),
    fact("headcount.topIncrease.change", "+7", 7),
]
STATS = {
    "metricSnapshotId": SNAPSHOT_ID,
    "checksum": "a" * 64,
    "period": "2026-10",
    "comparisonPeriod": "2026-09",
    "scope": {"type": "TENANT", "departmentId": None, "name": "Apex Trading Limited"},
    "metrics": {"headcount": 120},
    "facts": FACTS,
}
SEARCH = {
    "chunks": [],
    "classification": "INTERNAL",
    "citations": [
        {
            "documentId": DOC_1,
            "documentVersionId": str(uuid.uuid4()),
            "title": "HR Reporting Policy",
            "chunkIndex": 0,
        },
        {
            "documentId": DOC_1,
            "documentVersionId": str(uuid.uuid4()),
            "title": "HR Reporting Policy",
            "chunkIndex": 3,
        },
        {
            "documentId": DOC_2,
            "documentVersionId": str(uuid.uuid4()),
            "title": "Headcount Definitions",
            "chunkIndex": 1,
        },
        {
            "documentId": str(uuid.uuid4()),
            "documentVersionId": str(uuid.uuid4()),
            "title": "third",
            "chunkIndex": 0,
        },
    ],
}
GOOD = {
    "headline": "{{scope.name}} {{period.current}} 在職人數 {{headcount.current}} 人",
    "keyFindings": [
        "在職人數由 {{headcount.previous}} 增至 {{headcount.current}}，增長 {{headcountGrowth}}。",
        "本月入職 {{newJoiners.current}} 人，離職 {{departures.current}} 人。",
        "{{headcount.topIncrease.department}} 人數變化 {{headcount.topIncrease.change}}。",
    ],
    "risks": ["年假使用日數變化 {{leaveUsageDays.changePct}}，需留意人手安排。"],
}
FABRICATED = {"headline": "在職人數 125 人", "keyFindings": ["IT 增加 7 人，因為業務擴張。"], "risks": []}


def prepared(version=1):
    def run(a):
        return {
            "reportId": REPORT_ID,
            "version": version,
            "contentHash": "b" * 64,
            "validationResult": {"valid": True, "errors": []},
        }

    return run


def rejected_draft(*errors):
    def run(a):
        return {
            "reportId": REPORT_ID,
            "version": 0,
            "contentHash": None,
            "validationResult": {"valid": False, "errors": list(errors)},
        }

    return run


def tool_set(**over):
    behaviours = {
        "get_department_statistics": lambda a: STATS,
        "search_knowledge": lambda a: SEARCH,
        "prepare_report_draft": prepared(),
        "get_report_status": lambda a: {
            "reportId": a["reportId"],
            "status": "PUBLISHED",
            "period": "2026-10",
            "version": 2,
            "scopeType": "TENANT",
            "approvalStatus": "APPROVED",
            "failureReason": None,
        },
    }
    behaviours.update(over)
    return {name: stub_tool(name, b) for name, b in behaviours.items()}


class FakeBackend:
    """TEST-ONLY stand-in for the Spring finalize/report endpoint."""

    def __init__(self, response=None, error=None):
        self.calls = []
        self.response = response or {
            "reportId": REPORT_ID,
            "reportVersion": 1,
            "status": "PUBLISHED",
            "replayed": False,
        }
        self.error = error

    async def finalize_report(self, lease, *, report_id, approval_id, idempotency_key):
        self.calls.append((report_id, approval_id, idempotency_key))
        if self.error:
            raise self.error
        return self.response


CONFIG = {"recursion_limit": 30, "configurable": {"thread_id": "report-job-1"}}


def graph(gateway, tools=None, backend=None, scopes=GEN_SCOPES, saver="memory", message=""):
    cp = InMemorySaver() if saver == "memory" else saver
    deps = ReportDeps(
        gateway,
        TEST_LEASE,
        tools if tools is not None else tool_set(),
        message=message,
        backend=backend or FakeBackend(),
        scopes=scopes,
        can_pause=cp is not None,
    )
    return build_report_graph(deps, checkpointer=cp)


def approved():
    return {
        "kind": "REPORT_DECISION",
        "approvalId": APPROVAL_ID,
        "decision": "APPROVED",
        "idempotencyKey": PUBLISH_KEY,
    }


def rejected():
    return {
        "kind": "REPORT_DECISION",
        "approvalId": APPROVAL_ID,
        "decision": "REJECTED",
        "idempotencyKey": None,
    }


def grounded(message, data):
    """Python mirror of AgentResultVerifier.verifyMessage for report results (reportId + period parts)."""
    allowed = set()
    for k, v in (data or {}).items():
        if isinstance(v, int) and not isinstance(v, bool):
            allowed.add(v)
        elif k == "period" and isinstance(v, str):
            allowed.update(int(x) for x in v.split("-"))
    text = unicodedata.normalize("NFKC", message)
    if data and data.get("reportId"):
        text = text.replace(data["reportId"], " ")
    return all(int(n) in allowed for n in re.findall(r"\d+", text))


def assert_contract(result):
    errors = [e.message for e in VALIDATOR.iter_errors(result)]
    assert not errors, errors
    assert result["schemaVersion"] == "1.2"
    assert grounded(result["message"], result["data"]), result["message"]


# ---------------------------------------------------------------------------------------------------- routing


def test_routing_prefers_report_parameters_and_never_trusts_the_message_for_scope():
    out = decide_route("REPORT_GENERATION", "生成 2025-01 IT 部門月報", TODAY, PARAMS, GEN_SCOPES, True)
    assert out["route"] == "statistics" and out["period"] == "2026-10" and out["department_id"] is None
    chat = decide_route("REPORT_GENERATION", "幫我生成上個月 HR 月報", TODAY, None, GEN_SCOPES, True)
    assert chat == {
        "route": "statistics",
        "intent": "REPORT_GENERATION",
        "period": "2026-10",
        "department_id": None,
    }
    assert decide_route("REPORT_GENERATION", "幫我出月報", TODAY, None, GEN_SCOPES, True)["missing"] == [
        "PERIOD"
    ]
    assert decide_route("REPORT_GENERATION", "x", TODAY, PARAMS, GEN_SCOPES, False)["warnings"] == [
        "FEATURE_NOT_AVAILABLE"
    ]  # no durable checkpointer -> never a pause that cannot survive
    with pytest.raises(ToolFailed):
        decide_route("REPORT_GENERATION", "x", TODAY, PARAMS, GEN_SCOPES - {"report:draft"}, True)
    with pytest.raises(ToolFailed):
        decide_route("REPORT_GENERATION", "x", TODAY, {**PARAMS, "period": "2026-13"}, GEN_SCOPES, True)


def test_status_routing_needs_exactly_one_report_id():
    assert decide_route("REPORT_STATUS", f"報告 {REPORT_ID.upper()} 狀態", TODAY, None, GEN_SCOPES, True) == {
        "route": "status",
        "intent": "REPORT_STATUS",
        "report_id": REPORT_ID,
    }
    assert decide_route("REPORT_STATUS", "我份報告點樣", TODAY, None, GEN_SCOPES, True)["missing"] == [
        "REPORT_ID"
    ]
    two = f"{REPORT_ID} {uuid.uuid4()}"
    assert decide_route("REPORT_STATUS", two, TODAY, None, GEN_SCOPES, True)["route"] == "clarify"


@pytest.mark.parametrize(
    ("message", "period"),
    [
        ("生成 2026年10月 HR 月報", "2026-10"),
        ("2026-09 report", "2026-09"),
        ("generate 2026-12 hr report", "2026-12"),
        ("上個月", "2026-10"),
        ("last month report", "2026-10"),
        ("10月月報", "2026-10"),
        ("12月月報", "2025-12"),
        ("出份月報", None),
    ],
)
def test_resolve_period(message, period):
    assert resolve_period(message, TODAY) == period


def test_resolve_period_wraps_january():
    assert resolve_period("上月", date(2027, 1, 5)) == "2026-12"


# ---------------------------------------------------------------------------------------------------- writer


def test_summary_uses_exact_snapshot_values_built_by_code():
    facts = [Fact.model_validate(f) for f in FACTS]
    out = WriterOutput.model_validate(
        {
            **GOOD,
            "headline": "{{ scope.name }} 在職 {{headcount.current}}",
            "risks": ["{{dept.IT.leaveUsageDays.changePct}} {{madeUp.key}}"],
        }
    )
    s = build_summary(out, facts, [{"documentId": DOC_1, "documentVersionId": DOC_2, "chunkIndex": 0}])
    assert s["headline"] == "{{scope.name}} 在職 {{headcount.current}}"
    refs = {r["key"]: r["value"] for r in s["metricReferences"]}
    assert refs["headcount.current"] == 120 and refs["headcountGrowth"] == 7.14
    assert refs["dept.IT.leaveUsageDays.changePct"] is None  # N/A stays null, never 0
    assert "scope.name" not in refs and "madeUp.key" not in refs  # text facts / unknown keys: Java decides
    assert len(s["metricReferences"]) == len(refs)
    assert json.dumps(s["metricReferences"]).count("120") == 1


def test_normalise_only_rewrites_the_report_month_and_redundant_percent_signs():
    by_key = {f["key"]: Fact.model_validate(f) for f in FACTS}
    # observed qwen3:4b output: literal month in the headline, '%' after a percentage placeholder
    assert normalise("2026年10月 Apex 人力動態摘要", by_key) == "{{period.current}} Apex 人力動態摘要"
    assert (
        normalise("較 2026 年 9 月增長 {{headcount.changePct}}%", by_key)
        == "較 {{period.previous}}變動 {{headcount.changePct}}"
    )  # signed value: the direction word becomes 變動
    assert normalise("2026-10 與 2026/09", by_key) == "{{period.current}} 與 {{period.previous}}"
    assert normalise("{{headcount.changePct}} ％", by_key) == "{{headcount.changePct}}"
    # a metric placeholder whose value is not a percentage keeps its '%' -> Java rejects LITERAL_NUMBER
    assert normalise("{{headcount.current}}%", by_key) == "{{headcount.current}}%"
    # other months and typed metric numbers are never touched
    assert normalise("2026年11月 人數 120", by_key) == "2026年11月 人數 120"
    assert normalise("2026-100", by_key) == "2026-100"
    assert normalise("2026年1月", by_key) == "2026年1月"


def test_summary_text_is_normalised_before_references_are_built():
    facts = [Fact.model_validate(f) for f in FACTS]
    out = WriterOutput.model_validate(
        {
            "headline": "2026年10月 人手 {{headcount.current}}",
            "keyFindings": ["增長 {{headcountGrowth}}%"],
            "risks": [],
        }
    )
    s = build_summary(out, facts, [])
    assert s["headline"] == "{{period.current}} 人手 {{headcount.current}}"
    assert s["keyFindings"] == ["變動 {{headcountGrowth}}"]
    assert {r["key"] for r in s["metricReferences"]} == {"headcount.current", "headcountGrowth"}


def test_prompt_lists_only_placeholders_and_keeps_department_detail_small():
    facts = [Fact.model_validate(f) for f in FACTS] + [
        Fact(key=f"dept.D{i}.departures.previous", display="1", value=1, numeric=True) for i in range(50)
    ]
    keys = {f.key for f in prompt_facts(facts)}
    assert "dept.IT.headcount.change" in keys and "headcount.topIncrease.change" in keys
    assert not any(k.endswith("departures.previous") and k.startswith("dept.") for k in keys)


# ---------------------------------------------------------------------------------------------------- graph


async def test_generation_snapshots_cites_sources_writes_placeholders_and_pauses_for_approval():
    gateway = FakeGateway(GOOD)
    tools = tool_set()
    backend = FakeBackend()
    g = graph(gateway, tools, backend)
    state = await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    (intr,) = state["__interrupt__"]
    assert intr.value["waitFor"] == "REPORT_APPROVAL" and intr.value["resourceId"] == REPORT_ID
    pending = intr.value["result"]
    assert_contract(pending)
    assert pending["status"] == "WAITING_APPROVAL" and pending["requiresApproval"] is True
    assert pending["data"] == {
        "kind": "REPORT_STATUS",
        "reportId": REPORT_ID,
        "status": "WAITING_APPROVAL",
        "period": "2026-10",
        "scopeType": "TENANT",
        "versionNumber": 1,
    }
    assert backend.calls == []  # nothing published before an independent approver decides
    assert tools["get_department_statistics"].metadata["calls"] == [{"period": "2026-10"}]
    (call,) = tools["prepare_report_draft"].metadata["calls"]
    assert call["reportType"] == "HR_MONTHLY" and call["metricSnapshotId"] == SNAPSHOT_ID
    summary = call["summary"]
    # at most two sources, one per document, straight from the ACL-filtered search citations
    assert [s["documentId"] for s in summary["sourceRefs"]] == [DOC_1, DOC_2]
    assert {r["key"]: r["value"] for r in summary["metricReferences"]}["headcount.current"] == 120
    for text in [summary["headline"], *summary["keyFindings"], *summary["risks"]]:
        assert not re.search(r"\d", PLACEHOLDER.sub("", text))
    (model_call,) = gateway.calls
    assert model_call["purpose"] == "REPORT_WRITING"
    assert "{{headcount.current}} = 120" in model_call["user"] and "HR Reporting Policy" in model_call["user"]
    assert "chunks" not in model_call["user"]


async def test_approval_publishes_once_through_the_controlled_action():
    backend = FakeBackend()
    g = graph(FakeGateway(GOOD), backend=backend)
    await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    state = await g.ainvoke(Command(resume=approved()), config=CONFIG)
    assert backend.calls == [(REPORT_ID, APPROVAL_ID, PUBLISH_KEY)]
    result = state["result"]
    assert_contract(result)
    assert result["status"] == "COMPLETED" and result["data"]["status"] == "PUBLISHED"
    assert result["message"] == decision_message("PUBLISHED", "2026-10", 1)


async def test_rejection_completes_without_publishing():
    backend = FakeBackend()
    g = graph(FakeGateway(GOOD), backend=backend)
    await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    state = await g.ainvoke(Command(resume=rejected()), config=CONFIG)
    assert backend.calls == []
    assert_contract(state["result"])
    assert state["result"]["data"]["status"] == "REJECTED" and "拒絕" in state["result"]["message"]


async def test_a_wrong_or_keyless_resume_never_publishes():
    for value in (
        {**approved(), "kind": "MANAGER_DECISION"},
        {**approved(), "idempotencyKey": None},
        {**approved(), "decision": "CONFIRMED"},
        {"decision": "APPROVED"},
    ):
        backend = FakeBackend()
        g = graph(FakeGateway(GOOD), backend=backend)
        await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
        with pytest.raises(ToolFailed):
            await g.ainvoke(Command(resume=value), config=CONFIG)
        assert backend.calls == []


async def test_a_finalize_conflict_fails_the_job_and_a_mismatched_response_is_refused():
    g = graph(FakeGateway(GOOD), backend=FakeBackend(error=BackendError(409, "REPORT_SOURCES_CHANGED")))
    await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    with pytest.raises(ToolFailed):
        await g.ainvoke(Command(resume=approved()), config=CONFIG)
    g = graph(
        FakeGateway(GOOD),
        backend=FakeBackend(
            response={"reportId": REPORT_ID, "reportVersion": 2, "status": "PUBLISHED", "replayed": False}
        ),
    )
    await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    with pytest.raises(ToolFailed):
        await g.ainvoke(Command(resume=approved()), config=CONFIG)


async def test_fabricated_numbers_get_one_repair_with_the_validator_codes():
    calls = {"n": 0}

    def prepare(a):
        calls["n"] += 1
        if calls["n"] == 1:
            return rejected_draft("LITERAL_NUMBER", "CAUSAL_SPECULATION")(a)
        return prepared()(a)

    gateway = FakeGateway(FABRICATED, GOOD)
    g = graph(gateway, tool_set(prepare_report_draft=prepare))
    state = await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    assert state["__interrupt__"][0].value["result"]["data"]["versionNumber"] == 1
    assert len(gateway.calls) == 2 and calls["n"] == 2
    repair = gateway.calls[1]["user"]
    assert "LITERAL_NUMBER" in repair and "CAUSAL_SPECULATION" in repair
    assert (
        "125" not in repair and "因為" not in repair
    )  # rejected numbers and reasons are masked before echoing
    assert "IT 增加 ＊ 人，〔推測〕業務擴張" in repair


async def test_still_invalid_after_the_repair_fails_with_report_validation_failed():
    gateway = FakeGateway(FABRICATED, FABRICATED)
    g = graph(gateway, tool_set(prepare_report_draft=rejected_draft("METRIC_MISMATCH:headcount.current")))
    with pytest.raises(ReportFailed) as e:
        await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG)
    assert e.value.error_code == "REPORT_VALIDATION_FAILED" and len(gateway.calls) == 2


async def test_api_report_without_permission_fails_but_chat_answers_unsupported():
    denied = tool_set(
        get_department_statistics=lambda a: (_ for _ in ()).throw(StubToolError("REPORT_NOT_PERMITTED"))
    )
    with pytest.raises(ReportFailed) as e:
        await graph(FakeGateway(), denied).ainvoke(
            initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG
        )
    assert e.value.error_code == "REPORT_NOT_PERMITTED"
    gateway = FakeGateway()
    state = await graph(gateway, denied, message="生成 2026-10 HR 月報").ainvoke(
        initial_state("REPORT_GENERATION", TODAY, None), config=CONFIG
    )
    result = state["result"]
    assert_contract(result)
    assert result["status"] == "UNSUPPORTED" and result["warnings"] == ["REPORT_NOT_PERMITTED"]
    assert gateway.calls == []  # no model call, no draft


async def test_an_incomplete_month_asks_again():
    incomplete = tool_set(
        get_department_statistics=lambda a: (_ for _ in ()).throw(StubToolError("PERIOD_NOT_COMPLETE"))
    )
    state = await graph(FakeGateway(), incomplete, message="生成 2026-11 月報").ainvoke(
        initial_state("REPORT_GENERATION", TODAY, None), config=CONFIG
    )
    assert_contract(state["result"])
    assert state["result"]["data"]["missing"] == ["PERIOD"] and "已完結" in state["result"]["message"]


@pytest.mark.parametrize(
    "message",
    [
        "生成 2026-10 IT 部門 HR 月報",
        "generate 2026-10 HR report for my department",
        "generate 2026-10 IT HR report",
        "generate 2026-10 Finance HR report",
        "generate 2026-10 HR report for Information Technology",
        "generate 2026-10 hr report for it",
        "generate 2026-10 HR report for Human Resources",
        "generate 2026-10 HR report for an unknown scope",
        "生成 2026-10 某個範圍的 HR 月報",
        f"generate 2026-10 HR report for {uuid.uuid4()}",
    ],
)
async def test_chat_department_scope_is_never_silently_widened(message):
    gateway = FakeGateway()
    state = await graph(gateway, tools={}, message=message).ainvoke(
        initial_state("REPORT_GENERATION", TODAY, None), config=CONFIG
    )
    assert_contract(state["result"])
    assert state["result"]["status"] == "CLARIFICATION_REQUIRED"
    assert state["result"]["data"]["missing"] == ["REPORT_SCOPE"]
    assert "部門" in state["result"]["message"] and "報告" in state["result"]["message"]
    assert gateway.calls == []  # no tools supplied: statistics, draft or publish calls would fail this test


@pytest.mark.parametrize(
    "message",
    [
        "generate 2026-10 hr report",
        "generate HR report for 2026-10 please",
        "generate HR report for last month",
        "generate 2026-10 HR report for the whole company",
        "生成 2026-10 全公司 HR 月報",
        "生成 2026-10 人事月報",
        "生成 2026-10 人力資源月報",
        "generate 2026-10 Human Resources report",
    ],
)
def test_chat_time_references_and_explicit_whole_company_scope_are_not_department_hints(message):
    assert decide_route("REPORT_GENERATION", message, TODAY, None, GEN_SCOPES, True)["route"] == "statistics"


def test_generic_personnel_report_without_month_asks_for_period_not_department_scope():
    route = decide_route("REPORT_GENERATION", "生成人事月報", TODAY, None, GEN_SCOPES, True)
    assert route["missing"] == ["PERIOD"]


async def test_a_drifted_statistics_answer_fails_closed():
    for bad in (
        {**STATS, "period": "2026-09"},
        {**STATS, "extra": 1},
        {**STATS, "scope": {**STATS["scope"], "departmentId": str(uuid.uuid4())}},
    ):
        with pytest.raises(ToolFailed):
            await graph(FakeGateway(GOOD), tool_set(get_department_statistics=lambda a, b=bad: b)).ainvoke(
                initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG
            )


async def test_sources_are_optional_and_never_block_a_report():
    tools = tool_set(search_knowledge=lambda a: (_ for _ in ()).throw(StubToolError("NOT_FOUND")))
    state = await graph(FakeGateway(GOOD), tools).ainvoke(
        initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG
    )
    assert state["__interrupt__"]
    assert tools["prepare_report_draft"].metadata["calls"][0]["summary"]["sourceRefs"] == []
    tools = tool_set()
    del tools["search_knowledge"]
    state = await graph(FakeGateway(GOOD), tools).ainvoke(
        initial_state("REPORT_GENERATION", TODAY, PARAMS), config=CONFIG
    )
    assert state["__interrupt__"]


async def test_report_status_answers_from_the_tool_and_hides_invisible_reports():
    g = graph(FakeGateway(), message=f"報告 {REPORT_ID} 狀態", scopes=GEN_SCOPES - {"report:draft"})
    state = await g.ainvoke(initial_state("REPORT_STATUS", TODAY, None), config=CONFIG)
    assert_contract(state["result"])
    assert state["result"]["data"]["status"] == "PUBLISHED" and state["result"]["data"]["versionNumber"] == 2
    hidden = tool_set(get_report_status=lambda a: (_ for _ in ()).throw(StubToolError("NOT_FOUND")))
    state = await graph(FakeGateway(), hidden, message=f"{REPORT_ID}").ainvoke(
        initial_state("REPORT_STATUS", TODAY, None), config={**CONFIG, "configurable": {"thread_id": "s2"}}
    )
    assert_contract(state["result"])
    assert state["result"]["status"] == "CLARIFICATION_REQUIRED"


async def test_checkpoints_hold_neither_message_nor_writer_secrets():
    saver = InMemorySaver()
    g = graph(FakeGateway(GOOD), saver=saver, message="生成 2026-10 月報 MSG-MARK-77")
    await g.ainvoke(initial_state("REPORT_GENERATION", TODAY, None), config=CONFIG)
    stored = repr(list(saver.storage.items())) + repr(list(saver.writes.items()))
    assert "MSG-MARK-77" not in stored


def test_repair_prompt_explains_codes_and_masks_the_rejected_sentences():
    facts = [
        Fact(key="headcount.current", display="120", value=120, numeric=True),
        Fact(key="dept.IT.name", display="IT", value=None, numeric=False),
    ]
    previous = {
        "headline": "{{dept.IT.name}} 在職 125 人（12.5%）",
        "keyFindings": ["IT 部門離職增加，因為業務擴張"],
        "risks": ["由於 ３ 人離職"],
    }
    text = writer_prompt(
        "2026-10", "Apex", facts, [], ["LITERAL_DEPARTMENT", "UNKNOWN_PLACEHOLDER"], previous
    )
    assert (
        "LITERAL_DEPARTMENT：直接寫了部門名稱" in text and "UNKNOWN_PLACEHOLDER：使用了清單以外的 key" in text
    )
    assert "- {{dept.IT.name}} 在職 ＊ 人（＊）" in text  # the placeholder key itself is kept intact
    assert "- IT 部門離職增加，〔推測〕業務擴張" in text and "- 〔推測〕 ＊ 人離職" in text
    assert "125" not in text and "12.5" not in text and "因為" not in text and "由於" not in text
    assert "被拒絕" not in writer_prompt(
        "2026-10", "Apex", facts, [], None, previous
    )  # first attempt: no echo


def test_repair_hints_name_the_missing_department_placeholder_and_the_direction_fix():
    from app.agents.report_writer import repair_hint

    assert "{{departures.topIncrease.department}}" in repair_hint(
        "DEPARTMENT_NOT_NAMED:departures.topIncrease.change"
    )
    assert "{{dept.OPS.name}}" in repair_hint("DEPARTMENT_NOT_NAMED:dept.OPS.headcount.change")
    assert "變動 {{headcount.change}}" in repair_hint("DIRECTION_MISMATCH:headcount.change")
    assert repair_hint("SOMETHING_NEW") == "請按規則修正"


def test_rejected_cjk_numerals_and_other_causal_words_are_masked_too():
    facts = [Fact(key="headcount.current", display="120", value=120, numeric=True)]
    previous = {
        "headline": "人數為一百二十，較上月多出十二人，受招聘季影響",
        "keyFindings": ["增加①人，as a result of hiring"],
        "risks": [],
    }
    text = writer_prompt("2026-10", "Apex", facts, [], ["LITERAL_NUMBER"], previous)
    for leaked in ("一百二十", "十二", "招聘季影響", "①", "as a result"):
        assert leaked not in text


def test_direction_word_before_a_signed_change_placeholder_becomes_neutral():
    from app.agents.report_writer import WriterOutput, build_summary

    facts = [
        Fact(key="headcount.change", display="+8", value=8, numeric=True),
        Fact(key="departures.change", display="-1", value=-1, numeric=True),
        Fact(key="leaveUsageDays.topIncrease.change", display="+7", value=7, numeric=True),
        Fact(key="headcount.current", display="120", value=120, numeric=True),
    ]
    out = WriterOutput(
        headline="摘要",
        keyFindings=[
            "在職 {{headcount.current}} 人，較上月增加 {{headcount.change}} 人",
            "離職人數減少{{departures.change}} 人",
            "增加最多（{{leaveUsageDays.topIncrease.change}} 日）",
        ],
        risks=[],
    )
    s = build_summary(out, facts, [])
    assert s["keyFindings"][0] == "在職 {{headcount.current}} 人，較上月變動 {{headcount.change}} 人"
    assert s["keyFindings"][1] == "離職人數變動 {{departures.change}} 人"
    # not directly before the placeholder: left for the Java validator to judge
    assert s["keyFindings"][2] == "增加最多（{{leaveUsageDays.topIncrease.change}} 日）"


def test_prompt_shows_department_placeholders_but_not_their_names():
    facts = [
        Fact(key="departures.topIncrease.department", display="IT", value=None, numeric=False),
        Fact(key="dept.FIN.name", display="Finance", value=None, numeric=False),
        Fact(key="departures.topIncrease.change", display="+2", value=2, numeric=True),
    ]
    text = writer_prompt("2026-10", "Apex", facts, [])
    assert "{{departures.topIncrease.department}} = （部門名稱）" in text
    assert "{{dept.FIN.name}} = （部門名稱）" in text
    assert "= IT" not in text and "Finance" not in text
    assert "{{departures.topIncrease.change}} = +2" in text


def test_direction_word_is_neutralised_only_when_it_agrees_with_the_sign():
    # review R4-1: a contradicting word must reach the Java DIRECTION_MISMATCH rule instead of being silenced
    from app.agents.report_writer import normalise_direction

    by_key = {
        f.key: f
        for f in [
            Fact(key="departures.change", display="+2", value=2, numeric=True),
            Fact(key="headcount.change", display="-3", value=-3, numeric=True),
            Fact(key="newJoiners.change", display="0", value=0, numeric=True),
            Fact(key="departures.changePct", display="N/A", value=None, numeric=True),
        ]
    }
    assert (
        normalise_direction("離職減少 {{departures.change}}，情況改善", by_key)
        == "離職減少 {{departures.change}}，情況改善"
    )
    assert normalise_direction("人數增加 {{headcount.change}}", by_key) == "人數增加 {{headcount.change}}"
    assert normalise_direction("離職增加 {{departures.change}}", by_key) == "離職變動 {{departures.change}}"
    assert normalise_direction("人數下降{{headcount.change}}", by_key) == "人數變動 {{headcount.change}}"
    # zero, N/A and unknown keys: no sign to agree with -> untouched
    assert normalise_direction("新人增加 {{newJoiners.change}}", by_key) == "新人增加 {{newJoiners.change}}"
    assert normalise_direction("增加 {{departures.changePct}}", by_key) == "增加 {{departures.changePct}}"
    assert normalise_direction("增加 {{made.up.change}}", by_key) == "增加 {{made.up.change}}"
    assert normalise_direction("增加 {{departures.change}}", None) == "增加 {{departures.change}}"


def test_direction_word_with_le_is_replaced_whole():
    # review R4-2: "減少了" used to become "減變動", "增多了" -> "增變動"
    from app.agents.report_writer import normalise_direction

    by_key = {
        f.key: f
        for f in [
            Fact(key="headcount.change", display="-3", value=-3, numeric=True),
            Fact(key="departures.change", display="+2", value=2, numeric=True),
        ]
    }
    assert normalise_direction("人數減少了 {{headcount.change}}", by_key) == "人數變動 {{headcount.change}}"
    assert normalise_direction("人數少了{{headcount.change}}", by_key) == "人數變動 {{headcount.change}}"
    assert normalise_direction("離職增多了{{departures.change}}", by_key) == "離職變動 {{departures.change}}"
    assert normalise_direction("離職多出了 {{departures.change}}", by_key) == "離職變動 {{departures.change}}"
    assert normalise_direction("離職多了 {{departures.change}}", by_key) == "離職變動 {{departures.change}}"
    # contradicting forms with 了 stay complete (no fragment left behind)
    assert normalise_direction("人數增加了 {{headcount.change}}", by_key) == "人數增加了 {{headcount.change}}"
    assert normalise_direction("缺少了 {{departures.change}}", by_key) == "缺少了 {{departures.change}}"


def test_prompt_labels_the_report_scope_separately_from_departments():
    # review R4-3: {{scope.name}} is the tenant (or the department of a department report), not a department name
    facts = [
        Fact(key="scope.name", display="Apex Technologies", value=None, numeric=False),
        Fact(key="dept.IT.name", display="IT", value=None, numeric=False),
    ]
    text = writer_prompt("2026-10", "Apex", facts, [])
    assert "{{scope.name}} = （報告範圍名稱）" in text
    assert "{{dept.IT.name}} = （部門名稱）" in text
    assert "Apex Technologies" not in text


def test_fixed_messages_carry_no_unverifiable_numbers():
    """Spring's verifier rejects a number in the message that is not a field of the result data; the fixed
    clarification / refusal texts have no data numbers, so they must not contain digits."""
    from app.graphs import report_graph as rg

    texts = [
        *rg.CLARIFY_MESSAGE.values(),
        rg.NOT_FOUND_MESSAGE,
        rg.NOT_PERMITTED_MESSAGE,
        rg.PERIOD_NOT_COMPLETE_MESSAGE,
    ]
    assert all(not re.search(r"\d", t) for t in texts), [t for t in texts if re.search(r"\d", t)]
