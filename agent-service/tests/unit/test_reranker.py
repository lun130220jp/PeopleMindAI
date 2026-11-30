"""Reranker endpoint: authentication, validation, batching, ordering contract and failure handling.

The cross-encoder is replaced by a labelled TEST-ONLY scorer here (the local venv has no torch); the real model
is exercised by tests/live/test_reranker_live.py inside the agent-service image and by scripts/benchmark.sh.
"""

import threading

import pytest
from fastapi.testclient import TestClient

from app import reranker
from app.config import get_settings
from app.main import app

SECRET = "k" * 64


class FakeScorer:
    """TEST-ONLY: score = number of query words contained in the passage; records batch sizes."""

    model_id = "test-fake-scorer"

    def __init__(self):
        self.batches: list[int] = []
        self.fail = False

    def score(self, query, passages):
        if self.fail:
            raise RuntimeError("model crashed while reading " + query)
        self.batches.append(len(passages))
        words = query.lower().split()
        return [float(sum(w in p.lower() for w in words)) for p in passages]


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("AGENT_SERVICE_SECRET", "a" * 64)
    monkeypatch.setenv("AGENT_DB_PASSWORD", "x")
    monkeypatch.setenv("RERANKER_API_SECRET", SECRET)
    get_settings.cache_clear()
    scorer = FakeScorer()
    reranker.state.scorer = scorer
    reranker.state.gate = threading.Semaphore(1)
    reranker.state.wait_seconds = 5.0
    c = TestClient(app)
    c.scorer = scorer
    yield c
    reranker.state.scorer = None
    get_settings.cache_clear()


def body(n=3):
    texts = ["annual leave 15 days", "printer service visit", "annual leave carry over"]
    return {"query": "annual leave", "passages": [{"id": f"c{i}", "text": texts[i % 3]} for i in range(n)]}


AUTH = {"Authorization": f"Service {SECRET}"}


def test_scores_are_returned_in_input_order_with_ids(client):
    r = client.post("/internal/v1/rerank", json=body(), headers=AUTH)
    assert r.status_code == 200
    data = r.json()
    assert [s["id"] for s in data["scores"]] == ["c0", "c1", "c2"]
    assert [s["score"] for s in data["scores"]] == [2.0, 0.0, 2.0]
    assert data["model"] == "test-fake-scorer"


def test_twenty_candidates_are_scored_in_one_batch_and_more_are_rejected(client):
    assert client.post("/internal/v1/rerank", json=body(20), headers=AUTH).status_code == 200
    assert client.scorer.batches == [20]
    r = client.post("/internal/v1/rerank", json=body(21), headers=AUTH)
    assert r.status_code == 422 and r.json()["detail"]["errorCode"] == "TOO_MANY_PASSAGES"


def test_missing_or_wrong_credential_is_rejected_before_parsing(client):
    assert client.post("/internal/v1/rerank", json=body()).status_code == 401
    assert (
        client.post(
            "/internal/v1/rerank", json=body(), headers={"Authorization": "Service " + "x" * 64}
        ).status_code
        == 401
    )
    assert (
        client.post(
            "/internal/v1/rerank", json=body(), headers={"Authorization": "Bearer " + SECRET}
        ).status_code
        == 401
    )
    # an unauthenticated malformed body still gets 401, never a schema error
    assert (
        client.post(
            "/internal/v1/rerank", content=b"{not json", headers={"Content-Type": "application/json"}
        ).status_code
        == 401
    )
    assert client.scorer.batches == []


def test_short_or_missing_secret_disables_the_endpoint(client, monkeypatch):
    monkeypatch.setenv("RERANKER_API_SECRET", "short")
    get_settings.cache_clear()
    r = client.post("/internal/v1/rerank", json=body(), headers={"Authorization": "Service short"})
    assert r.status_code == 503 and r.json()["detail"]["errorCode"] == "RERANKER_DISABLED"
    monkeypatch.delenv("RERANKER_API_SECRET")
    get_settings.cache_clear()
    assert client.post("/internal/v1/rerank", json=body(), headers=AUTH).status_code == 503


def test_validation_errors_do_not_echo_the_input(client):
    secret_text = "CONFIDENTIAL-SALARY-123"
    bad = {"query": secret_text, "passages": [{"id": "c1", "text": secret_text, "extra": 1}]}
    r = client.post("/internal/v1/rerank", json=bad, headers=AUTH)
    assert r.status_code == 422
    assert secret_text not in r.text
    assert (
        client.post("/internal/v1/rerank", json={"query": "", "passages": []}, headers=AUTH).status_code
        == 422
    )
    dup = {"query": "q", "passages": [{"id": "a", "text": "x"}, {"id": "a", "text": "y"}]}
    assert (
        client.post("/internal/v1/rerank", json=dup, headers=AUTH).json()["detail"]["errorCode"]
        == "DUPLICATE_PASSAGE_ID"
    )


def test_model_failure_is_a_503_without_input_text(client, caplog):
    client.scorer.fail = True
    r = client.post(
        "/internal/v1/rerank",
        json={"query": "SECRET-QUERY-TEXT", "passages": [{"id": "a", "text": "t"}]},
        headers=AUTH,
    )
    assert r.status_code == 503 and r.json()["detail"]["errorCode"] == "RERANKER_UNAVAILABLE"
    assert "SECRET-QUERY-TEXT" not in r.text
    assert "SECRET-QUERY-TEXT" not in caplog.text


def test_busy_reranker_answers_503_instead_of_queueing_forever(client):
    reranker.state.wait_seconds = 0.05
    assert reranker.state.gate.acquire()
    try:
        r = client.post("/internal/v1/rerank", json=body(), headers=AUTH)
        assert r.status_code == 503 and r.json()["detail"]["errorCode"] == "RERANKER_BUSY"
    finally:
        reranker.state.gate.release()


def test_oversized_body_is_rejected(client):
    huge = {"query": "q", "passages": [{"id": "a", "text": "x" * 600_000}]}
    assert client.post("/internal/v1/rerank", json=huge, headers=AUTH).status_code == 413


def test_non_finite_scores_are_rejected(client):
    client.scorer.score = lambda q, ps: [float("nan")] * len(ps)
    assert client.post("/internal/v1/rerank", json=body(), headers=AUTH).status_code == 503


def test_declared_oversized_body_is_rejected_before_reading(client):
    r = client.post(
        "/internal/v1/rerank", content=b"{}", headers={**AUTH, "Content-Length": str(10 * 1024 * 1024)}
    )
    assert r.status_code == 413


def test_preload_warms_the_scorer_once_and_only_when_enabled(client, monkeypatch):
    loaded = []

    class Recording(FakeScorer):
        def score(self, query, passages):
            loaded.append(query)
            return super().score(query, passages)

    reranker.state.scorer = None
    monkeypatch.setattr(
        reranker.RerankerState,
        "get_scorer",
        lambda self, s: self.scorer or setattr(self, "scorer", Recording()) or self.scorer,
    )
    t = reranker.preload(get_settings())
    assert t is not None
    t.join(5)
    assert loaded == ["warm up"]
    assert reranker.preload(get_settings()) is None  # already loaded
    monkeypatch.setenv("RERANKER_API_SECRET", "short")
    get_settings.cache_clear()
    reranker.state.scorer = None
    assert reranker.preload(get_settings()) is None  # disabled without a valid secret


def test_preload_does_not_hold_the_inference_gate(client, monkeypatch):
    """Recheck N4: during the startup load the gate stays free, so a request waits for the model load (shared
    scorer) instead of being answered RERANKER_BUSY after wait_seconds."""
    loading, release = threading.Event(), threading.Event()

    class SlowLoad(FakeScorer):
        def score(self, query, passages):
            if query == "warm up":
                loading.set()
                release.wait(5)
            return super().score(query, passages)

    slow = SlowLoad()
    reranker.state.scorer = None
    monkeypatch.setattr(reranker.RerankerState, "get_scorer", lambda self, s: slow)
    t = reranker.preload(get_settings())
    assert t is not None and loading.wait(5)
    try:
        assert reranker.state.gate.acquire(blocking=False)  # free while the model is loading
        reranker.state.gate.release()
    finally:
        release.set()
        t.join(5)
