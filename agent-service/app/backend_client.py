"""HTTP client of the Spring internal API. The only way the worker reaches business data or a model.

* ``Authorization: Service <AGENT_SERVICE_SECRET>`` on /internal/v1/** (job lease + model gateway).
* Every mutating call is fenced by (leaseToken, executionVersion); 409 -> :class:`LeaseLost`, and the worker
  must stop the run immediately (another execution owns the job now).
* Response bodies are never logged (they may contain HR data); only status codes and error codes are.
"""

from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from typing import Any
from uuid import UUID

import httpx

from app import observability
from app.config import Settings
from app.schemas import JobClaim

log = logging.getLogger("peoplemind.backend")


class BackendError(Exception):
    """A non-2xx answer of the internal API; ``error_code`` is the stable RFC 9457 errorCode."""

    def __init__(self, status: int, error_code: str, violations: list[dict] | None = None):
        super().__init__(f"{status} {error_code}")
        self.status = status
        self.error_code = error_code
        self.violations = violations or []


class LeaseLost(BackendError):
    """409: the lease expired, the job was cancelled, or a newer execution took over (fencing)."""


@dataclass(frozen=True)
class Lease:
    job_id: UUID
    lease_token: UUID
    execution_version: int

    def body(self) -> dict[str, Any]:
        return {"leaseToken": str(self.lease_token), "executionVersion": self.execution_version}


def _error(resp: httpx.Response) -> BackendError:
    code, violations = "HTTP_" + str(resp.status_code), []
    try:
        body = resp.json()
        code = str(body.get("errorCode") or code)
        violations = body.get("violations") or []
    except ValueError:
        pass
    cls = LeaseLost if resp.status_code == 409 else BackendError
    return cls(resp.status_code, code, violations)


FINALIZE_ATTEMPTS = 3
FINALIZE_RETRY_SECONDS = 1.0


class BackendClient:
    def __init__(self, settings: Settings, transport: httpx.AsyncBaseTransport | None = None):
        self._settings = settings
        self._http = httpx.AsyncClient(
            base_url=settings.backend_internal_url.rstrip("/"),
            headers={"Authorization": f"Service {settings.agent_service_secret.get_secret_value()}"},
            timeout=settings.backend_timeout_seconds,
            transport=transport,
            follow_redirects=False,
            # W3C traceparent on every internal API call: Spring continues the job's trace
            event_hooks={"request": [observability.inject_hook]},
        )

    async def aclose(self) -> None:
        await self._http.aclose()

    async def _post(
        self, path: str, body: dict | None = None, timeout: float | None = None
    ) -> httpx.Response:
        resp = await self._http.post(
            path, json=body or {}, timeout=timeout or self._settings.backend_timeout_seconds
        )
        if resp.status_code >= 400:
            raise _error(resp)
        return resp

    async def claim(self) -> JobClaim | None:
        resp = await self._post("/internal/v1/jobs/claim")
        if resp.status_code == 204:
            return None
        return JobClaim.model_validate(resp.json())

    async def heartbeat(self, lease: Lease) -> str:
        resp = await self._post(f"/internal/v1/jobs/{lease.job_id}/heartbeat", lease.body())
        return resp.json()["leaseUntil"]

    async def refresh_token(self, lease: Lease) -> tuple[str, str]:
        resp = await self._post(f"/internal/v1/jobs/{lease.job_id}/delegation-token", lease.body())
        data = resp.json()
        return data["delegationToken"], data["delegationTokenExpiresAt"]

    async def complete(self, lease: Lease, result: dict) -> dict:
        resp = await self._post(
            f"/internal/v1/jobs/{lease.job_id}/complete", {**lease.body(), "result": result}
        )
        return resp.json()

    async def suspend(self, lease: Lease, *, wait_for: str, resource_id: str, result: dict) -> dict:
        """POST /suspend (ADR-017): the graph reached a HITL interrupt. Spring verifies the WAITING_* result
        against the locked draft / leave request and parks the job (or re-queues it at once if the human has
        already decided). Returns {jobId, status}."""
        body = {**lease.body(), "waitFor": wait_for, "resourceId": resource_id, "result": result}
        resp = await self._post(f"/internal/v1/jobs/{lease.job_id}/suspend", body)
        return resp.json()

    async def finalize_leave(
        self, lease: Lease, *, draft_id: str, approval_id: str, idempotency_key: str
    ) -> dict:
        """SUBMIT_LEAVE controlled action (never an MCP tool): only valid for the confirmation Spring recorded
        for this job; a repeat replays (the days are reserved exactly once). A 409 other than LEASE_LOST is a
        business conflict (stale / mismatched confirmation), not a lost lease."""
        body = {
            **lease.body(),
            "draftId": draft_id,
            "approvalId": approval_id,
            "idempotencyKey": idempotency_key,
        }
        for attempt in range(FINALIZE_ATTEMPTS):
            try:
                resp = await self._post(f"/internal/v1/jobs/{lease.job_id}/finalize/leave", body)
                return resp.json()
            except LeaseLost as e:
                if e.error_code in ("LEASE_LOST", "HTTP_409"):
                    raise
                raise BackendError(e.status, e.error_code, e.violations) from None
            except (BackendError, httpx.TransportError) as e:
                # a 5xx or a lost response is retried: finalize is idempotent (the same confirmation replays and
                # never reserves twice), so a transient error must not fail a confirmed application
                transient = isinstance(e, httpx.TransportError) or e.status >= 500
                if not transient or attempt == FINALIZE_ATTEMPTS - 1:
                    raise
                log.warning(
                    "finalize retry job_id=%s attempt=%d type=%s", lease.job_id, attempt + 1, type(e).__name__
                )
                await asyncio.sleep(FINALIZE_RETRY_SECONDS * (attempt + 1))
        raise AssertionError("unreachable")

    async def finalize_report(
        self, lease: Lease, *, report_id: str, approval_id: str, idempotency_key: str
    ) -> dict:
        """FINALIZE_REPORT controlled action (never an MCP tool): publishes the report version an independent HR
        Manager APPROVED (Spring checks the recorded decision and the key it derived from it); a repeat replays
        (published exactly once). Transient failures are retried like finalize_leave."""
        body = {
            **lease.body(),
            "reportId": report_id,
            "approvalId": approval_id,
            "idempotencyKey": idempotency_key,
        }
        for attempt in range(FINALIZE_ATTEMPTS):
            try:
                resp = await self._post(f"/internal/v1/jobs/{lease.job_id}/finalize/report", body)
                return resp.json()
            except LeaseLost as e:
                if e.error_code in ("LEASE_LOST", "HTTP_409"):
                    raise
                raise BackendError(e.status, e.error_code, e.violations) from None
            except (BackendError, httpx.TransportError) as e:
                transient = isinstance(e, httpx.TransportError) or e.status >= 500
                if not transient or attempt == FINALIZE_ATTEMPTS - 1:
                    raise
                log.warning(
                    "finalize retry job_id=%s attempt=%d type=%s", lease.job_id, attempt + 1, type(e).__name__
                )
                await asyncio.sleep(FINALIZE_RETRY_SECONDS * (attempt + 1))
        raise AssertionError("unreachable")

    async def fail(self, lease: Lease, error_code: str) -> dict:
        resp = await self._post(
            f"/internal/v1/jobs/{lease.job_id}/fail", {**lease.body(), "errorCode": error_code}
        )
        return resp.json()

    async def generate(
        self,
        lease: Lease,
        *,
        purpose: str,
        system: str,
        user: str,
        response_schema: dict,
        max_output_tokens: int = 256,
    ) -> dict:
        """POST /internal/v1/model/generate -> {output (schema-valid JSON), modelId, provider, tokens, durationMs}."""
        body = {
            "jobId": str(lease.job_id),
            **lease.body(),
            "purpose": purpose,
            "system": system,
            "user": user,
            "responseSchema": response_schema,
            "maxOutputTokens": max_output_tokens,
        }
        resp = await self._post(
            "/internal/v1/model/generate", body, timeout=self._settings.model_timeout_seconds
        )
        return resp.json()
