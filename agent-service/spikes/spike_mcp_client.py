"""M0 spike 3: Python LangChain MCP client -> Spring AI STATELESS MCP server with delegation JWT.

Run (backend started with SPRING_PROFILES_ACTIVE=spike):
    uv run python spikes/spike_mcp_client.py
Prints real results; exits non-zero on any failed expectation.
"""

import asyncio
import json
import os
import sys

import httpx
from langchain_mcp_adapters.client import MultiServerMCPClient

BACKEND = os.environ.get("BACKEND_URL", "http://localhost:8080")
TENANT = "11111111-1111-1111-1111-111111111111"
ACTOR = "22222222-2222-2222-2222-222222222222"


def issue_token() -> str:
    r = httpx.post(
        f"{BACKEND}/internal/v1/jobs/spike-delegation-token",
        headers={"Authorization": f"Service {os.environ['AGENT_SERVICE_SECRET']}"},
        json={"tenant_id": TENANT, "actor_id": ACTOR},
        timeout=10,
    )
    r.raise_for_status()
    return r.json()["token"]


def client(token: str | None) -> MultiServerMCPClient:
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    return MultiServerMCPClient(
        {"peoplemind": {"transport": "streamable_http", "url": f"{BACKEND}/internal/mcp", "headers": headers}}
    )


async def main() -> int:
    failures = 0
    token = issue_token()
    tools = await client(token).get_tools()
    names = [t.name for t in tools]
    print("tools/list ->", names)
    whoami = next(t for t in tools if t.name == "spike_whoami")
    raw = await whoami.ainvoke({"note": "from-python", "tenantId": "99999999-9999-9999-9999-999999999999"})
    print("tools/call raw ->", raw)
    text = raw[0]["text"] if isinstance(raw, list) else raw
    result = json.loads(text)
    if result["tenant_id"] != TENANT or result["actor_id"] != ACTOR:
        print("FAIL: identity not taken from delegation token")
        failures += 1
    else:
        print("PASS: identity comes from token; spoofed argument tenantId ignored")

    for label, tok in (("no token", None), ("tampered token", token[:-2] + "xx")):
        try:
            await client(tok).get_tools()
            print(f"FAIL: {label} was accepted")
            failures += 1
        except Exception as e:  # noqa: BLE001 - spike: report whatever the client raises
            msg = str(e)
            print(f"PASS: {label} rejected -> {type(e).__name__}: {msg[:160]}")
    return failures


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
