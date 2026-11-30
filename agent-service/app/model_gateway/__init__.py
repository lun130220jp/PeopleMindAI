"""Structured model access through the Spring Model Gateway.

The worker has no model endpoint or key of its own: every call goes to POST /internal/v1/model/generate, which
routes CONFIDENTIAL agent prompts to the local model only, enforces the per-run model-call budget, validates the
output against the requested JSON schema and records ai_invocations. Here the output is validated a second time
against the pydantic model (extra fields forbidden). One repair attempt is made; then the run fails with
STRUCTURED_OUTPUT_INVALID, so invalid JSON never reaches the business API.
"""

from __future__ import annotations

import logging
from typing import TypeVar

from pydantic import BaseModel, ValidationError

from app import observability
from app.backend_client import BackendClient, BackendError, Lease

log = logging.getLogger("peoplemind.model")
M = TypeVar("M", bound=BaseModel)

REPAIR_SUFFIX = (
    "\n\nYour previous answer did not match the required JSON schema. Answer again with ONLY one JSON object "
    "that matches the schema exactly: no extra keys, no comments, no text outside the JSON."
)


class StructuredOutputInvalid(Exception):
    error_code = "STRUCTURED_OUTPUT_INVALID"


class ModelUnavailable(Exception):
    error_code = "MODEL_UNAVAILABLE"


class ModelGateway:
    def __init__(self, backend: BackendClient):
        self._backend = backend

    async def structured(
        self,
        lease: Lease,
        *,
        purpose: str,
        system: str,
        user: str,
        schema: dict,
        model: type[M],
        max_output_tokens: int = 256,
    ) -> M:
        with observability.operation_log(log, "agent.model"):
            return await self._structured(
                lease,
                purpose=purpose,
                system=system,
                user=user,
                schema=schema,
                model=model,
                max_output_tokens=max_output_tokens,
            )

    async def _structured(
        self,
        lease: Lease,
        *,
        purpose: str,
        system: str,
        user: str,
        schema: dict,
        model: type[M],
        max_output_tokens: int = 256,
    ) -> M:
        attempts = ((purpose, system), ("STRUCTURED_REPAIR", system + REPAIR_SUFFIX))
        for i, (p, sys_prompt) in enumerate(attempts):
            safe_purpose = (
                p
                if p
                in {
                    "INTENT_ROUTING",
                    "PARAMETER_EXTRACTION",
                    "STRUCTURED_REPAIR",
                    "REPORT_WRITING",
                    "TOOL_SELECTION",
                }
                else "UNKNOWN"
            )
            log.info(
                "operation=agent.model purpose=%s attempt=%d max_output_tokens=%d",
                safe_purpose,
                i + 1,
                max_output_tokens,
            )
            try:
                resp = await self._backend.generate(
                    lease,
                    purpose=p,
                    system=sys_prompt,
                    user=user,
                    response_schema=schema,
                    max_output_tokens=max_output_tokens,
                )
            except BackendError as e:
                if e.error_code == "STRUCTURED_OUTPUT_INVALID" and i == 0:
                    log.info("model output rejected by the gateway schema check; one repair attempt")
                    continue
                if e.error_code == "STRUCTURED_OUTPUT_INVALID":
                    raise StructuredOutputInvalid() from None
                if e.error_code == "MODEL_UNAVAILABLE":
                    raise ModelUnavailable() from None
                raise
            try:
                return model.model_validate(resp["output"])
            except (ValidationError, KeyError, TypeError):
                # schema-valid for the gateway but not for the stricter local model: same treatment
                if i == 0:
                    log.info("model output failed local validation; one repair attempt")
                    continue
                raise StructuredOutputInvalid() from None
        raise StructuredOutputInvalid()
