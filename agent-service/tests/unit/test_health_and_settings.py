import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from app.config import Settings, get_settings
from app.main import app


def test_health_reports_up():
    r = TestClient(app).get("/health")
    assert r.status_code == 200
    assert r.json()["status"] == "UP"


def test_metrics_exposed_in_prometheus_format_on_loopback():
    r = TestClient(app, client=("127.0.0.1", 50000)).get("/metrics")
    assert r.status_code == 200
    assert "python_info" in r.text


def _required_secrets(monkeypatch):
    monkeypatch.setenv("AGENT_SERVICE_SECRET", "test-agent-secret")
    monkeypatch.setenv("AGENT_DB_PASSWORD", "test-db-password")


def test_metrics_denied_to_other_hosts_without_a_token(monkeypatch):
    _required_secrets(monkeypatch)
    monkeypatch.delenv("METRICS_SCRAPE_TOKEN", raising=False)
    get_settings.cache_clear()
    try:
        r = TestClient(app, client=("10.0.0.7", 50000)).get("/metrics")
        assert r.status_code == 403
        assert "python_info" not in r.text
    finally:
        get_settings.cache_clear()


def test_metrics_require_the_exact_bearer_token(monkeypatch):
    _required_secrets(monkeypatch)
    monkeypatch.setenv("METRICS_SCRAPE_TOKEN", "scrape-token-value")
    get_settings.cache_clear()
    try:
        c = TestClient(app, client=("10.0.0.7", 50000))
        assert c.get("/metrics", headers={"Authorization": "Bearer wrong"}).status_code == 403
        assert c.get("/metrics", headers={"Authorization": "Basic scrape-token-value"}).status_code == 403
        # a forged X-Forwarded-For never turns a remote caller into loopback
        assert c.get("/metrics", headers={"X-Forwarded-For": "127.0.0.1"}).status_code == 403
        ok = c.get("/metrics", headers={"Authorization": "Bearer scrape-token-value"})
        assert ok.status_code == 200 and "python_info" in ok.text
    finally:
        get_settings.cache_clear()


def test_settings_fail_closed_without_secrets(monkeypatch):
    monkeypatch.delenv("AGENT_SERVICE_SECRET", raising=False)
    monkeypatch.delenv("AGENT_DB_PASSWORD", raising=False)
    with pytest.raises(ValidationError):
        Settings()  # type: ignore[call-arg]


def test_settings_have_no_business_db_qdrant_or_openai_fields():
    forbidden = ("openai", "qdrant", "app_db", "business")
    names = " ".join(Settings.model_fields).lower()
    assert not any(f in names for f in forbidden)


def test_secret_not_leaked_in_repr(monkeypatch):
    monkeypatch.setenv("AGENT_SERVICE_SECRET", "s3cr3t-value")
    monkeypatch.setenv("AGENT_DB_PASSWORD", "db-pass-value")
    s = Settings()  # type: ignore[call-arg]
    assert "s3cr3t-value" not in repr(s) and "db-pass-value" not in repr(s)


def test_openapi_schema_is_not_exposed():
    from fastapi.testclient import TestClient

    from app.main import app

    assert TestClient(app).get("/openapi.json").status_code == 404


def test_conninfo_quotes_special_characters(monkeypatch):
    from psycopg.conninfo import conninfo_to_dict

    from app.config import Settings

    monkeypatch.setenv("AGENT_SERVICE_SECRET", "x" * 64)
    monkeypatch.setenv("AGENT_DB_PASSWORD", "p a'ss=word")
    info = conninfo_to_dict(Settings().checkpoint_conninfo())
    assert info["password"] == "p a'ss=word"
