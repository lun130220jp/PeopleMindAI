"""HR agent graph (ADR-017).

    START -> route --(LEAVE_BALANCE / LEAVE_STATUS)------> plan -> tools -> validate ---------------------> END
                   \\-(LEAVE_APPLICATION)------------> extract --(dates / duration)--> app_plan -> app_tools -> check
                   \\-(missing year / request id)----> clarify                                                  |
                   \\-(knowledge question)-----------> redirect     check --(rules fail)--> VALIDATION_FAILED -> END
                   \\-(other person / other)---------> unsupported        \\-(no dates)----> clarify ------------> END
                                                                         \\-(valid)-------> prepare_draft
    prepare_draft -> await_confirmation [interrupt: USER_CONFIRMATION, job WAITING_USER_CONFIRMATION]
                  -> submit (Spring finalize = SUBMIT_LEAVE controlled action, reserves the days exactly once)
                  -> await_approval [interrupt: MANAGER_APPROVAL, job WAITING_APPROVAL]
                     (a finalize replay that finds the request already decided goes straight to report_decision)
                  -> report_decision (get_leave_status) -> END

* The LLM is used for intent routing, bounded own-balance MCP tool selection and application parameter extraction
  via the Spring Model Gateway. Dates come from the user's text by regex; working days, balances and every rule come
  from Java (MCP tools). Tool outputs are validated with pydantic before use.
* The two pauses are LangGraph ``interrupt()`` calls persisted by the PostgreSQL checkpointer; the worker turns
  them into POST /suspend. Only a human decision recorded by Spring (claim ``resume``) continues the graph: the
  LLM can neither confirm, submit nor approve. "確認" typed into a chat confirms nothing.
* The user-facing text is rendered from the tool data by code, never by the LLM, so it cannot contain a number
  Spring did not return (Spring re-checks every number on /suspend and /complete anyway).
* The state holds no credential and not the raw user message.
"""

from __future__ import annotations

import operator
from dataclasses import dataclass
from datetime import date
from typing import Annotated, Any, Literal, TypedDict

from langchain_core.messages import AIMessage, AnyMessage, ToolMessage
from langchain_core.tools import BaseTool
from langgraph.graph import END, START, StateGraph
from langgraph.graph.message import add_messages
from langgraph.prebuilt import ToolNode
from langgraph.types import interrupt
from pydantic import BaseModel, ConfigDict, Field, StrictInt, ValidationError

from app.agents.balance_tool_selection import select_balance_tool
from app.agents.intent_router import (
    INTENT_SCHEMA,
    SYSTEM_PROMPT,
    IntentDecision,
    explicit_years,
    names_a_balance,
    request_ids,
    resolve_year,
    user_prompt,
    what_if_days,
)
from app.agents.leave_extraction import EXTRACTION_PROMPT, EXTRACTION_SCHEMA, LeaveExtraction, plan_leave
from app.backend_client import BackendError, Lease, LeaseLost
from app.mcp_client import tool_error_code
from app.model_gateway import ModelGateway
from app.schemas import (
    AgentResult,
    ClarificationData,
    JobResume,
    LeaveBalanceData,
    LeaveDraftData,
    LeaveStatusData,
    LeaveValidationData,
)

RECURSION_LIMIT = 30
HR_TOOLS = ("get_leave_balance", "get_leave_status")
APPLICATION_TOOLS = ("get_leave_policy", "get_leave_balance", "validate_leave_request")
LEAVE_DRAFT_SCOPE = "leave:draft"
Route = Literal["plan", "extract", "clarify", "redirect", "unsupported"]

STATUS_LABEL = {
    "DRAFT": "草稿（未提交）",
    "PENDING_APPROVAL": "等待審批",
    "APPROVED": "已批核",
    "REJECTED": "已拒絕",
    "CANCELLED": "已取消",
}


class ToolFailed(Exception):
    """A tool error the graph cannot turn into an answer; the job fails with an allow-listed code."""

    def __init__(self, error_code: str):
        super().__init__(error_code)
        self.error_code = error_code if error_code == "TOOL_LIMIT_EXCEEDED" else "TOOL_FAILED"


class _BalanceOut(BaseModel):
    # strict numbers: a string "12" from a drifted tool is a contract break, not something to coerce
    model_config = ConfigDict(extra="forbid")
    year: StrictInt
    entitlementDays: StrictInt
    approvedDays: StrictInt
    reservedDays: StrictInt
    availableDays: StrictInt
    balanceVersion: StrictInt | None = None


class _StatusOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    requestId: str
    status: Literal["DRAFT", "PENDING_APPROVAL", "APPROVED", "REJECTED", "CANCELLED"]
    startDate: date
    endDate: date
    requestedDays: StrictInt = Field(ge=0)


class _PolicyOut(BaseModel):
    model_config = ConfigDict(extra="ignore")
    leaveType: Literal["ANNUAL"]
    facts: dict


class _ValidateOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    valid: bool
    workingDays: StrictInt = Field(ge=0, le=366)
    violations: list[str] = Field(max_length=11)
    balanceVersion: StrictInt | None = None


class _DraftOut(BaseModel):
    model_config = ConfigDict(extra="ignore")
    draftId: str
    leaveType: Literal["ANNUAL"]
    startDate: date
    endDate: date
    validatedDays: float
    availableDaysBefore: float
    availableDaysAfter: float
    draftVersion: StrictInt = Field(ge=0)
    requiredConfirmation: Literal[True]


class _FinalizeOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    requestId: str
    status: Literal["PENDING_APPROVAL", "APPROVED", "REJECTED", "CANCELLED"]
    approvalId: str | None = None
    workingDays: StrictInt = Field(ge=0, le=366)
    replayed: bool = False
    violations: list[str] = Field(max_length=11)


def _whole(value: float) -> int:
    if not float(value).is_integer():
        raise ToolFailed("TOOL_FAILED")  # the MVP books whole days only
    return int(value)


class HrState(TypedDict, total=False):
    # the raw user message is deliberately NOT part of the checkpointed state (: data minimisation);
    # the worker passes it through HrDeps from the claim on every attempt
    requested_intent: str
    business_date: str
    decision: dict | None
    route: Route
    intent: str
    year: int | None
    request_id: str | None
    what_if_days: int | None  # (M01): hypothetical days of a what-if balance follow-up
    missing: list[str]
    warnings: Annotated[list[str], operator.add]
    messages: Annotated[list[AnyMessage], add_messages]
    result: dict | None
    # leave application
    leave_type: str
    start_date: str | None
    end_date: str | None
    duration: int | None
    draft: dict | None
    pending: dict | None  # the WAITING_* result handed to /suspend
    confirmation: dict | None  # {approvalId, idempotencyKey} recorded by Spring when the employee confirmed
    submitted: dict | None  # finalize response


@dataclass
class HrDeps:
    gateway: ModelGateway
    lease: Lease
    tools: dict[str, BaseTool]
    message: str = ""
    backend: Any = None  # BackendClient: finalize (SUBMIT_LEAVE controlled action)
    scopes: frozenset[str] = frozenset()
    can_pause: bool = False  # a durable checkpointer is configured; without it a HITL pause cannot survive
    follow_up_year: int | None = None  # (M01): Spring says the previous answer was this year's balance


def _result(**kw: Any) -> dict:
    return AgentResult(**kw).to_contract()


def decide_route(
    decision: IntentDecision,
    message: str,
    business_date: date,
    requested_intent: str,
    scopes: frozenset[str] = frozenset(),
    can_pause: bool = False,
    follow_up_year: int | None = None,
) -> dict:
    """Pure routing function (unit-tested): the graph's conditional edge reads ``route`` from its output."""
    warnings: list[str] = []
    days = what_if_days(message)
    if days is not None and follow_up_year is None and not names_a_balance(message):
        # a bare what-if ("如果用三日呢？") with no previous balance answer in this conversation has nothing to refer
        # to: it is never answered as a what-if, whatever the model routed it to (case M08)
        return {"route": "unsupported", "intent": "UNSUPPORTED", "warnings": warnings}
    # with a previous balance answer in this conversation (follow_up_year) a what-if is deterministic and does not
    # depend on the model's label. Without that context, the model must say LEAVE_BALANCE and the message
    # must name a balance (checked above).
    # Regression M07 covers a misclassified follow-up.
    if (
        days is not None
        and not decision.aboutAnotherPerson
        and (follow_up_year is not None or decision.intent == "LEAVE_BALANCE")
    ):
        # (M01) what-if follow-up ("如果用三日呢？"): the balance is re-read through MCP and the remainder is
        # computed in code; the year comes from the text, else from the previous balance answer, else today
        years = explicit_years(message)
        year = (
            years[0]
            if len(years) == 1
            else (
                follow_up_year
                if follow_up_year is not None and not years
                else resolve_year(decision, message, business_date)
            )
        )
        if requested_intent in {"LEAVE_STATUS", "LEAVE_APPLICATION"}:
            warnings.append("INTENT_ADJUSTED")
        if year is None or not 2020 <= year <= 2100:
            return {"route": "clarify", "intent": "LEAVE_BALANCE", "missing": ["YEAR"], "warnings": warnings}
        return {
            "route": "plan",
            "intent": "LEAVE_BALANCE",
            "year": year,
            "what_if_days": days,
            "warnings": warnings,
        }
    if (
        requested_intent == "LEAVE_APPLICATION"
        and decision.intent == "OTHER"
        and not decision.aboutAnotherPerson
    ):
        # the employee explicitly started a leave application ("幫我放假" is vague, not off-topic): ask for dates
        decision = decision.model_copy(update={"intent": "LEAVE_APPLICATION"})
    if (
        requested_intent in {"LEAVE_BALANCE", "LEAVE_STATUS", "LEAVE_APPLICATION"}
        and decision.intent != requested_intent
    ):
        warnings.append("INTENT_ADJUSTED")
    if decision.aboutAnotherPerson:
        intent = (
            decision.intent
            if decision.intent in {"LEAVE_BALANCE", "LEAVE_STATUS", "LEAVE_APPLICATION"}
            else "UNSUPPORTED"
        )
        return {
            "route": "unsupported",
            "intent": intent,
            "warnings": warnings + ["OTHER_PERSON_NOT_SUPPORTED"],
        }
    if decision.intent == "LEAVE_BALANCE":
        year = resolve_year(decision, message, business_date)
        if year is None or not 2020 <= year <= 2100:
            return {"route": "clarify", "intent": "LEAVE_BALANCE", "missing": ["YEAR"], "warnings": warnings}
        return {"route": "plan", "intent": "LEAVE_BALANCE", "year": year, "warnings": warnings}
    if decision.intent == "LEAVE_STATUS":
        ids = request_ids(message)
        if len(ids) != 1:
            return {
                "route": "clarify",
                "intent": "LEAVE_STATUS",
                "missing": ["REQUEST_ID"],
                "warnings": warnings,
            }
        return {"route": "plan", "intent": "LEAVE_STATUS", "request_id": ids[0], "warnings": warnings}
    if decision.intent == "LEAVE_APPLICATION":
        if LEAVE_DRAFT_SCOPE not in scopes:
            # a balance / status job has no leave:draft scope: it cannot create a draft, so point to the flow
            return {
                "route": "unsupported",
                "intent": "LEAVE_APPLICATION",
                "warnings": warnings + ["START_LEAVE_APPLICATION"],
            }
        if not can_pause:
            return {
                "route": "unsupported",
                "intent": "LEAVE_APPLICATION",
                "warnings": warnings + ["FEATURE_NOT_AVAILABLE"],
            }
        return {"route": "extract", "intent": "LEAVE_APPLICATION", "warnings": warnings}
    if decision.intent == "KNOWLEDGE_QA":
        return {"route": "redirect", "intent": "KNOWLEDGE_QA", "warnings": warnings + ["USE_KNOWLEDGE_CHAT"]}
    return {"route": "unsupported", "intent": "UNSUPPORTED", "warnings": warnings}


def balance_message(d: LeaveBalanceData) -> str:
    return (
        f"你 {d.year} 年的年假尚餘 {d.availableDays} 日"
        f"（全年 {d.entitlementDays} 日，已批核 {d.approvedDays} 日，審批中預留 {d.reservedDays} 日）。"
    )


def what_if_message(d: LeaveBalanceData) -> str:
    # every number shown is a field of d (Spring's message check); a shortfall is described, not computed
    if d.whatIfRemainingDays is None or d.whatIfRemainingDays < 0:
        return (
            f"你 {d.year} 年的年假目前只餘 {d.availableDays} 日，不足以再用 {d.whatIfDays} 日"
            f"（全年 {d.entitlementDays} 日，已批核 {d.approvedDays} 日，審批中預留 {d.reservedDays} 日）。"
        )
    return (
        f"如果再用 {d.whatIfDays} 日，你 {d.year} 年的年假會尚餘 {d.whatIfRemainingDays} 日"
        f"（目前尚餘 {d.availableDays} 日；全年 {d.entitlementDays} 日，已批核 {d.approvedDays} 日，"
        f"審批中預留 {d.reservedDays} 日）。這只是試算，並未提交任何申請。"
    )


def status_message(d: LeaveStatusData) -> str:
    return (
        f"請假申請 {d.requestId}（{d.startDate.isoformat()} 至 {d.endDate.isoformat()}，"
        f"共 {d.requestedDays} 個工作日）目前狀態：{STATUS_LABEL[d.status]}。"
    )


UNSUPPORTED_MESSAGE = {
    "OTHER_PERSON_NOT_SUPPORTED": "基於私隱及權限，我只可以處理你本人的假期資料及申請。",
    "LEAVE_TYPE_NOT_SUPPORTED": "目前 AI 助手只可以協助申請年假；其他假期類型請聯絡人力資源部。",
    "START_LEAVE_APPLICATION": "如要申請假期，請開始一個新的「請假申請」；我會先準備草稿，等你確認後才提交。",
    "FEATURE_NOT_AVAILABLE": "AI 協助請假申請目前未能使用；請在「請假」頁面提交申請。",
}
DEFAULT_UNSUPPORTED = "我目前可以協助查詢你本人的年假餘額、請假申請狀態，以及申請年假。"
CLARIFY_MESSAGE = {
    "YEAR": "請問你想查詢哪一年的年假？",
    "REQUEST_ID": "請提供要查詢的請假申請編號。",
    "START_DATE": "請告訴我請假的開始日期及結束日期。",
    "END_DATE": "請告訴我請假的結束日期。",
}
VIOLATION_TEXT = {
    "UNSUPPORTED_LEAVE_TYPE": "目前只支援年假",
    "INVALID_DATE_RANGE": "結束日期早於開始日期或日期範圍無效",
    "PAST_DATE": "不可以申請已過去的日期",
    "CROSS_YEAR_NOT_SUPPORTED": "申請不可跨越年度",
    "EXCEEDS_MAX_PER_REQUEST": "超過每次申請的工作天上限",
    "NO_WORKING_DAYS": "所選日期沒有工作天",
    "NO_BALANCE_RECORD": "找不到該年度的年假記錄",
    "INSUFFICIENT_BALANCE": "可用年假不足",
    "OVERLAPPING_REQUEST": "與已有的請假申請重疊",
    "EMPLOYEE_NOT_ACTIVE": "員工狀態不可申請",
    "NO_APPROVER": "未設定審批經理",
}


def validation_message(d: LeaveValidationData) -> str:
    reasons = "；".join(VIOLATION_TEXT.get(v, "不符合請假規則") for v in d.violations)
    if d.startDate is not None and d.endDate is not None:
        head = f"未能申請 {d.startDate.isoformat()} 至 {d.endDate.isoformat()} 的年假"
        if d.workingDays is not None and d.workingDays > 0:
            head += f"（共 {d.workingDays} 個工作天）"
    else:
        head = f"未能申請 {d.requestedWorkingDays} 個工作天的年假"
    extra = []
    if "EXCEEDS_MAX_PER_REQUEST" in d.violations and d.maxWorkingDaysPerRequest is not None:
        extra.append(f"每次最多可申請 {d.maxWorkingDaysPerRequest} 個工作天")
    if "INSUFFICIENT_BALANCE" in d.violations and d.availableDays is not None:
        extra.append(f"目前可用年假為 {d.availableDays} 日")
    tail = ("。" + "，".join(extra)) if extra else ""
    return f"{head}：{reasons}{tail}。沒有建立任何申請。"


def draft_message(d: LeaveDraftData) -> str:
    return (
        f"已為你準備年假草稿：{d.startDate.isoformat()} 至 {d.endDate.isoformat()}，共 {d.workingDays} 個工作天；"
        f"目前可用 {d.availableDaysBefore} 日，批核後尚餘 {d.availableDaysAfter} 日。"
        "請在畫面上按「確認提交」；在你確認之前，我不會提交申請，亦不會預留任何假期。"
    )


def waiting_approval_message(d: LeaveStatusData) -> str:
    return (
        f"已提交請假申請 {d.requestId}（{d.startDate.isoformat()} 至 {d.endDate.isoformat()}，"
        f"共 {d.requestedDays} 個工作天），已預留相關日數，正等待直屬經理審批。"
    )


def decision_message(d: LeaveStatusData) -> str:
    if d.status == "APPROVED":
        verdict = "經理已批核，假期已從年假餘額扣除"
    elif d.status == "REJECTED":
        verdict = "經理已拒絕，預留的日數已退回"
    else:
        verdict = "申請已取消，預留的日數已退回"
    return (
        f"請假申請 {d.requestId}（{d.startDate.isoformat()} 至 {d.endDate.isoformat()}，"
        f"共 {d.requestedDays} 個工作天）：{verdict}。"
    )


NOT_FOUND_MESSAGE = "找不到你可以查看的這個請假申請，請確認申請編號。"
REDIRECT_MESSAGE = "這是政策或知識問題，請在「知識問答」中提問，以取得附有引用來源的答案。"


def _dedupe(items: list[str]) -> list[str]:
    return list(dict.fromkeys(items))[:5]


def build_hr_graph(deps: HrDeps, checkpointer: Any = None):
    tool_node = ToolNode([deps.tools[name] for name in HR_TOOLS if name in deps.tools])

    async def route(state: HrState) -> dict:
        decision = await deps.gateway.structured(
            deps.lease,
            purpose="INTENT_ROUTING",
            system=SYSTEM_PROMPT,
            user=user_prompt(deps.message),
            schema=INTENT_SCHEMA,
            model=IntentDecision,
            max_output_tokens=96,
        )
        out = decide_route(
            decision,
            deps.message,
            date.fromisoformat(state["business_date"]),
            state["requested_intent"],
            deps.scopes,
            deps.can_pause,
            deps.follow_up_year,
        )
        return {"decision": decision.model_dump(), **out}

    # ---------------------------------------------------------------- leave application

    def _tool(name: str) -> BaseTool:
        tool = deps.tools.get(name)
        if tool is None:
            raise ToolFailed("TOOL_FAILED")  # Spring did not list it for this token (scope) - fail closed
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

    async def extract(state: HrState) -> dict:
        extraction = await deps.gateway.structured(
            deps.lease,
            purpose="PARAMETER_EXTRACTION",
            system=EXTRACTION_PROMPT,
            user=user_prompt(deps.message),
            schema=EXTRACTION_SCHEMA,
            model=LeaveExtraction,
            max_output_tokens=96,
        )
        p = plan_leave(deps.message, extraction, date.fromisoformat(state["business_date"]))
        return {
            "leave_type": p.leave_type,
            "start_date": p.start.isoformat() if p.start else None,
            "end_date": p.end.isoformat() if p.end else None,
            "duration": p.duration,
            "missing": p.missing,
            "warnings": [] if p.leave_type == "ANNUAL" else ["LEAVE_TYPE_NOT_SUPPORTED"],
        }

    def after_extract(state: HrState) -> str:
        if state["leave_type"] != "ANNUAL":
            return "unsupported"
        if state.get("start_date") and state.get("end_date"):
            return "app_plan"
        if not state.get("start_date") and state.get("duration"):
            return "app_plan"  # duration only: check it against the policy maximum (H04)
        return "clarify"

    def app_plan(state: HrState) -> dict:
        calls = [
            {
                "name": "get_leave_policy",
                "args": {"leaveType": "ANNUAL"},
                "id": "call_policy",
                "type": "tool_call",
            }
        ]
        if state.get("start_date") and state.get("end_date"):
            year = date.fromisoformat(state["start_date"]).year
            if 2020 <= year <= 2100:
                calls.append(
                    {
                        "name": "get_leave_balance",
                        "args": {"year": year},
                        "id": "call_app_balance",
                        "type": "tool_call",
                    }
                )
            calls.append(
                {
                    "name": "validate_leave_request",
                    "args": {
                        "leaveType": "ANNUAL",
                        "startDate": state["start_date"],
                        "endDate": state["end_date"],
                    },
                    "id": "call_validate",
                    "type": "tool_call",
                }
            )
        return {"messages": [AIMessage(content="", tool_calls=calls)]}

    async def app_tools(state: HrState) -> dict:
        last = state["messages"][-1]
        node = ToolNode([_tool(c["name"]) for c in last.tool_calls])
        return await node.ainvoke({"messages": [last]})

    def _by_id(state: HrState) -> dict[str, ToolMessage]:
        out: dict[str, ToolMessage] = {}
        for m in state["messages"]:
            if isinstance(m, ToolMessage):
                out[m.tool_call_id] = m
        return out

    def _max_days(msg: ToolMessage | None) -> int:
        if msg is None or msg.status == "error":
            raise ToolFailed(tool_error_code(msg.content) if msg else "TOOL_FAILED")
        try:
            facts = _PolicyOut.model_validate(_structured(msg)).facts
            return _whole(float(facts["maxWorkingDaysPerRequest"]))
        except (ValidationError, KeyError, TypeError, ValueError):
            raise ToolFailed("TOOL_FAILED") from None

    def _available(msg: ToolMessage | None, year: int) -> int | None:
        if msg is None:
            return None
        if msg.status == "error":
            if tool_error_code(msg.content) == "NOT_FOUND":
                return None  # no balance row for that year: Java reports NO_BALANCE_RECORD
            raise ToolFailed(tool_error_code(msg.content))
        try:
            b = _BalanceOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if b.year != year:
            raise ToolFailed("TOOL_FAILED")
        return b.availableDays

    def _validation(msg: ToolMessage | None) -> _ValidateOut:
        if msg is None or msg.status == "error":
            raise ToolFailed(tool_error_code(msg.content) if msg else "TOOL_FAILED")
        try:
            return _ValidateOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None

    def _failed(state: HrState, data: LeaveValidationData) -> dict:
        return {
            "result": _result(
                intent="LEAVE_APPLICATION",
                status="VALIDATION_FAILED",
                message=validation_message(data),
                data=data,
                warnings=_dedupe(state.get("warnings", [])),
            )
        }

    def check(state: HrState) -> dict:
        msgs = _by_id(state)
        max_days = _max_days(msgs.get("call_policy"))
        if not state.get("start_date"):
            duration = state["duration"]
            if duration > max_days:
                return _failed(
                    state,
                    LeaveValidationData(
                        startDate=None,
                        endDate=None,
                        workingDays=None,
                        requestedWorkingDays=duration,
                        maxWorkingDaysPerRequest=max_days,
                        availableDays=None,
                        violations=["EXCEEDS_MAX_PER_REQUEST"],
                    ),
                )
            return {"route": "clarify", "missing": ["START_DATE", "END_DATE"]}
        start, end = date.fromisoformat(state["start_date"]), date.fromisoformat(state["end_date"])
        v = _validation(msgs.get("call_validate"))
        available = _available(msgs.get("call_app_balance"), start.year)
        if v.valid:
            return {"route": "prepare_draft"}
        try:
            data = LeaveValidationData(
                startDate=start,
                endDate=end,
                workingDays=v.workingDays,
                requestedWorkingDays=None,
                maxWorkingDaysPerRequest=max_days,
                availableDays=available,
                violations=list(dict.fromkeys(v.violations)),
            )
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        return _failed(state, data)

    def after_check(state: HrState) -> str:
        if state.get("result") is not None:
            return END
        return state["route"]

    async def prepare_draft(state: HrState) -> dict:
        msg = await _call(
            "prepare_leave_draft",
            {"leaveType": "ANNUAL", "startDate": state["start_date"], "endDate": state["end_date"]},
            "call_prepare_draft",
        )
        if msg.status == "error":
            raise ToolFailed(tool_error_code(msg.content))
        try:
            d = _DraftOut.model_validate(_structured(msg))
            if d.startDate.isoformat() != state["start_date"] or d.endDate.isoformat() != state["end_date"]:
                raise ToolFailed("TOOL_FAILED")
            data = LeaveDraftData(
                draftId=d.draftId,
                draftVersion=d.draftVersion,
                startDate=d.startDate,
                endDate=d.endDate,
                workingDays=_whole(d.validatedDays),
                availableDaysBefore=_whole(d.availableDaysBefore),
                availableDaysAfter=_whole(d.availableDaysAfter),
            )
            pending = _result(
                intent="LEAVE_APPLICATION",
                status="WAITING_USER_CONFIRMATION",
                message=draft_message(data),
                data=data,
                requiresApproval=True,
                warnings=_dedupe(state.get("warnings", [])),
            )
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        return {"draft": data.model_dump(mode="json"), "pending": pending}

    def _resume_value(value: Any, kind: str) -> JobResume:
        try:
            resume = JobResume.model_validate(value)
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if resume.kind != kind:
            raise ToolFailed("TOOL_FAILED")
        return resume

    def await_confirmation(state: HrState) -> dict:
        # HITL pause 1: nothing below runs until Spring records the employee's explicit confirmation
        value = interrupt(
            {
                "waitFor": "USER_CONFIRMATION",
                "resourceId": state["draft"]["draftId"],
                "result": state["pending"],
            }
        )
        resume = _resume_value(value, "USER_CONFIRMATION")
        if resume.decision != "CONFIRMED" or resume.idempotencyKey is None:
            raise ToolFailed("TOOL_FAILED")
        return {
            "confirmation": {
                "approvalId": str(resume.approvalId),
                "idempotencyKey": str(resume.idempotencyKey),
            }
        }

    async def submit(state: HrState) -> dict:
        if deps.backend is None:
            raise ToolFailed("TOOL_FAILED")
        try:
            out = await deps.backend.finalize_leave(
                deps.lease,
                draft_id=state["draft"]["draftId"],
                approval_id=state["confirmation"]["approvalId"],
                idempotency_key=state["confirmation"]["idempotencyKey"],
            )
        except LeaseLost:
            raise
        except BackendError:
            raise ToolFailed(
                "TOOL_FAILED"
            ) from None  # stale / mismatched confirmation: Spring reserved nothing
        try:
            f = _FinalizeOut.model_validate(out)
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if f.requestId != state["draft"]["draftId"]:
            raise ToolFailed("TOOL_FAILED")
        submitted = f.model_dump(mode="json")
        if f.status == "CANCELLED" and f.violations:
            # the rules failed at submission time (e.g. the balance was used meanwhile): Spring cancelled the draft
            # and reserved nothing; report fresh Java facts
            start, end = state["draft"]["startDate"], state["draft"]["endDate"]
            year = date.fromisoformat(start).year
            v = _validation(
                await _call(
                    "validate_leave_request",
                    {"leaveType": "ANNUAL", "startDate": start, "endDate": end},
                    "call_revalidate",
                )
            )
            available = _available(await _call("get_leave_balance", {"year": year}, "call_rebalance"), year)
            max_days = _max_days(await _call("get_leave_policy", {"leaveType": "ANNUAL"}, "call_repolicy"))
            if v.valid:
                raise ToolFailed("TOOL_FAILED")  # facts moved again; Spring would reject a stale explanation
            data = LeaveValidationData(
                startDate=date.fromisoformat(start),
                endDate=date.fromisoformat(end),
                workingDays=v.workingDays,
                requestedWorkingDays=None,
                maxWorkingDaysPerRequest=max_days,
                availableDays=available,
                violations=list(dict.fromkeys(v.violations)),
            )
            return {"submitted": submitted, **_failed(state, data)}
        if f.status != "PENDING_APPROVAL":
            # a replay after a crash: the manager has decided (or the request was cancelled) meanwhile - report
            # that outcome from fresh Java facts, never wait for an approval that no longer exists
            return {"submitted": submitted}
        data = LeaveStatusData(
            requestId=f.requestId,
            status="PENDING_APPROVAL",
            startDate=date.fromisoformat(state["draft"]["startDate"]),
            endDate=date.fromisoformat(state["draft"]["endDate"]),
            requestedDays=f.workingDays,
        )
        pending = _result(
            intent="LEAVE_APPLICATION",
            status="WAITING_APPROVAL",
            message=waiting_approval_message(data),
            data=data,
            requiresApproval=True,
            warnings=_dedupe(state.get("warnings", [])),
        )
        return {"submitted": submitted, "pending": pending}

    def after_submit(state: HrState) -> str:
        if state.get("result") is not None:
            return END
        return "await_approval" if state["submitted"]["status"] == "PENDING_APPROVAL" else "report_decision"

    def await_approval(state: HrState) -> dict:
        # HITL pause 2: only the assigned manager's decision (Spring ApprovalService) continues the graph
        value = interrupt(
            {
                "waitFor": "MANAGER_APPROVAL",
                "resourceId": state["submitted"]["requestId"],
                "result": state["pending"],
            }
        )
        resume = _resume_value(value, "MANAGER_DECISION")
        if resume.decision not in ("APPROVED", "REJECTED"):
            raise ToolFailed("TOOL_FAILED")
        return {}

    async def report_decision(state: HrState) -> dict:
        request_id = state["submitted"]["requestId"]
        msg = await _call("get_leave_status", {"requestId": request_id}, "call_decision_status")
        if msg.status == "error":
            raise ToolFailed(tool_error_code(msg.content))
        try:
            s = _StatusOut.model_validate(_structured(msg))
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        if s.requestId != request_id or s.status not in ("APPROVED", "REJECTED", "CANCELLED"):
            raise ToolFailed("TOOL_FAILED")
        data = LeaveStatusData(
            requestId=s.requestId,
            status=s.status,
            startDate=s.startDate,
            endDate=s.endDate,
            requestedDays=s.requestedDays,
        )
        return {
            "result": _result(
                intent="LEAVE_APPLICATION",
                status="COMPLETED",
                message=decision_message(data),
                data=data,
                warnings=_dedupe(state.get("warnings", [])),
            )
        }

    async def plan(state: HrState) -> dict:
        if state["intent"] == "LEAVE_BALANCE":
            tool = _tool("get_leave_balance")  # authorization discovery must succeed before model selection
            selected = await select_balance_tool(
                deps.gateway,
                deps.lease,
                message=deps.message,
                year=state["year"],
                description=tool.description,
            )
            if selected.arguments.year != state["year"]:
                raise ToolFailed("TOOL_FAILED")  # a valid schema cannot authorize a different year
            call = {
                "name": selected.name,
                "args": selected.arguments.model_dump(),
                "id": "call_balance",
                "type": "tool_call",
            }
        else:
            call = {
                "name": "get_leave_status",
                "args": {"requestId": state["request_id"]},
                "id": "call_status",
                "type": "tool_call",
            }
        return {"messages": [AIMessage(content="", tool_calls=[call])]}

    def validate(state: HrState) -> dict:
        msg = next((m for m in reversed(state["messages"]) if isinstance(m, ToolMessage)), None)
        if msg is None:
            raise ToolFailed("TOOL_FAILED")
        warnings = _dedupe(state.get("warnings", []))
        if msg.status == "error":
            code = tool_error_code(msg.content)
            if code == "NOT_FOUND" and state["intent"] == "LEAVE_STATUS":
                # someone else's request and a missing one are indistinguishable by design
                return {
                    "result": _result(
                        intent="LEAVE_STATUS",
                        status="CLARIFICATION_REQUIRED",
                        message=NOT_FOUND_MESSAGE,
                        data=ClarificationData(missing=["REQUEST_ID"]),
                        warnings=warnings,
                    )
                }
            raise ToolFailed(code)
        structured = (
            (msg.artifact or {}).get("structured_content") if isinstance(msg.artifact, dict) else None
        )
        try:
            if state["intent"] == "LEAVE_BALANCE":
                b = _BalanceOut.model_validate(structured)
                if b.year != state["year"]:
                    raise ToolFailed("TOOL_FAILED")
                days = state.get("what_if_days")
                data = LeaveBalanceData(
                    year=b.year,
                    entitlementDays=b.entitlementDays,
                    approvedDays=b.approvedDays,
                    reservedDays=b.reservedDays,
                    availableDays=b.availableDays,
                    whatIfDays=days,
                    whatIfRemainingDays=None if days is None else b.availableDays - days,
                )
                message = balance_message(data) if days is None else what_if_message(data)
            else:
                s = _StatusOut.model_validate(structured)
                if s.requestId != state["request_id"]:
                    raise ToolFailed("TOOL_FAILED")
                data = LeaveStatusData(
                    requestId=s.requestId,
                    status=s.status,
                    startDate=s.startDate,
                    endDate=s.endDate,
                    requestedDays=s.requestedDays,
                )
                message = status_message(data)
        except ValidationError:
            raise ToolFailed("TOOL_FAILED") from None
        return {
            "result": _result(
                intent=state["intent"], status="COMPLETED", message=message, data=data, warnings=warnings
            )
        }

    def clarify(state: HrState) -> dict:
        missing = state.get("missing") or (
            ["START_DATE", "END_DATE"] if state.get("intent") == "LEAVE_APPLICATION" else ["INTENT"]
        )
        return {
            "result": _result(
                intent=state["intent"],
                status="CLARIFICATION_REQUIRED",
                message=CLARIFY_MESSAGE.get(missing[0], "請再具體說明你想查詢的內容。"),
                data=ClarificationData(missing=missing),
                warnings=_dedupe(state.get("warnings", [])),
            )
        }

    def redirect(state: HrState) -> dict:
        return {
            "result": _result(
                intent="KNOWLEDGE_QA",
                status="REDIRECTED",
                message=REDIRECT_MESSAGE,
                data=None,
                warnings=_dedupe(state.get("warnings", [])),
            )
        }

    def unsupported(state: HrState) -> dict:
        warnings = _dedupe(state.get("warnings", []))
        message = next(
            (UNSUPPORTED_MESSAGE[w] for w in warnings if w in UNSUPPORTED_MESSAGE), DEFAULT_UNSUPPORTED
        )
        return {
            "result": _result(
                intent=state["intent"], status="UNSUPPORTED", message=message, data=None, warnings=warnings
            )
        }

    def after_route(state: HrState) -> Route:
        return state["route"]

    def after_validate(state: HrState) -> str:
        return END

    g = StateGraph(HrState)
    g.add_node("route", route)
    g.add_node("plan", plan)
    g.add_node("tools", tool_node)
    g.add_node("validate", validate)
    g.add_node("clarify", clarify)
    g.add_node("redirect", redirect)
    g.add_node("unsupported", unsupported)
    g.add_node("extract", extract)
    g.add_node("app_plan", app_plan)
    g.add_node("app_tools", app_tools)
    g.add_node("check", check)
    g.add_node("prepare_draft", prepare_draft)
    g.add_node("await_confirmation", await_confirmation)
    g.add_node("submit", submit)
    g.add_node("await_approval", await_approval)
    g.add_node("report_decision", report_decision)
    g.add_edge(START, "route")
    g.add_conditional_edges("route", after_route, ["plan", "extract", "clarify", "redirect", "unsupported"])
    g.add_edge("plan", "tools")
    g.add_edge("tools", "validate")
    g.add_conditional_edges("validate", after_validate, [END])
    g.add_conditional_edges("extract", after_extract, ["app_plan", "clarify", "unsupported"])
    g.add_edge("app_plan", "app_tools")
    g.add_edge("app_tools", "check")
    g.add_conditional_edges("check", after_check, ["clarify", "prepare_draft", END])
    g.add_edge("prepare_draft", "await_confirmation")
    g.add_edge("await_confirmation", "submit")
    g.add_conditional_edges("submit", after_submit, ["await_approval", "report_decision", END])
    g.add_edge("await_approval", "report_decision")
    g.add_edge("report_decision", END)
    for terminal in ("clarify", "redirect", "unsupported"):
        g.add_edge(terminal, END)
    return g.compile(checkpointer=checkpointer)


def initial_state(requested_intent: str, business_date: date) -> HrState:
    return {
        "requested_intent": requested_intent,
        "business_date": business_date.isoformat(),
        "warnings": [],
        "messages": [],
    }
