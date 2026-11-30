"""TEST-ONLY fakes. Nothing here is imported by the application; production uses the real Spring backend,
the real MCP server and the real local model through the Spring Model Gateway."""

from __future__ import annotations

import json
from collections.abc import Callable
from typing import Any
from uuid import uuid4

from langchain_core.tools import StructuredTool, ToolException
from pydantic import BaseModel, ConfigDict

from app.backend_client import Lease

TEST_LEASE = Lease(uuid4(), uuid4(), 1)
TEST_TOKEN = "eyJhbGciOiJSUzI1NiJ9.TEST-ONLY-DELEGATION-TOKEN.sig"


class FakeGateway:
    """TEST-ONLY stand-in for ModelGateway: returns scripted decisions and records the prompts."""

    def __init__(self, *decisions: Any):
        self.decisions = list(decisions)
        self.calls: list[dict] = []

    async def structured(self, lease, *, purpose, system, user, schema, model, max_output_tokens=256):
        self.calls.append({"purpose": purpose, "system": system, "user": user, "schema": schema})
        nxt = self.decisions.pop(0)
        if isinstance(nxt, BaseException):
            raise nxt
        return model.model_validate(nxt)


class FakeBalanceGateway(FakeGateway):
    """TEST-ONLY scripted own-balance selector for existing graph/worker regression tests.

    Dedicated selection security tests use FakeGateway with explicit (including malicious) outputs instead.
    """

    async def structured(self, lease, *, purpose, system, user, schema, model, max_output_tokens=256):
        if purpose == "TOOL_SELECTION":
            self.calls.append({"purpose": purpose, "system": system, "user": user, "schema": schema})
            return model.model_validate(
                {"name": "get_leave_balance", "arguments": {"year": json.loads(user)["resolvedYear"]}}
            )
        return await super().structured(
            lease,
            purpose=purpose,
            system=system,
            user=user,
            schema=schema,
            model=model,
            max_output_tokens=max_output_tokens,
        )


class _YearArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    year: int


class _RequestArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    requestId: str


class _PolicyArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    leaveType: str


class _DatesArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    leaveType: str
    startDate: str
    endDate: str


class _StatisticsArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    period: str
    departmentId: str | None = None


class _ReportIdArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reportId: str


class _PrepareReportArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reportType: str
    period: str
    metricSnapshotId: str
    summary: dict
    departmentId: str | None = None


class _SearchArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query: str
    topK: int | None = None
    knowledgeBaseId: str | None = None


ARG_SCHEMAS = {
    "get_leave_balance": _YearArgs,
    "get_leave_status": _RequestArgs,
    "get_leave_policy": _PolicyArgs,
    "validate_leave_request": _DatesArgs,
    "prepare_leave_draft": _DatesArgs,
    "get_department_statistics": _StatisticsArgs,
    "get_report_status": _ReportIdArgs,
    "prepare_report_draft": _PrepareReportArgs,
    "search_knowledge": _SearchArgs,
}


def stub_tool(name: str, behaviour: Callable[[dict], Any]) -> StructuredTool:
    """TEST-ONLY MCP tool double with the adapter's content_and_artifact shape. ``behaviour`` returns the
    structuredContent dict, or raises StubToolError(errorCode) to mimic an MCP isError result."""
    schema = ARG_SCHEMAS[name]
    calls: list[dict] = []

    async def run(**kwargs):
        kwargs = {k: v for k, v in kwargs.items() if v is not None}  # MCP adapters drop unset optionals
        calls.append(kwargs)
        out = behaviour(kwargs)
        return json.dumps(out), {"structured_content": out}

    tool = StructuredTool.from_function(
        coroutine=run,
        name=name,
        description=f"TEST-ONLY {name}",
        args_schema=schema,
        response_format="content_and_artifact",
        handle_tool_error=lambda e: str(e),
    )
    tool.metadata = {"calls": calls}
    return tool


class StubToolError(ToolException):
    def __init__(self, code: str):
        super().__init__(json.dumps({"errorCode": code}))
