"""Tracing and structured logging of the agent processes.

* Traces: OpenTelemetry SDK with the OTLP/HTTP exporter, only when ``OTEL_ENABLED=true`` (compose.observability).
  A job run continues the trace of the request that created the job (``JobClaim.traceParent``); every call to
  the Spring internal API and the MCP server carries the W3C ``traceparent`` header, so Spring, the worker, the MCP
  tool calls, Qdrant and the model gateway end up in one trace. Without ``OTEL_ENABLED`` nothing is exported, but
  the incoming trace id is still forwarded (the backend logs keep the same trace id).
* Span attributes are identifiers and codes only: job type, attempt, tool name, outcome, error code - never
  arguments, prompts, tool output or model text.
* Logs: one JSON object per line with the same field names as the Spring ECS logs (``@timestamp``, ``log.level``,
  ``service.name``, ``log.logger``, ``message``, ``traceId``, ``spanId``) plus the allow-listed operation fields
  passed with ``extra=`` (``operation``, ``status``, ``error_code``, ``duration_ms``, ``event``).
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import time
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, datetime

import httpx
from opentelemetry import context as otel_context
from opentelemetry import propagate, trace
from opentelemetry.trace import SpanKind, Status, StatusCode
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator

TRACER_NAME = "peoplemind.agent"
_W3C = TraceContextTextMapPropagator()
# fields a log call may add with extra=...; anything else passed as extra is dropped from the JSON line
OPERATION_FIELDS = ("event", "operation", "status", "error_code", "duration_ms")
_configured_service: str | None = None


@dataclass
class OperationLog:
    """Outcome codes only; never place model/tool output in these fields."""

    status: str = "SUCCESS"
    error_code: str | None = None


@contextlib.contextmanager
def operation_log(logger: logging.Logger, operation: str) -> Iterator[OperationLog]:
    """Log a bounded, code-defined operation inside its existing trace, without bodies or exceptions."""
    started = time.monotonic()
    result = OperationLog()
    logger.info("operation=%s status=STARTED", operation, extra={"operation": operation, "status": "STARTED"})
    try:
        yield result
    except BaseException as exc:
        # Includes cancellation so an interrupted graph is not reported as a successful completion.
        result.status = "CANCELLED" if isinstance(exc, asyncio.CancelledError) else "FAILED"
        raise
    finally:
        duration = int((time.monotonic() - started) * 1000)
        logger.info(
            "operation=%s status=%s duration_ms=%d error_code=%s",
            operation,
            result.status,
            duration,
            result.error_code,
            extra={
                "operation": operation,
                "status": result.status,
                "error_code": result.error_code,
                "duration_ms": duration,
            },
        )


def _enabled() -> bool:
    return os.environ.get("OTEL_ENABLED", "false").strip().lower() == "true"


def setup_tracing(default_service_name: str) -> bool:
    """Install the global tracer provider once per process; returns whether spans are exported."""
    global _configured_service
    if _configured_service is not None:
        return _enabled()
    _configured_service = os.environ.get("OTEL_SERVICE_NAME") or default_service_name
    if not _enabled():
        return False
    from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
    from opentelemetry.sdk.resources import Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    endpoint = os.environ.get("OTEL_EXPORTER_OTLP_ENDPOINT", "http://jaeger:4318").rstrip("/")
    provider = TracerProvider(resource=Resource.create({"service.name": _configured_service}))
    provider.add_span_processor(
        BatchSpanProcessor(OTLPSpanExporter(endpoint=endpoint + "/v1/traces", timeout=5))
    )
    trace.set_tracer_provider(provider)
    return True


def shutdown_tracing() -> None:
    provider = trace.get_tracer_provider()
    with contextlib.suppress(Exception):
        provider.shutdown()  # flushes the batch processor; a no-op provider has no shutdown


def tracer() -> trace.Tracer:
    return trace.get_tracer(TRACER_NAME)


def parent_context(traceparent: str | None) -> otel_context.Context | None:
    """Context of a stored W3C traceparent; None (new root) when missing or malformed."""
    if not traceparent:
        return None
    ctx = _W3C.extract({"traceparent": traceparent})
    span_ctx = trace.get_current_span(ctx).get_span_context()
    return ctx if span_ctx.is_valid else None


@contextlib.contextmanager
def job_span(job_type: str, attempt: int, traceparent: str | None) -> Iterator[trace.Span]:
    """The span of one job execution, child of the request that created the job."""
    with tracer().start_as_current_span(
        "agent.job " + job_type,
        context=parent_context(traceparent),
        kind=SpanKind.CONSUMER,
        attributes={"peoplemind.job_type": job_type, "peoplemind.attempt": attempt},
    ) as span:
        yield span


@contextlib.contextmanager
def tool_span(tool: str) -> Iterator[trace.Span]:
    with tracer().start_as_current_span(
        "mcp.call " + tool, kind=SpanKind.CLIENT, attributes={"rpc.system": "mcp", "rpc.method": tool}
    ) as span:
        yield span


def mark(span: trace.Span, outcome: str, error_code: str | None = None) -> None:
    """Record the outcome (a code, never a message) on a span."""
    span.set_attribute("peoplemind.outcome", outcome)
    if error_code:
        span.set_attribute("peoplemind.error_code", error_code)
        span.set_status(Status(StatusCode.ERROR, error_code))


def inject(headers: httpx.Headers | dict) -> None:
    """Add the current trace context (traceparent) to outgoing headers."""
    propagate.inject(headers)


async def inject_hook(request: httpx.Request) -> None:
    """httpx request event hook: every backend call continues the current trace."""
    propagate.inject(request.headers)


def current_ids() -> tuple[str | None, str | None]:
    ctx = trace.get_current_span().get_span_context()
    if not ctx.is_valid:
        return None, None
    return format(ctx.trace_id, "032x"), format(ctx.span_id, "016x")


class JsonFormatter(logging.Formatter):
    """structured logs; the message is the already-sanitised format string output of our loggers."""

    def __init__(self, service_name: str):
        super().__init__()
        self.service_name = service_name

    def format(self, record: logging.LogRecord) -> str:
        out: dict[str, object] = {
            "@timestamp": datetime.fromtimestamp(record.created, UTC)
            .isoformat(timespec="milliseconds")
            .replace("+00:00", "Z"),
            "log.level": record.levelname,
            "service.name": self.service_name,
            "log.logger": record.name,
            "message": record.getMessage(),
        }
        trace_id, span_id = current_ids()
        if trace_id:
            out["traceId"] = trace_id
            out["spanId"] = span_id
        for field in OPERATION_FIELDS:
            value = getattr(record, field, None)
            if value is not None:
                out[field] = value
        if record.exc_info:
            # exception type only: messages / tracebacks of HTTP or model errors may echo request content
            out["error.type"] = record.exc_info[0].__name__ if record.exc_info[0] else "Exception"
        return json.dumps(out, ensure_ascii=False, default=str)


def setup_logging(service_name: str, level: int = logging.INFO) -> None:
    """JSON lines to stderr (LOG_FORMAT=plain keeps the text format for local debugging)."""
    root = logging.getLogger()
    for h in list(root.handlers):
        root.removeHandler(h)
    handler = logging.StreamHandler()
    if os.environ.get("LOG_FORMAT", "ecs").strip().lower() == "plain":
        handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(name)s %(message)s"))
    else:
        handler.setFormatter(JsonFormatter(os.environ.get("OTEL_SERVICE_NAME") or service_name))
    root.addHandler(handler)
    root.setLevel(level)
    # third-party request logs could contain URLs with ids; keep them at WARNING
    for noisy in ("httpx", "httpcore", "mcp", "langchain_mcp_adapters", "opentelemetry"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
