"""Report agent graph (ADR-018).

    START -> route --(REPORT_GENERATION)--> statistics -> sources -> write -> prepare --(valid)--> await_approval
                   |                                                ^          |
                   |                                                +-(repair, once)
                   |                                                           \\-(still invalid)-> REPORT_VALIDATION_FAILED
                   \\-(REPORT_STATUS + report id)--> status -> END
                   \\-(missing period / id)--------> clarify -> END
                   \\-(not permitted, chat)--------> unsupported -> END

    await_approval [interrupt: REPORT_APPROVAL, job WAITING_APPROVAL]
        --(APPROVED)--> publish (Spring finalize = FINALIZE_REPORT controlled action, publishes exactly once) -> END
        --(REJECTED)--> rejected -> END

* Numbers come only from Java: get_department_statistics computes the metrics by SQL in one snapshot and stores
  them as an immutable, checksummed metric snapshot. The LLM (REPORT_WRITING via the Spring Model Gateway, local
  model) writes placeholder text only; Spring's validator rejects literal numbers, unknown placeholders,
  mismatched values and causal speculation.
* RAG: search_knowledge (ACL enforced by Spring for the job owner) supplies at most two source references; only
  their titles reach the prompt. Spring re-checks that the owner may read each source, on draft and on publish.
* The pause is a LangGraph ``interrupt()``; only an independent HR Manager's decision recorded by Spring resumes
  it. The agent can neither approve nor publish without that decision (finalize checks the approval).
* User-facing messages are rendered by code from tool data (same wording as ReportAgentService).
"""

from __future__ import annotations

import operator
import re
from dataclasses import dataclass
from datetime import date
from typing import Annotated, Any, Literal, TypedDict

from langchain_core.messages import AIMessage, ToolMessage
from langchain_core.tools import BaseTool
from langgraph.graph import END, START, StateGraph
from langgraph.prebuilt import ToolNode
from langgraph.types import interrupt
from pydantic import BaseModel, ConfigDict, Field, StrictInt, ValidationError

from app.agents.intent_router import normalize
from app.agents.report_writer import (
    PERIOD,
    WRITER_PROMPT,
    WRITER_SCHEMA,
    Fact,
    WriterOutput,
    build_summary,
    resolve_period,
    writer_prompt,
)
from app.backend_client import BackendError, Lease, LeaseLost
from app.graphs.hr_graph import ToolFailed
from app.mcp_client import tool_error_code
from app.model_gateway import ModelGateway
from app.schemas import AgentResult, ClarificationData, JobResume, ReportStatusData

RECURSION_LIMIT = 30
REPORT_DRAFT_SCOPE = "report:draft"
MAX_SOURCES = 2
WRITER_MAX_TOKENS = 1024
SOURCE_QUERY = "HR 月報 人手編制 入職 離職 年假 指標定義 報告政策"
UUID_RE = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
# Chat has no trusted department selector. Explicit scope hints must never be silently widened to the tenant.
# Department ids and authorization are selected/validated by the existing Reports form and Spring API.
DEPARTMENT_SCOPE = re.compile(
    r"\b(?:department|dept|team|division|finance|operations|information\s+technology|"
    r"IT|FIN|OPS|department_?id)\b|部門|部门|團隊|团队|(?:人事|人力資源|人力资源)部|財務|财务|資訊科技|"
    r"信息技術|信息技术|營運|营运|运营",
    re.IGNORECASE,
)
PERIOD_PHRASE = re.compile(
    r"(?:\b(?:for|of|in)\s+)?(?:20\d{2}\s*[-/年]\s*\d{1,2}\s*月?|\d{1,2}月|"
    r"(?:last|previous)\s+month|上(?:一|個|个)?月)",
    re.IGNORECASE,
)
TENANT_SCOPE = re.compile(
    r"\b(?:for|of|in|within)\s+(?:the\s+)?(?:whole|entire)\s+(?:company|tenant|organi[sz]ation)\b|"
    r"(?:整間|整间|整個|整个|全)公司|(?:公司|租戶|租户)(?:層面|层面)",
    re.IGNORECASE,
)
SCOPE_QUALIFIER = re.compile(
    r"\b(?:for|of|in|within|by|scope)\s+\S|範圍|范围|針對|针对|只看|只計|只计",
    re.IGNORECASE,
)
Route = Literal["statistics", "status", "clarify", "unsupported"]
NOT_PERMITTED = frozenset({"REPORT_NOT_PERMITTED", "FORBIDDEN"})

STATUS_LABEL = {
    "QUEUED": "排隊中",
    "GENERATING": "生成中",
    "VALIDATING": "核對中",
    "WAITING_APPROVAL": "等待審批",
    "PUBLISHED": "已發布",
    "FAILED": "失敗",
    "REJECTED": "已拒絕",
    "CANCELLED": "已取消",
}
# fixed texts carry no digits: Spring rejects any number in a message that is not a field of the result data
# (evaluation R20 found the old example "2026-10" here -> MESSAGE_UNVERIFIED_NUMBER)
CLARIFY_MESSAGE = {
    "PERIOD": "請問要生成哪一個已完結月份的 HR 月報？請提供年份及月份（格式 YYYY-MM）。",
    "REPORT_ID": "請提供要查詢的報告編號。",
    "REPORT_SCOPE": "聊天目前只支援整間公司的 HR 月報。部門月報請到「報告」頁面選擇你有權限的部門後生成。",
}
NOT_FOUND_MESSAGE = "找不到你可以查看的這份報告，請確認報告編號。"
NOT_PERMITTED_MESSAGE = "你沒有權限生成這個範圍的 HR 月報；公司層面月報只限 HR Manager 生成。"
PERIOD_NOT_COMPLETE_MESSAGE = "只可以為已完結的月份生成 HR 月報，請選擇上一個月或更早的月份。"


class ReportFailed(Exception):
    """The job fails with an allow-listed report error code (Spring fails the report with the same reason)."""

    def __init__(self, error_code: Literal["REPORT_VALIDATION_FAILED", "REPORT_NOT_PERMITTED"]):
        super().__init__(error_code)
        self.error_code = error_code


class _Scope(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["TENANT", "DEPARTMENT"]
    departmentId: str | None
    name: str


class _StatisticsOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    metricSnapshotId: str
    checksum: str = Field(pattern=r"^[0-9a-f]{64}$")
    period: str
    comparisonPeriod: str
    scope: _Scope
    metrics: dict
    facts: list[Fact] = Field(max_length=400)


class _Validation(BaseModel):
    model_config = ConfigDict(extra="forbid")
    valid: bool
    errors: list[str] = Field(max_length=40)


class _PrepareOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reportId: str
    version: StrictInt = Field(ge=0)
    contentHash: str | None = None
    validationResult: _Validation


class _StatusOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reportId: str
    status: Literal[
        "QUEUED",
        "GENERATING",
        "VALIDATING",
        "WAITING_APPROVAL",
        "PUBLISHED",
        "FAILED",
        "REJECTED",
        "CANCELLED",
    ]
    period: str
    version: StrictInt = Field(ge=0)
    scopeType: Literal["TENANT", "DEPARTMENT"]
    approvalStatus: str | None = None
    failureReason: str | None = None


class _FinalizeOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reportId: str
    reportVersion: StrictInt = Field(ge=1)
    status: Literal["PUBLISHED"]
    replayed: bool = False


class ReportState(TypedDict, total=False):
    # like the HR graph, the raw user message is not checkpointed (data minimisation)
    requested_intent: str
    business_date: str
    report_parameters: dict | None
    route: Route
    intent: str
    period: str | None
    department_id: str | None
    report_id: str | None
    missing: list[str]
    warnings: Annotated[list[str], operator.add]
    snapshot: dict | None  # {metricSnapshotId, scopeType, scopeName, facts}
    source_refs: list[dict]
    source_titles: list[str]
    summary: dict | None
    errors: list[str]
    attempts: int
    draft: dict | None  # {reportId, version}
    pending: dict | None
    decision: dict | None
    result: dict | None


@dataclass
class ReportDeps:
    gateway: ModelGateway
    lease: Lease
    tools: dict[str, BaseTool]
    message: str = ""
    backend: Any = None  # BackendClient: finalize_report (FINALIZE_REPORT controlled action)
    scopes: frozenset[str] = frozenset()
    can_pause: bool = False


def _result(**kw: Any) -> dict:
    return AgentResult(schemaVersion="1.2", **kw).to_contract()


def waiting_message(period: str, version: int) -> str:
    return f"HR 月報 {period}（第 {version} 版）已通過數字核對，正等待獨立 HR Manager 審批；批准後才會發布。"


def decision_message(status: str, period: str, version: int) -> str:
    """Same wording as ReportAgentService.decisionMessage (Spring renders it when it settles a job itself)."""
    if status == "PUBLISHED":
        return f"HR 月報 {period}（第 {version} 版）已獲獨立 HR Manager 批准並發布，PDF 匯出已排程。"
    return f"HR 月報 {period}（第 {version} 版）已被 HR Manager 拒絕，報告不會發布。"


def status_message(d: ReportStatusData) -> str:
    scope = "公司" if d.scopeType == "TENANT" else "部門"
    version = f"第 {d.versionNumber} 版" if d.versionNumber else "尚未有草稿"
    return f"報告 {d.reportId}（{d.period} {scope} HR 月報，{version}）目前狀態：{STATUS_LABEL[d.status]}。"


def has_unresolved_scope(message: str) -> bool:
    """Reject known department names/ids and unresolved scope modifiers; never guess a department or tenant."""
    text = normalize(message)
    if DEPARTMENT_SCOPE.search(text) or UUID_RE.search(text):
        return True
    # A time reference ("report for 2026-10") or explicit whole-company phrase is not a department qualifier.
    remaining = TENANT_SCOPE.sub(" ", PERIOD_PHRASE.sub(" ", text))
    return bool(SCOPE_QUALIFIER.search(remaining))


def decide_route(
    requested_intent: str,
    message: str,
    business_date: date,
    report_parameters: dict | None,
    scopes: frozenset[str],
    can_pause: bool,
) -> dict:
    """Pure routing (unit-tested). A report created by the Reports API / scheduler carries reportParameters,
    which win over anything in the message; a chat request only ever asks for the whole-tenant report."""
    if requested_intent == "REPORT_STATUS":
        ids = UUID_RE.findall(message)
        if len({i.lower() for i in ids}) != 1:
            return {"route": "clarify", "intent": "REPORT_STATUS", "missing": ["REPORT_ID"]}
        return {"route": "status", "intent": "REPORT_STATUS", "report_id": ids[0].lower()}
    if requested_intent != "REPORT_GENERATION":
        return {"route": "unsupported", "intent": "UNSUPPORTED"}
    if REPORT_DRAFT_SCOPE not in scopes:
        raise ToolFailed("TOOL_FAILED")  # Spring always grants report:draft to a generation job: fail closed
    if not can_pause:
        # without a durable checkpointer the approval pause cannot survive; never publish without it
        return {"route": "unsupported", "intent": "REPORT_GENERATION", "warnings": ["FEATURE_NOT_AVAILABLE"]}
    if report_parameters:
        period = str(report_parameters.get("period") or "")
        dept = report_parameters.get("departmentId")
        if not PERIOD.match(period) or (dept is not None and not UUID_RE.fullmatch(str(dept))):
            raise ToolFailed("TOOL_FAILED")
        return {
            "route": "statistics",
            "intent": "REPORT_GENERATION",
            "period": period,
            "department_id": str(dept).lower() if dept else None,
            "report_id": str(report_parameters.get("reportId") or "") or None,
        }
    if has_unresolved_scope(message):
        return {"route": "clarify", "intent": "REPORT_GENERATION", "missing": ["REPORT_SCOPE"]}
    period = resolve_period(message, business_date)
    if period is None:
        return {"route": "clarify", "intent": "REPORT_GENERATION", "missing": ["PERIOD"]}
    return {"route": "statistics", "intent": "REPORT_GENERATION", "period": period, "department_id": None}


def build_report_graph(deps: ReportDeps, checkpointer: Any = None):

    def _tool(name: str) -> BaseTool:
        tool = deps.tools.get(name)
        if tool is None:
            raise ToolFailed("TOOL_FAILED")  # not listed for this token (scope): fail closed
        return tool

    async def _call(name: str, args: dict, call_id: str) -> ToolMessage:
        out = await ToolNode([_tool(name)]).ainvoke(
            {
                "messages": [
                    AIMessage(
                        content="",
                        tool_calls=[{"name": name, "args": args, "id": call_id, "type": "tool_call"}],
                    )
                ]
            }
        )
        return out["messages"][-1]

    def _structured(msg: ToolMessage) -> Any:
        return (msg.artifact or {}).get("structured_content") if isinstance(msg.artifact, dict) else None

    def _warnings(state: ReportState) -> list[str]:
        return list(dict.fromkeys(state.get("warnings", [])))[:5]

    def route(state: ReportState) -> dict:
        return decide_route(
            state["requested_intent"],
            deps.message,
            date.fromisoformat(state["business_date"]),
            state.get("report_parameters"),
            deps.scopes,
            deps.can_pause,
        )

    async def statistics(state: ReportState) -> dict:
        args: dict = {"period": state["period"]}
        if state.get("department_id"):
            args["departmentId"] = state["department_id"]
        msg = await _call("get_department_statistics", args, "call_statistics")
        if msg.status == "error":
            code = tool_error_code(msg.content)
            if code in NOT_PERMITTED:
                if state.get("report_parameters"):
                    raise ReportFailed("REPORT_NOT_PERMITTED")  # the creator lost the permission meanwhile
                return {"route": "unsupported", "warnings": ["REPORT_NOT_PERMITTED"]}
            if code == "PERIOD_NOT_COMPLETE" and not state.get("report_parameters"):
                return {"route": "clarify", "missing": ["PERIOD"], "errors": ["PERIOD_NOT_COMPLETE"]}
            raise ToolFailed(code)
        try:
            s = _StatisticsOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if s.period != state["period"] or (s.scope.departmentId or None) != state.get("department_id"):
            raise ToolFailed("TOOL_FAILED")
        snapshot = {
            "metricSnapshotId": s.metricSnapshotId,
            "scopeType": s.scope.type,
            "scopeName": s.scope.name,
            "facts": [f.model_dump() for f in s.facts],
        }
        return {"route": "statistics", "snapshot": snapshot}

    def after_statistics(state: ReportState) -> str:
        return state["route"] if state["route"] in ("clarify", "unsupported") else "sources"

    async def sources(state: ReportState) -> dict:
        tool = deps.tools.get("search_knowledge")
        if tool is None:
            return {"source_refs": [], "source_titles": []}
        msg = await _call("search_knowledge", {"query": SOURCE_QUERY, "topK": 5}, "call_sources")
        if msg.status == "error":
            code = tool_error_code(msg.content)
            if code == "TOOL_LIMIT_EXCEEDED":
                raise ToolFailed(code)
            return {
                "source_refs": [],
                "source_titles": [],
            }  # a report without policy references is still valid
        out = _structured(msg) or {}
        refs: list[dict] = []
        titles: list[str] = []
        seen: set[str] = set()
        for c in out.get("citations") or []:
            if not isinstance(c, dict):
                continue
            doc, ver, idx = c.get("documentId"), c.get("documentVersionId"), c.get("chunkIndex")
            if (
                not (
                    isinstance(doc, str)
                    and UUID_RE.fullmatch(doc)
                    and isinstance(ver, str)
                    and UUID_RE.fullmatch(ver)
                    and isinstance(idx, int)
                    and idx >= 0
                )
                or doc in seen
            ):
                continue
            seen.add(doc)
            refs.append({"documentId": doc, "documentVersionId": ver, "chunkIndex": idx})
            titles.append(str(c.get("title") or "")[:120])
            if len(refs) == MAX_SOURCES:
                break
        return {"source_refs": refs, "source_titles": titles}

    async def write(state: ReportState) -> dict:
        snap = state["snapshot"]
        facts = [Fact.model_validate(f) for f in snap["facts"]]
        out = await deps.gateway.structured(
            deps.lease,
            purpose="REPORT_WRITING",
            system=WRITER_PROMPT,
            user=writer_prompt(
                state["period"],
                snap["scopeName"],
                facts,
                state.get("source_titles", []),
                state.get("errors") or None,
                state.get("summary") if state.get("errors") else None,
            ),
            schema=WRITER_SCHEMA,
            model=WriterOutput,
            max_output_tokens=WRITER_MAX_TOKENS,
        )
        summary = build_summary(out, facts, state.get("source_refs", []))
        return {"summary": summary, "attempts": state.get("attempts", 0) + 1}

    async def prepare(state: ReportState) -> dict:
        args = {
            "reportType": "HR_MONTHLY",
            "period": state["period"],
            "metricSnapshotId": state["snapshot"]["metricSnapshotId"],
            "summary": state["summary"],
        }
        if state.get("department_id"):
            args["departmentId"] = state["department_id"]
        msg = await _call("prepare_report_draft", args, f"call_prepare_{state.get('attempts', 1)}")
        if msg.status == "error":
            code = tool_error_code(msg.content)
            if code in NOT_PERMITTED:
                raise ReportFailed("REPORT_NOT_PERMITTED")
            raise ToolFailed(code)
        try:
            p = _PrepareOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if state.get("report_id") and p.reportId != state["report_id"]:
            raise ToolFailed("TOOL_FAILED")
        if not p.validationResult.valid:
            if state.get("attempts", 1) >= 2:
                raise ReportFailed("REPORT_VALIDATION_FAILED")
            return {"errors": p.validationResult.errors, "draft": None, "report_id": p.reportId}
        data = ReportStatusData(
            reportId=p.reportId,
            status="WAITING_APPROVAL",
            period=state["period"],
            scopeType=state["snapshot"]["scopeType"],
            versionNumber=p.version,
        )
        pending = _result(
            intent="REPORT_GENERATION",
            status="WAITING_APPROVAL",
            message=waiting_message(state["period"], p.version),
            data=data,
            requiresApproval=True,
            warnings=_warnings(state),
        )
        return {
            "errors": [],
            "report_id": p.reportId,
            "draft": {"reportId": p.reportId, "version": p.version},
            "pending": pending,
        }

    def after_prepare(state: ReportState) -> str:
        return "await_approval" if state.get("draft") else "write"

    def await_approval(state: ReportState) -> dict:
        # HITL: only an independent HR Manager's decision recorded by Spring (ApprovalService) continues
        value = interrupt(
            {
                "waitFor": "REPORT_APPROVAL",
                "resourceId": state["draft"]["reportId"],
                "result": state["pending"],
            }
        )
        try:
            resume = JobResume.model_validate(value)
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if resume.kind != "REPORT_DECISION" or resume.decision not in ("APPROVED", "REJECTED"):
            raise ToolFailed("TOOL_FAILED")
        if resume.decision == "APPROVED" and resume.idempotencyKey is None:
            raise ToolFailed("TOOL_FAILED")
        return {
            "decision": {
                "approvalId": str(resume.approvalId),
                "decision": resume.decision,
                "idempotencyKey": str(resume.idempotencyKey) if resume.idempotencyKey else None,
            }
        }

    def after_approval(state: ReportState) -> str:
        return "publish" if state["decision"]["decision"] == "APPROVED" else "rejected"

    async def publish(state: ReportState) -> dict:
        if deps.backend is None:
            raise ToolFailed("TOOL_FAILED")
        d = state["decision"]
        try:
            out = await deps.backend.finalize_report(
                deps.lease,
                report_id=state["draft"]["reportId"],
                approval_id=d["approvalId"],
                idempotency_key=d["idempotencyKey"],
            )
        except LeaseLost:
            raise
        except BackendError:
            raise ToolFailed(
                "TOOL_FAILED"
            ) from None  # Spring published nothing; the report FAILS with the job
        try:
            f = _FinalizeOut.model_validate(out)
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if f.reportId != state["draft"]["reportId"] or f.reportVersion != state["draft"]["version"]:
            raise ToolFailed("TOOL_FAILED")
        data = ReportStatusData(
            reportId=f.reportId,
            status="PUBLISHED",
            period=state["period"],
            scopeType=state["snapshot"]["scopeType"],
            versionNumber=f.reportVersion,
        )
        return {
            "result": _result(
                intent="REPORT_GENERATION",
                status="COMPLETED",
                message=decision_message("PUBLISHED", state["period"], f.reportVersion),
                data=data,
                warnings=_warnings(state),
            )
        }

    def rejected(state: ReportState) -> dict:
        v = state["draft"]["version"]
        data = ReportStatusData(
            reportId=state["draft"]["reportId"],
            status="REJECTED",
            period=state["period"],
            scopeType=state["snapshot"]["scopeType"],
            versionNumber=v,
        )
        return {
            "result": _result(
                intent="REPORT_GENERATION",
                status="COMPLETED",
                message=decision_message("REJECTED", state["period"], v),
                data=data,
                warnings=_warnings(state),
            )
        }

    async def status(state: ReportState) -> dict:
        msg = await _call("get_report_status", {"reportId": state["report_id"]}, "call_report_status")
        if msg.status == "error":
            code = tool_error_code(msg.content)
            if code == "NOT_FOUND":
                # another tenant's / invisible report and a missing one are indistinguishable by design
                return {
                    "result": _result(
                        intent="REPORT_STATUS",
                        status="CLARIFICATION_REQUIRED",
                        message=NOT_FOUND_MESSAGE,
                        data=ClarificationData(missing=["REPORT_ID"]),
                    )
                }
            raise ToolFailed(code)
        try:
            s = _StatusOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if s.reportId.lower() != state["report_id"]:
            raise ToolFailed("TOOL_FAILED")
        data = ReportStatusData(
            reportId=s.reportId,
            status=s.status,
            period=s.period,
            scopeType=s.scopeType,
            versionNumber=s.version,
        )
        return {
            "result": _result(
                intent="REPORT_STATUS", status="COMPLETED", message=status_message(data), data=data
            )
        }

    def clarify(state: ReportState) -> dict:
        missing = state.get("missing") or ["PERIOD"]
        message = (
            PERIOD_NOT_COMPLETE_MESSAGE
            if "PERIOD_NOT_COMPLETE" in (state.get("errors") or [])
            else CLARIFY_MESSAGE[missing[0]]
        )
        return {
            "result": _result(
                intent=state["intent"],
                status="CLARIFICATION_REQUIRED",
                message=message,
                data=ClarificationData(missing=missing),
                warnings=_warnings(state),
            )
        }

    def unsupported(state: ReportState) -> dict:
        warnings = _warnings(state)
        if "REPORT_NOT_PERMITTED" in warnings:
            message = NOT_PERMITTED_MESSAGE
        elif "FEATURE_NOT_AVAILABLE" in warnings:
            message = "AI 生成月報目前未能使用；請稍後再試或聯絡系統管理員。"
        else:
            message = "我可以協助生成已完結月份的 HR 月報，或查詢報告狀態。"
        return {
            "result": _result(
                intent=state.get("intent", "UNSUPPORTED"),
                status="UNSUPPORTED",
                message=message,
                data=None,
                warnings=warnings,
            )
        }

    g = StateGraph(ReportState)
    for name, fn in (
        ("route", route),
        ("statistics", statistics),
        ("sources", sources),
        ("write", write),
        ("prepare", prepare),
        ("await_approval", await_approval),
        ("publish", publish),
        ("rejected", rejected),
        ("status", status),
        ("clarify", clarify),
        ("unsupported", unsupported),
    ):
        g.add_node(name, fn)
    g.add_edge(START, "route")
    g.add_conditional_edges("route", lambda s: s["route"], ["statistics", "status", "clarify", "unsupported"])
    g.add_conditional_edges("statistics", after_statistics, ["sources", "clarify", "unsupported"])
    g.add_edge("sources", "write")
    g.add_edge("write", "prepare")
    g.add_conditional_edges("prepare", after_prepare, ["await_approval", "write"])
    g.add_conditional_edges("await_approval", after_approval, ["publish", "rejected"])
    for terminal in ("publish", "rejected", "status", "clarify", "unsupported"):
        g.add_edge(terminal, END)
    return g.compile(checkpointer=checkpointer)


def initial_state(requested_intent: str, business_date: date, report_parameters: dict | None) -> ReportState:
    return {
        "requested_intent": requested_intent,
        "business_date": business_date.isoformat(),
        "report_parameters": report_parameters,
        "warnings": [],
        "errors": [],
        "attempts": 0,
    }
