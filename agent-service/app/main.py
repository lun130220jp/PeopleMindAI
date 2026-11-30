"""FastAPI entry point for the internal health, metrics and reranker APIs."""

import hashlib
import hmac
import ipaddress
import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, PlainTextResponse
from opentelemetry import propagate
from opentelemetry.trace import SpanKind
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from app import __version__, observability, reranker
from app.config import get_settings

SERVICE_NAME = "peoplemind-agent-service"
UNTRACED = frozenset({"/health", "/metrics"})


@asynccontextmanager
async def lifespan(_: FastAPI) -> AsyncIterator[None]:
    observability.setup_logging(SERVICE_NAME)
    # uvicorn configured its own text handlers before the app started: route them through the JSON root handler
    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        logging.getLogger(name).handlers.clear()
        logging.getLogger(name).propagate = True
    observability.setup_tracing(SERVICE_NAME)
    reranker.preload(get_settings())
    yield
    observability.shutdown_tracing()


app = FastAPI(
    title="PeopleMind Agent Service",
    version=__version__,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
    lifespan=lifespan,
    # FastAPI's native OpenTelemetry (0.165) is off: it would also trace the 15 s /metrics scrapes and /health
    # probes, and its log signal records exception messages. trace_requests below is the one server span.
    telemetry={"tracing": False, "metrics": False, "logs": False, "operation_spans": False},
)
app.include_router(reranker.router)


@app.middleware("http")
async def trace_requests(request: Request, call_next):
    """Server span continuing the caller's traceparent (Spring's rerank call); path and status only."""
    if request.url.path in UNTRACED:
        return await call_next(request)
    ctx = propagate.extract(dict(request.headers))
    with observability.tracer().start_as_current_span(
        f"{request.method} unmatched",
        context=ctx,
        kind=SpanKind.SERVER,
        attributes={"http.request.method": request.method},
    ) as span:
        response = await call_next(request)
        # the route template, never the raw path: an unknown path (or one with identifiers) must not become a
        # span name or attribute; the router sets scope["route"] while handling the request
        route = getattr(request.scope.get("route"), "path", None)
        if route:
            span.update_name(f"{request.method} {route}")
            span.set_attribute("http.route", route)
        span.set_attribute("http.response.status_code", response.status_code)
        return response


@app.exception_handler(RequestValidationError)
async def validation_error(_: Request, exc: RequestValidationError) -> JSONResponse:
    # only field locations and error types: FastAPI's default body echoes the (possibly confidential) input
    fields = [
        {"field": ".".join(str(p) for p in e.get("loc", ())), "type": e.get("type")} for e in exc.errors()
    ]
    return JSONResponse(
        status_code=422, content={"errorCode": "VALIDATION_FAILED", "violations": fields[:20]}
    )


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "UP", "version": __version__}


def _loopback(host: str | None) -> bool:
    try:
        return host is not None and ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def metrics_allowed(request: Request) -> bool:
    """Audit AUD-B1: Prometheus with the bearer METRICS_SCRAPE_TOKEN, or loopback inside the container."""
    if _loopback(request.client.host if request.client else None):
        return True
    token = get_settings().metrics_scrape_token
    if token is None or not token.get_secret_value().strip():
        return False
    header = request.headers.get("authorization", "")
    if header[:7].lower() != "bearer ":
        return False
    expected = hashlib.sha256(token.get_secret_value().strip().encode()).digest()
    return hmac.compare_digest(expected, hashlib.sha256(header[7:].strip().encode()).digest())


@app.get("/metrics", response_class=PlainTextResponse)
def metrics(request: Request) -> PlainTextResponse:
    if not metrics_allowed(request):
        return PlainTextResponse("forbidden\n", status_code=403)
    return PlainTextResponse(generate_latest(), media_type=CONTENT_TYPE_LATEST)
