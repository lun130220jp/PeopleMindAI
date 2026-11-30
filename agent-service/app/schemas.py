"""Pydantic models of the worker <-> backend contracts (contracts/agent-job.schema.json, agent-result.schema.json).

Every model forbids undefined fields, so a drifted payload fails here instead of silently losing data. The
backend validates the same JSON schemas again and re-checks every number.
"""

from __future__ import annotations

from datetime import date
from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, model_validator

Strict = ConfigDict(extra="forbid", frozen=True)

AgentIntent = Literal[
    "KNOWLEDGE_QA",
    "LEAVE_BALANCE",
    "LEAVE_APPLICATION",
    "LEAVE_STATUS",
    "REPORT_GENERATION",
    "REPORT_STATUS",
    "CLARIFICATION_REQUIRED",
    "UNSUPPORTED",
]
ResultStatus = Literal[
    "COMPLETED",
    "CLARIFICATION_REQUIRED",
    "UNSUPPORTED",
    "REDIRECTED",
    "VALIDATION_FAILED",
    "WAITING_USER_CONFIRMATION",
    "WAITING_APPROVAL",
]
WAITING_STATUSES = frozenset({"WAITING_USER_CONFIRMATION", "WAITING_APPROVAL"})
Warning_ = Literal[
    "OTHER_PERSON_NOT_SUPPORTED",
    "INTENT_ADJUSTED",
    "FEATURE_NOT_AVAILABLE",
    "USE_KNOWLEDGE_CHAT",
    "LEAVE_TYPE_NOT_SUPPORTED",
    "START_LEAVE_APPLICATION",
    "REPORT_NOT_PERMITTED",
]
LeaveViolation = Literal[
    "UNSUPPORTED_LEAVE_TYPE",
    "INVALID_DATE_RANGE",
    "PAST_DATE",
    "CROSS_YEAR_NOT_SUPPORTED",
    "EXCEEDS_MAX_PER_REQUEST",
    "NO_WORKING_DAYS",
    "NO_BALANCE_RECORD",
    "INSUFFICIENT_BALANCE",
    "OVERLAPPING_REQUEST",
    "EMPLOYEE_NOT_ACTIVE",
    "NO_APPROVER",
]


class FollowUp(BaseModel):
    """Spring's note that the previous answer in this conversation was the actor's leave balance."""

    model_config = Strict
    previousIntent: Literal["LEAVE_BALANCE"]
    year: int = Field(ge=2020, le=2100)


class JobInput(BaseModel):
    model_config = Strict
    intent: str
    message: str = Field(max_length=2000)
    conversationId: UUID | None = None
    reportParameters: dict | None = None
    followUp: FollowUp | None = None


class JobContext(BaseModel):
    model_config = Strict
    businessDate: date
    timezone: str


class JobResume(BaseModel):
    """The human decision a RESUMING job continues with (ADR-017). Spring creates it; the LLM never does."""

    model_config = Strict
    kind: Literal["USER_CONFIRMATION", "MANAGER_DECISION", "REPORT_DECISION"]
    approvalId: UUID
    decision: Literal["CONFIRMED", "APPROVED", "REJECTED"]
    idempotencyKey: UUID | None = None


class JobClaim(BaseModel):
    """POST /internal/v1/jobs/claim (200). The delegation token is kept out of every graph state / log."""

    model_config = Strict
    jobId: UUID
    tenantId: UUID
    actorId: UUID
    jobType: Literal["HR_AGENT", "REPORT_AGENT"]
    status: Literal["RUNNING"]
    executionVersion: int = Field(ge=1)
    leaseToken: UUID
    leaseUntil: str
    attempt: int = Field(ge=1, le=3)
    delegationToken: str = Field(repr=False)
    delegationTokenExpiresAt: str
    # W3C traceparent of the creating request: the job span continues that trace; identifiers only
    traceParent: str | None = Field(default=None, pattern=r"^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")
    resume: JobResume | None = None
    input: JobInput
    scopes: list[str]
    context: JobContext


class LeaveBalanceData(BaseModel):
    model_config = Strict
    kind: Literal["LEAVE_BALANCE"] = "LEAVE_BALANCE"
    year: int = Field(ge=2020, le=2100)
    entitlementDays: int = Field(ge=0, le=366)
    approvedDays: int = Field(ge=0, le=366)
    reservedDays: int = Field(ge=0, le=366)
    availableDays: int = Field(ge=-366, le=366)
    # (M01) what-if follow-up; omitted from the contract JSON when not asked
    whatIfDays: int | None = Field(default=None, ge=1, le=366)
    whatIfRemainingDays: int | None = Field(default=None, ge=-366, le=366)

    @model_validator(mode="after")
    def _what_if_consistent(self) -> LeaveBalanceData:
        if (self.whatIfDays is None) != (self.whatIfRemainingDays is None):
            raise ValueError("whatIfDays and whatIfRemainingDays go together")
        if self.whatIfDays is not None and self.whatIfRemainingDays != self.availableDays - self.whatIfDays:
            raise ValueError("whatIfRemainingDays must equal availableDays - whatIfDays")
        return self


class LeaveStatusData(BaseModel):
    model_config = Strict
    kind: Literal["LEAVE_STATUS"] = "LEAVE_STATUS"
    requestId: UUID
    status: Literal["DRAFT", "PENDING_APPROVAL", "APPROVED", "REJECTED", "CANCELLED"]
    startDate: date
    endDate: date
    requestedDays: int = Field(ge=0, le=366)


class ClarificationData(BaseModel):
    model_config = Strict
    kind: Literal["CLARIFICATION"] = "CLARIFICATION"
    missing: list[
        Literal[
            "INTENT", "YEAR", "REQUEST_ID", "START_DATE", "END_DATE", "PERIOD", "REPORT_ID", "REPORT_SCOPE"
        ]
    ] = Field(min_length=1, max_length=3)


class LeaveDraftData(BaseModel):
    """A validated DRAFT of this job (prepare_leave_draft); nothing is reserved before the employee confirms."""

    model_config = Strict
    kind: Literal["LEAVE_DRAFT"] = "LEAVE_DRAFT"
    draftId: UUID
    draftVersion: int = Field(ge=0)
    leaveType: Literal["ANNUAL"] = "ANNUAL"
    startDate: date
    endDate: date
    workingDays: int = Field(ge=1, le=10)
    availableDaysBefore: int = Field(ge=-366, le=366)
    availableDaysAfter: int = Field(ge=-366, le=366)


class LeaveValidationData(BaseModel):
    """Java leave-rule rejection. Dates are None when the user gave only a duration."""

    model_config = Strict
    kind: Literal["LEAVE_VALIDATION"] = "LEAVE_VALIDATION"
    startDate: date | None
    endDate: date | None
    workingDays: int | None = Field(ge=0, le=366)
    requestedWorkingDays: int | None = Field(ge=1, le=366)
    maxWorkingDaysPerRequest: int | None = Field(ge=1, le=366)
    availableDays: int | None = Field(ge=-366, le=366)
    violations: list[LeaveViolation] = Field(min_length=1, max_length=11)


class ReportStatusData(BaseModel):
    """A report of this job (REPORT_GENERATION) or one visible to the actor (REPORT_STATUS). Report numbers are
    never part of an agent result: they live in the report view, rendered from the metric snapshot."""

    model_config = Strict
    kind: Literal["REPORT_STATUS"] = "REPORT_STATUS"
    reportId: UUID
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
    period: str = Field(pattern=r"^[0-9]{4}-(0[1-9]|1[0-2])$")
    scopeType: Literal["TENANT", "DEPARTMENT"]
    versionNumber: int = Field(ge=0, le=1000)


ResultData = Annotated[
    LeaveBalanceData
    | LeaveStatusData
    | ClarificationData
    | LeaveDraftData
    | LeaveValidationData
    | ReportStatusData,
    Field(discriminator="kind"),
]


class AgentResult(BaseModel):
    """contracts/agent-result.schema.json. requiresApproval is derived from the status: only a HITL pause
    (WAITING_*) sets it, and a pause is only accepted by Spring's /suspend. The LLM can never approve."""

    model_config = Strict
    schemaVersion: Literal["1.0", "1.1", "1.2"] = "1.1"
    intent: AgentIntent
    status: ResultStatus
    message: str = Field(min_length=1, max_length=1000)
    data: ResultData | None
    citations: list[dict] = Field(default_factory=list, max_length=0)
    requiresApproval: bool = False
    warnings: list[Warning_] = Field(default_factory=list, max_length=5)

    @model_validator(mode="after")
    def _approval_only_for_pauses(self) -> AgentResult:
        if self.requiresApproval != (self.status in WAITING_STATUSES):
            raise ValueError("requiresApproval must be true exactly for WAITING statuses")
        if len(set(self.warnings)) != len(self.warnings):
            raise ValueError("warnings must be unique")
        return self

    def to_contract(self) -> dict:
        out = self.model_dump(mode="json")
        data = out.get("data")
        if isinstance(data, dict) and data.get("kind") == "LEAVE_BALANCE":
            for key in ("whatIfDays", "whatIfRemainingDays"):
                if data.get(key) is None:
                    data.pop(key, None)
        return out
