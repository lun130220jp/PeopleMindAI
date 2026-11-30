"""Audit AUD-E2: pause / resume and thread isolation with the real PostgreSQL checkpointer.

Run with a throwaway database, e.g. ``CHECKPOINT_TEST_DSN=postgresql://u:p@127.0.0.1:55432/cp uv run pytest -m
integration`` (CI starts a postgres service for this). Skipped when CHECKPOINT_TEST_DSN is not set.
"""

import os
import uuid

import pytest
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from langgraph.types import Command

from app.graphs.hr_graph import initial_state
from tests.unit.fakes import FakeGateway
from tests.unit.test_hr_leave_graph import APP, TODAY, FakeBackend, confirm, decided, ext, graph

DSN = os.environ.get("CHECKPOINT_TEST_DSN")
pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(not DSN, reason="CHECKPOINT_TEST_DSN not set (needs a PostgreSQL database)"),
]


def config(thread_id):
    return {"recursion_limit": 30, "configurable": {"thread_id": thread_id}}


def strings(value):
    """Every string inside a (nested) state value."""
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for v in value.values():
            yield from strings(v)
    elif isinstance(value, list | tuple):
        for v in value:
            yield from strings(v)


async def persisted_count(saver, thread: str, marker: str) -> int:
    """Rows of the thread in ALL checkpoint tables whose content contains the marker: the JSONB checkpoint and the
    msgpack bytea of channel blobs and pending writes."""
    async with saver.conn.cursor() as cur:
        await cur.execute(
            """
            SELECT (SELECT count(*) FROM checkpoints WHERE thread_id = %(t)s
                     AND position(%(m)s in checkpoint::text) > 0)
                 + (SELECT count(*) FROM checkpoint_blobs WHERE thread_id = %(t)s
                     AND position(convert_to(%(m)s, 'UTF8') in blob) > 0)
                 + (SELECT count(*) FROM checkpoint_writes WHERE thread_id = %(t)s
                     AND position(convert_to(%(m)s, 'UTF8') in blob) > 0) AS n
            """,
            {"t": thread, "m": marker},
        )
        return (await cur.fetchone())["n"]


async def test_a_paused_leave_run_resumes_from_postgres_after_a_worker_restart():
    thread = f"job-{uuid.uuid4()}"
    backend = FakeBackend()
    # worker 1: runs until the user-confirmation interrupt, then "crashes" (connection closed)
    async with AsyncPostgresSaver.from_conn_string(DSN) as saver:
        await saver.setup()
        g, _ = graph(
            FakeGateway(APP, ext()),
            saver=saver,
            message="2026-11-30 至 2026-12-02 MSG-PG-MARK",
            backend=backend,
        )
        state = await g.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=config(thread))
        assert state["__interrupt__"][0].value["waitFor"] == "USER_CONFIRMATION"
        # positive control for the search below: a string that IS part of the persisted state is found
        saved = (await g.aget_state(config(thread))).values
        control = max((v for v in strings(saved) if len(v) >= 8), key=len)
        assert await persisted_count(saver, thread, control) > 0
        assert await persisted_count(saver, thread, "MSG-PG-MARK") == 0
    assert backend.calls == []

    # worker 2: a new process / connection resumes the same thread from the database
    async with AsyncPostgresSaver.from_conn_string(DSN) as saver:
        g, _ = graph(FakeGateway(APP, ext()), saver=saver, backend=backend)
        state = await g.ainvoke(Command(resume=confirm()), config=config(thread))
        assert state["__interrupt__"][0].value["waitFor"] == "MANAGER_APPROVAL"
        assert len(backend.calls) == 1
        state = await g.ainvoke(Command(resume=decided()), config=config(thread))
        assert state["result"]["status"] == "COMPLETED"
        assert len(backend.calls) == 1  # the confirmed submission is not repeated on resume

        # the raw user message is never persisted in any checkpoint table (checkpoints, blobs, pending writes)
        assert await persisted_count(saver, thread, "MSG-PG-MARK") == 0
        await saver.adelete_thread(thread)


async def test_threads_are_isolated_and_deleting_one_keeps_the_other():
    a, b = f"job-{uuid.uuid4()}", f"job-{uuid.uuid4()}"
    async with AsyncPostgresSaver.from_conn_string(DSN) as saver:
        await saver.setup()
        g_a, _ = graph(FakeGateway(APP, ext()), saver=saver, backend=FakeBackend())
        g_b, _ = graph(FakeGateway(APP, ext()), saver=saver, backend=FakeBackend())
        await g_a.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=config(a))
        await g_b.ainvoke(initial_state("LEAVE_APPLICATION", TODAY), config=config(b))
        before_b = (await g_b.aget_state(config(b))).values
        await g_a.ainvoke(Command(resume=confirm()), config=config(a))
        assert (await g_b.aget_state(config(b))).values == before_b
        await saver.adelete_thread(a)
        assert (await g_a.aget_state(config(a))).values == {}
        assert (await g_b.aget_state(config(b))).values == before_b
        await saver.adelete_thread(b)
