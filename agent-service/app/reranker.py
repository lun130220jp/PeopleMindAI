"""Local cross-encoder reranker: POST /internal/v1/rerank, called only by the Java backend.

* Authentication: ``Authorization: Service <RERANKER_API_SECRET>`` compared in constant time. The secret is
  independent of AGENT_SERVICE_SECRET (which the agent uses to call the backend), so neither direction can
  impersonate the other. A missing or short secret disables the endpoint (fail closed, 503).
* The model is loaded lazily on the first request from the pinned revision in the local Hugging Face cache
  (HF_HUB_OFFLINE=1 in Compose: no download at runtime).
* At most RERANKER_MAX_CANDIDATES passages per call, scored in one batched ``predict``; one inference at a time
  (CPU), a request that cannot start within the wait budget gets 503 so the backend keeps the RRF order.
* Query and passage text are never logged and validation errors never echo the input.
"""

from __future__ import annotations

import hmac
import logging
import math
import threading
import time
from typing import Annotated, Protocol

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from prometheus_client import Counter, Histogram
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app import observability
from app.config import Settings, get_settings

log = logging.getLogger("peoplemind.reranker")

MIN_SECRET_LENGTH = 32
MAX_QUERY_CHARS = 2000
MAX_PASSAGE_CHARS = 8000
SCHEME = "Service "

RERANK_SECONDS = Histogram(
    "reranker_inference_duration_seconds",
    "Cross-encoder inference time per request",
    buckets=(0.1, 0.25, 0.5, 1, 2, 4, 8, 15, 30, 60),
)
RERANK_REQUESTS = Counter("reranker_requests_total", "Rerank requests by outcome", ["outcome"])


class Scorer(Protocol):
    model_id: str

    def score(self, query: str, passages: list[str]) -> list[float]: ...


class CrossEncoderScorer:
    """sentence-transformers CrossEncoder on CPU, loaded on first use."""

    def __init__(
        self, model: str, revision: str, max_length: int = 512, threads: int = 2, batch_size: int = 8
    ):
        self.model_id = f"{model}@{revision[:12]}"
        self._model_name = model
        self._revision = revision
        self._max_length = max_length
        self._threads = threads
        self._batch_size = batch_size
        self._model = None
        self._load_lock = threading.Lock()

    def _load(self):
        with self._load_lock:
            if self._model is None:
                import torch
                from sentence_transformers import CrossEncoder

                torch.set_num_threads(self._threads)
                t0 = time.perf_counter()
                self._model = CrossEncoder(
                    self._model_name, revision=self._revision, device="cpu", max_length=self._max_length
                )
                log.info("reranker model loaded in %.1fs", time.perf_counter() - t0)
        return self._model

    def score(self, query: str, passages: list[str]) -> list[float]:
        model = self._load()
        scores = model.predict(
            [(query, p) for p in passages], batch_size=self._batch_size, show_progress_bar=False
        )
        return [float(s) for s in scores]


class Passage(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: str = Field(min_length=1, max_length=64)
    text: str = Field(min_length=1, max_length=MAX_PASSAGE_CHARS)


class RerankRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query: str = Field(min_length=1, max_length=MAX_QUERY_CHARS)
    passages: list[Passage] = Field(min_length=1)


class ScoredPassage(BaseModel):
    id: str
    score: float


class RerankResponse(BaseModel):
    model: str
    scores: list[ScoredPassage]


class RerankerState:
    """Holds the scorer and the single-inference gate (replaceable in tests)."""

    def __init__(self) -> None:
        self.scorer: Scorer | None = None
        self.gate = threading.Semaphore(1)
        # well below the backend's 30 s read timeout (review L4): a warm batch of 20 pairs takes < 1 s, so a
        # request that cannot start within 5 s is answered RERANKER_BUSY instead of computing for nobody
        self.wait_seconds = 5.0
        self._create_lock = threading.Lock()

    def get_scorer(self, settings: Settings) -> Scorer:
        with self._create_lock:  # preload thread and request threads must share one scorer (one model load)
            if self.scorer is None:
                self.scorer = CrossEncoderScorer(
                    settings.reranker_model, settings.reranker_revision, threads=settings.reranker_threads
                )
            return self.scorer


state = RerankerState()
router = APIRouter()


def preload(settings: Settings) -> threading.Thread | None:
    """Load (and warm) the cross-encoder in the background at startup (review L3), so the first chat request
    does not pay the 15-20 s cold load. Health stays UP meanwhile. The preload does not hold the inference gate
    (recheck N4): a request that arrives during the load takes the gate, then waits on the model's load lock
    and is scored as soon as the load ends (about 15 s, inside the backend's 30 s timeout) instead of being
    answered RERANKER_BUSY after 5 s. Failures are logged by class name only; the next request retries."""
    secret = settings.reranker_api_secret.get_secret_value() if settings.reranker_api_secret else ""
    if not settings.reranker_enabled or len(secret) < MIN_SECRET_LENGTH or state.scorer is not None:
        return None

    def run() -> None:
        try:
            t0 = time.perf_counter()
            state.get_scorer(settings).score("warm up", ["warm up"])
            log.info("reranker model loaded in %.1f s", time.perf_counter() - t0)
        except Exception as e:  # noqa: BLE001 - the first real request retries the load
            log.warning("reranker preload failed: %s", type(e).__name__)

    t = threading.Thread(target=run, name="reranker-preload", daemon=True)
    t.start()
    return t


def authenticate(authorization: str | None, settings: Settings) -> None:
    secret = settings.reranker_api_secret.get_secret_value() if settings.reranker_api_secret else ""
    if not settings.reranker_enabled or len(secret) < MIN_SECRET_LENGTH:
        RERANK_REQUESTS.labels("disabled").inc()
        raise HTTPException(status_code=503, detail={"errorCode": "RERANKER_DISABLED"})
    presented = (
        authorization[len(SCHEME) :].strip() if authorization and authorization.startswith(SCHEME) else ""
    )
    if not hmac.compare_digest(presented.encode(), secret.encode()):
        RERANK_REQUESTS.labels("unauthorized").inc()
        raise HTTPException(status_code=401, detail={"errorCode": "UNAUTHORIZED"})


MAX_BODY_BYTES = 512 * 1024


def too_large() -> HTTPException:
    RERANK_REQUESTS.labels("rejected").inc()
    return HTTPException(status_code=413, detail={"errorCode": "PAYLOAD_TOO_LARGE"})


async def read_capped(request: Request) -> bytes:
    """Reads the body but never more than MAX_BODY_BYTES into memory (review L5)."""
    declared = request.headers.get("content-length")
    if declared is not None and (not declared.isdigit() or int(declared) > MAX_BODY_BYTES):
        raise too_large()
    buf = bytearray()
    async for chunk in request.stream():
        buf.extend(chunk)
        if len(buf) > MAX_BODY_BYTES:
            raise too_large()
    return bytes(buf)


@router.post("/internal/v1/rerank", response_model=RerankResponse)
async def rerank(request: Request, settings: Annotated[Settings, Depends(get_settings)]) -> RerankResponse:
    # authenticate before the body is parsed, so unauthenticated callers learn nothing about the schema
    authenticate(request.headers.get("authorization"), settings)
    raw = await read_capped(request)
    try:
        body = RerankRequest.model_validate_json(raw)
    except ValidationError as e:
        RERANK_REQUESTS.labels("rejected").inc()
        fields = [".".join(str(p) for p in err.get("loc", ())) for err in e.errors()][:20]
        raise HTTPException(
            status_code=422, detail={"errorCode": "VALIDATION_FAILED", "fields": fields}
        ) from None
    if len(body.passages) > settings.reranker_max_candidates:
        RERANK_REQUESTS.labels("rejected").inc()
        raise HTTPException(status_code=422, detail={"errorCode": "TOO_MANY_PASSAGES"})
    ids = [p.id for p in body.passages]
    if len(set(ids)) != len(ids):
        RERANK_REQUESTS.labels("rejected").inc()
        raise HTTPException(status_code=422, detail={"errorCode": "DUPLICATE_PASSAGE_ID"})
    return await run_in_threadpool(_score, body, ids, settings)


def _score(body: RerankRequest, ids: list[str], settings: Settings) -> RerankResponse:
    with observability.operation_log(log, "reranker.score"):
        log.info("operation=reranker.score candidate_count=%d", len(ids))
        return _score_impl(body, ids, settings)


def _score_impl(body: RerankRequest, ids: list[str], settings: Settings) -> RerankResponse:
    if not state.gate.acquire(timeout=state.wait_seconds):
        RERANK_REQUESTS.labels("busy").inc()
        raise HTTPException(status_code=503, detail={"errorCode": "RERANKER_BUSY"})
    try:
        scorer = state.get_scorer(settings)
        t0 = time.perf_counter()
        scores = scorer.score(body.query, [p.text for p in body.passages])
        RERANK_SECONDS.observe(time.perf_counter() - t0)
    except Exception as e:  # noqa: BLE001 - never leak model errors (they may contain input text)
        RERANK_REQUESTS.labels("error").inc()
        log.warning("rerank failed: %s", type(e).__name__)
        raise HTTPException(status_code=503, detail={"errorCode": "RERANKER_UNAVAILABLE"}) from None
    finally:
        state.gate.release()
    if len(scores) != len(ids) or not all(math.isfinite(s) for s in scores):
        RERANK_REQUESTS.labels("error").inc()
        raise HTTPException(status_code=503, detail={"errorCode": "RERANKER_UNAVAILABLE"})
    RERANK_REQUESTS.labels("success").inc()
    return RerankResponse(
        model=scorer.model_id, scores=[ScoredPassage(id=i, score=s) for i, s in zip(ids, scores)]
    )
