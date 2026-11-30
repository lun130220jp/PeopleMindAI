"""Audit AUD-E4: explicit MCP timeout tests and checkpoint state isolation between agent threads.

The reranker timeout is a backend concern (Spring calls the reranker with RERANKER_TIMEOUT_SECONDS) and is covered by
``HttpRerankerTest.httpErrorsAndTimeoutsBecomeRerankerUnavailable``; the agent side only refuses to queue
(``test_busy_reranker_answers_503_instead_of_queueing_forever``).
"""

import asyncio
import time

import pytest
from langchain_mcp_adapters.interceptors import MCPToolCallRequest
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command

from app.graphs.hr_graph import initial_state
from app.mcp_client import DelegationToken, McpUnavailable, build_client, load_tools, retry_reads_once
from tests.unit.fakes import FakeGateway
from tests.unit.test_hr_leave_graph import APP, TODAY, FakeBackend, confirm, ext, graph


async def test_a_hanging_mcp_tool_call_times_out_and_a_read_is_retried_once():
    calls = []

    async def hangs(request):
        calls.append(request.name)
        await asyncio.sleep(30)

    intercept = retry_reads_once(0.1)
    t0 = time.monotonic()
    with pytest.raises(McpUnavailable):
        await intercept(MCPToolCallRequest(name="get_leave_balance", args={}, server_name="p"), hangs)
    assert calls == ["get_leave_balance", "get_leave_balance"]
    assert time.monotonic() - t0 < 2.0  # two attempts of 0.1 s, never the 30 s the server would take

    calls.clear()
    with pytest.raises(McpUnavailable):  # the write tool is not retried after a timeout either
        await intercept(MCPToolCallRequest(name="prepare_leave_draft", args={}, server_name="p"), hangs)
    assert calls == ["prepare_leave_draft"]


async def test_an_mcp_server_that_never_answers_makes_tools_list_fail_closed_within_the_timeout():
    """A real TCP server that accepts the connection and never responds (no fake MCP client)."""
    accepted = []

    async def silent(reader, writer):
        accepted.append(True)
        try:
            await reader.read()  # hold the connection open without ever writing a response
        finally:
            writer.close()

    server = await asyncio.start_server(silent, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    try:
        client = build_client(f"http://127.0.0.1:{port}/internal/mcp", DelegationToken("t"), 0.5)
        t0 = time.monotonic()
        with pytest.raises(McpUnavailable):
            await asyncio.wait_for(load_tools(client, 0.5), timeout=15)
        assert accepted, "the client never reached the server"
        assert time.monotonic() - t0 < 5.0
    finally:
        server.close()
        await server.wait_closed()


async def _pause(saver, thread_id, message):
    g, _ = graph(FakeGateway(APP, ext()), saver=saver, message=message, backend=FakeBackend())
    config = {"recursion_limit": 30, "configurable": {"thread_id": thread_id}}
    state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=config)
    (intr,) = state["__interrupt__"]
    assert intr.value["waitFor"] == "USER_CONFIRMATION"
    return g, config


async def test_checkpoint_state_is_isolated_per_thread_id():
    """Two jobs share one checkpointer (as in the worker); their threads never see each other's state."""
    saver = InMemorySaver()
    g_a, cfg_a = await _pause(saver, "job-a", "2026-11-30 至 2026-12-02")
    g_b, cfg_b = await _pause(saver, "job-b", "2026-12-07 至 2026-12-08")

    before_b = (await g_b.aget_state(cfg_b)).values
    state = await g_a.ainvoke(Command(resume=confirm()), config=cfg_a)
    (intr,) = state["__interrupt__"]
    assert intr.value["waitFor"] == "MANAGER_APPROVAL"

    # job-b is still waiting for its own confirmation with unchanged state
    snap_b = await g_b.aget_state(cfg_b)
    assert snap_b.values == before_b
    assert [i.value["waitFor"] for t in snap_b.tasks for i in t.interrupts] == ["USER_CONFIRMATION"]

    # deleting one thread (worker purge / completion) leaves the other one intact
    await saver.adelete_thread("job-a")
    assert (await g_a.aget_state(cfg_a)).values == {}
    assert (await g_b.aget_state(cfg_b)).values == before_b

    # an unknown thread starts empty: no state leaks in from other jobs
    assert (await g_b.aget_state({"configurable": {"thread_id": "job-c"}})).values == {}
