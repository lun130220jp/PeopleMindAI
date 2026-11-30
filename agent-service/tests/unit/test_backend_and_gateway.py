import json
import pathlib
from uuid import uuid4

import httpx
import pytest
from pydantic import BaseModel, ConfigDict

from app.backend_client import BackendClient, BackendError, Lease, LeaseLost
from app.config import Settings
from app.model_gateway import ModelGateway, ModelUnavailable, StructuredOutputInvalid
from app.schemas import JobClaim

CONTRACTS = pathlib.Path(__file__).resolve().parents[3] / "contracts"
SECRET = "test-only-agent-service-secret-0123456789"


def settings(**kw) -> Settings:
    env = {
        "AGENT_SERVICE_SECRET": SECRET,
        "AGENT_DB_PASSWORD": "x",
        "BACKEND_INTERNAL_URL": "http://backend:8080",
    }
    return Settings(**{**env, **kw})


def claim_body(**over):
    body = json.loads((CONTRACTS / "examples" / "agent-job-claim.json").read_text())
    return {**body, **over}


def client(handler) -> BackendClient:
    return BackendClient(settings(), transport=httpx.MockTransport(handler))


LEASE = Lease(uuid4(), uuid4(), 2)


async def test_claim_sends_the_service_credential_and_parses_the_contract():
    seen = []

    def handler(req: httpx.Request):
        seen.append(req)
        return httpx.Response(200, json=claim_body())

    c = await client(handler).claim()
    assert isinstance(c, JobClaim) and c.executionVersion == 1 and "hr:read" in c.scopes
    assert seen[0].headers["Authorization"] == f"Service {SECRET}"
    assert seen[0].url.path == "/internal/v1/jobs/claim"
    assert c.delegationToken not in repr(c)


async def test_no_job_and_contract_drift():
    assert await client(lambda r: httpx.Response(204)).claim() is None
    with pytest.raises(ValueError):
        await client(lambda r: httpx.Response(200, json=claim_body(openaiApiKey="sk-x"))).claim()


async def test_409_means_lease_lost_and_error_codes_are_parsed():
    c = client(lambda r: httpx.Response(409, json={"errorCode": "LEASE_LOST"}))
    with pytest.raises(LeaseLost):
        await c.heartbeat(LEASE)
    c = client(
        lambda r: httpx.Response(
            422, json={"errorCode": "RESULT_VALIDATION_FAILED", "violations": [{"code": "FACT_MISMATCH"}]}
        )
    )
    with pytest.raises(BackendError) as e:
        await c.complete(LEASE, {"x": 1})
    assert (
        e.value.error_code == "RESULT_VALIDATION_FAILED" and e.value.violations[0]["code"] == "FACT_MISMATCH"
    )
    with pytest.raises(BackendError) as e:
        await client(lambda r: httpx.Response(502, text="<html>")).claim()
    assert e.value.error_code == "HTTP_502"


async def test_mutating_calls_are_fenced():
    bodies = []

    def handler(req: httpx.Request):
        bodies.append((req.url.path, json.loads(req.content)))
        return httpx.Response(200, json={"leaseUntil": "2026-11-24T10:03:00Z", "status": "FAILED"})

    c = client(handler)
    await c.heartbeat(LEASE)
    await c.fail(LEASE, "MODEL_UNAVAILABLE")
    for _, body in bodies:
        assert body["leaseToken"] == str(LEASE.lease_token) and body["executionVersion"] == 2
    assert bodies[1][1]["errorCode"] == "MODEL_UNAVAILABLE"


class Decision(BaseModel):
    model_config = ConfigDict(extra="forbid")
    intent: str


def gateway(responses):
    calls = []

    def handler(req: httpx.Request):
        calls.append(json.loads(req.content))
        status, body = responses.pop(0)
        return httpx.Response(status, json=body)

    return ModelGateway(client(handler)), calls


async def test_gateway_returns_validated_output():
    gw, calls = gateway([(200, {"output": {"intent": "LEAVE_BALANCE"}, "modelId": "m"})])
    out = await gw.structured(
        LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={"type": "object"}, model=Decision
    )
    assert out.intent == "LEAVE_BALANCE"
    assert calls[0]["purpose"] == "INTENT_ROUTING" and calls[0]["responseSchema"] == {"type": "object"}
    assert calls[0]["jobId"] == str(LEASE.job_id)


async def test_gateway_repairs_once_then_fails_closed():
    gw, calls = gateway(
        [(422, {"errorCode": "STRUCTURED_OUTPUT_INVALID"}), (200, {"output": {"intent": "X"}})]
    )
    assert (
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)
    ).intent == "X"
    assert [c["purpose"] for c in calls] == ["INTENT_ROUTING", "STRUCTURED_REPAIR"]

    gw, calls = gateway(
        [(422, {"errorCode": "STRUCTURED_OUTPUT_INVALID"}), (422, {"errorCode": "STRUCTURED_OUTPUT_INVALID"})]
    )
    with pytest.raises(StructuredOutputInvalid):
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)
    assert len(calls) == 2

    # schema-valid for the gateway, but with a field the local model forbids
    gw, calls = gateway(
        [
            (200, {"output": {"intent": "X", "approve": True}}),
            (200, {"output": {"intent": "X", "approve": True}}),
        ]
    )
    with pytest.raises(StructuredOutputInvalid):
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)


async def test_gateway_maps_model_unavailable_and_passes_budget_errors():
    gw, _ = gateway([(503, {"errorCode": "MODEL_UNAVAILABLE"})])
    with pytest.raises(ModelUnavailable):
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)
    gw, _ = gateway([(429, {"errorCode": "MODEL_CALL_LIMIT_EXCEEDED"})])
    with pytest.raises(BackendError) as e:
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)
    assert e.value.error_code == "MODEL_CALL_LIMIT_EXCEEDED"
    gw, _ = gateway([(409, {"errorCode": "LEASE_LOST"})])
    with pytest.raises(LeaseLost):
        await gw.structured(LEASE, purpose="INTENT_ROUTING", system="s", user="u", schema={}, model=Decision)
