"""Agent worker settings. The worker deliberately has NO business-DB, Qdrant or OpenAI settings."""

from functools import lru_cache

from psycopg.conninfo import make_conninfo
from pydantic import Field, SecretStr, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=None, extra="ignore")

    backend_internal_url: str = Field(default="http://backend:8080", alias="BACKEND_INTERNAL_URL")
    agent_service_secret: SecretStr = Field(alias="AGENT_SERVICE_SECRET")
    # checkpoint store only (dedicated agent database / role)
    agent_db_host: str = Field(default="postgres", alias="DB_HOST")
    agent_db_port: int = Field(default=5432, alias="DB_PORT")
    agent_db_name: str = Field(default="app", alias="AGENT_DB_NAME")
    agent_db_user: str = Field(default="app", alias="AGENT_DB_USER")
    agent_db_password: SecretStr = Field(alias="AGENT_DB_PASSWORD")
    reranker_enabled: bool = Field(default=True, alias="RERANKER_ENABLED")
    reranker_model: str = Field(default="cross-encoder/mmarco-mMiniLMv2-L12-H384-v1", alias="RERANKER_MODEL")
    reranker_revision: str = Field(
        default="1427fd652930e4ba29e8149678df786c240d8825", alias="RERANKER_REVISION"
    )
    reranker_max_candidates: int = Field(default=20, alias="RERANKER_MAX_CANDIDATES")
    # backend -> agent credential for /internal/v1/rerank (independent of AGENT_SERVICE_SECRET)
    reranker_api_secret: SecretStr | None = Field(default=None, alias="RERANKER_API_SECRET")
    reranker_threads: int = Field(default=2, alias="RERANKER_THREADS")
    # bearer token Prometheus sends to /metrics (audit AUD-B1); unset: loopback only (fail closed)
    metrics_scrape_token: SecretStr | None = Field(default=None, alias="METRICS_SCRAPE_TOKEN")
    # agent worker (python -m app.worker); the lease itself is owned by Spring (JOB_LEASE_SECONDS)
    job_poll_interval_ms: int = Field(default=2000, ge=200, le=60000, alias="JOB_POLL_INTERVAL_MS")
    job_heartbeat_seconds: int = Field(default=30, ge=5, le=120, alias="JOB_HEARTBEAT_SECONDS")
    agent_hr_max_run_seconds: int = Field(default=600, ge=30, le=3600, alias="AGENT_HR_MAX_RUN_SECONDS")
    # a report run makes up to two REPORT_WRITING calls of up to 1024 tokens on a CPU model
    agent_report_max_run_seconds: int = Field(
        default=900, ge=30, le=3600, alias="AGENT_REPORT_MAX_RUN_SECONDS"
    )
    mcp_call_timeout_seconds: float = Field(default=20.0, gt=0, le=120, alias="MCP_CALL_TIMEOUT_SECONDS")
    backend_timeout_seconds: float = Field(default=30.0, gt=0, le=300, alias="BACKEND_TIMEOUT_SECONDS")
    # one model call on CPU can take a while (qwen3:4b); Spring enforces its own per-call model timeout
    model_timeout_seconds: float = Field(default=180.0, gt=0, le=900, alias="MODEL_TIMEOUT_SECONDS")
    checkpoint_enabled: bool = Field(default=True, alias="AGENT_CHECKPOINT_ENABLED")
    # completed checkpoints are kept for 7 days, then purged by the worker (startup + hourly)
    checkpoint_retention_days: int = Field(default=7, ge=1, le=90, alias="CHECKPOINT_RETENTION_DAYS")
    # a thread paused at a HITL interrupt outlives the 7-day confirmation window and the 7-day approval TTL
    checkpoint_waiting_retention_days: int = Field(
        default=21, ge=15, le=180, alias="CHECKPOINT_WAITING_RETENTION_DAYS"
    )
    checkpoint_purge_interval_seconds: int = Field(
        default=3600, ge=60, le=86400, alias="CHECKPOINT_PURGE_INTERVAL_SECONDS"
    )

    @model_validator(mode="after")
    def _waiting_threads_outlive_finished_ones(self) -> "Settings":
        if self.checkpoint_waiting_retention_days < self.checkpoint_retention_days:
            raise ValueError("CHECKPOINT_WAITING_RETENTION_DAYS must be >= CHECKPOINT_RETENTION_DAYS")
        return self

    def checkpoint_conninfo(self) -> str:
        # make_conninfo quotes values correctly; never log the returned string (contains the password).
        return make_conninfo(
            host=self.agent_db_host,
            port=self.agent_db_port,
            dbname=self.agent_db_name,
            user=self.agent_db_user,
            password=self.agent_db_password.get_secret_value(),
        )


@lru_cache
def get_settings() -> Settings:
    return Settings()  # type: ignore[call-arg]
