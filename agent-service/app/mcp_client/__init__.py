"""MCP client of the Spring MCP server: langchain-mcp-adapters over streamable HTTP.

* The delegation token lives only in :class:`DelegationToken` (an ``httpx.Auth``), never in graph state, tool
  arguments, checkpoints or logs. The worker refreshes it in place; the next request uses the new value.
* Identity is never an argument: Spring derives tenant / actor from the token and rejects identity fields.
* Read-only tools are retried once after a transport failure; prepare_leave_draft (a write) is not - the
  next attempt of the job gets the same draft back (Spring: one DRAFT per job and dates); MCP tool errors
  (``isError``) are not retried and surface as ToolMessage(status="error") with a stable errorCode.
"""

from __future__ import annotations

import asyncio
import json
import logging
from collections.abc import Awaitable, Callable
from typing import Any

import httpx
from langchain_core.tools import BaseTool
from langchain_mcp_adapters.client import MultiServerMCPClient
from langchain_mcp_adapters.interceptors import MCPToolCallRequest

from app import observability

log = logging.getLogger("peoplemind.mcp")

READ_ONLY_TOOLS = frozenset(
    {
        "get_leave_balance",
        "get_leave_status",
        "get_leave_policy",
        "validate_leave_request",
        "search_knowledge",
    }
)
LOGGABLE_TOOLS = READ_ONLY_TOOLS | {
    "get_department_statistics",
    "get_report_status",
    "prepare_leave_draft",
    "prepare_report_draft",
}


class DelegationToken(httpx.Auth):
    """Mutable bearer credential for one job run; repr never shows the value."""

    def __init__(self, token: str):
        self._token = token

    def set(self, token: str) -> None:
        self._token = token

    def clear(self) -> None:
        self._token = ""

    def auth_flow(self, request: httpx.Request):
        if self._token:
            request.headers["Authorization"] = f"Bearer {self._token}"
        # the MCP session is opened inside the tool span (see traced_calls), so this carries that span's context
        observability.inject(request.headers)
        yield request

    def __repr__(self) -> str:
        return "DelegationToken(***)"


class McpUnavailable(Exception):
    error_code = "MCP_UNAVAILABLE"


def retry_reads_once(timeout_seconds: float):
    """Interceptor: per-call timeout; one retry of a read-only tool after a transport error or timeout."""

    async def interceptor(
        request: MCPToolCallRequest, handler: Callable[[MCPToolCallRequest], Awaitable[Any]]
    ):
        attempts = 2 if request.name in READ_ONLY_TOOLS else 1
        for attempt in range(1, attempts + 1):
            try:
                return await asyncio.wait_for(handler(request), timeout=timeout_seconds)
            except (httpx.TransportError, TimeoutError) as e:
                log.warning(
                    "mcp transport failure tool=%s attempt=%d type=%s",
                    request.name,
                    attempt,
                    type(e).__name__,
                )
                if attempt == attempts:
                    raise McpUnavailable() from None
        raise McpUnavailable()

    return interceptor


def traced_calls():
    """Outermost interceptor: one client span per MCP tool call (tool name + outcome only, never arguments)."""

    async def interceptor(
        request: MCPToolCallRequest, handler: Callable[[MCPToolCallRequest], Awaitable[Any]]
    ):
        # A changed / untrusted tool catalog must not inject free-form content into logs.
        safe_name = request.name if request.name in LOGGABLE_TOOLS else "unknown"
        with (
            observability.tool_span(request.name) as span,
            observability.operation_log(log, "mcp.call " + safe_name) as operation,
        ):
            try:
                result = await handler(request)
            except McpUnavailable:
                observability.mark(span, "ERROR", McpUnavailable.error_code)
                raise
            is_error = bool(getattr(result, "isError", False))
            operation.status = "ERROR" if is_error else "SUCCESS"
            operation.error_code = "TOOL_ERROR" if is_error else None
            observability.mark(
                span,
                "ERROR" if is_error else "SUCCESS",
                tool_error_code(getattr(result, "content", None)) if is_error else None,
            )
            return result

    return interceptor


def build_client(url: str, auth: DelegationToken, timeout_seconds: float) -> MultiServerMCPClient:
    return MultiServerMCPClient(
        {
            "peoplemind": {
                "transport": "streamable_http",
                "url": url,
                "auth": auth,
                "timeout": timeout_seconds,
                "terminate_on_close": False,
            }
        },
        tool_interceptors=[traced_calls(), retry_reads_once(timeout_seconds)],
        handle_tool_errors=True,
    )


async def load_tools(
    client: MultiServerMCPClient, timeout_seconds: float | None = None
) -> dict[str, BaseTool]:
    """tools/list with an overall deadline. The transport timeout alone does not bound it: against a server that
    accepts the connection but never answers, the MCP session waits for the initialize response indefinitely
    (audit AUD-E6, found by test_timeouts_and_isolation.py)."""
    try:
        with observability.operation_log(log, "mcp.list_tools"):
            tools = await asyncio.wait_for(client.get_tools(), timeout=timeout_seconds)
            log.info("operation=mcp.list_tools tool_count=%d", len(tools))
    except Exception as e:  # noqa: BLE001 - transport / auth / timeout errors of tools/list mean "MCP unavailable"
        log.warning("mcp tools/list failed type=%s", type(e).__name__)
        raise McpUnavailable() from None
    return {t.name: t for t in tools}


def tool_error_code(content: Any) -> str:
    """errorCode of an MCP tool error (Spring returns {"errorCode": ...} as text content)."""
    text = content
    if isinstance(content, list):
        text = next((c.get("text") for c in content if isinstance(c, dict) and c.get("text")), "")
    try:
        code = json.loads(text).get("errorCode") if isinstance(text, str) else None
    except (ValueError, AttributeError):
        code = None
    return code if isinstance(code, str) and code.isupper() and len(code) <= 64 else "TOOL_FAILED"
