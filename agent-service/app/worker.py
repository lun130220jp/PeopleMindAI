"""Agent worker process: ``python -m app.worker``.

Loop: claim (Spring picks a QUEUED job with FOR UPDATE SKIP LOCKED and issues a lease + delegation token) ->
run the graph with heartbeats and token refresh -> complete (Spring validates and re-checks the result) or fail
with an allow-listed errorCode. A 409 from any call means the lease is lost: the run stops at once and nothing
else is written. The worker never touches the business DB, Qdrant or a model key; it only knows the backend URL,
its service credential and its own checkpoint DB.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import pathlib
import signal
import time
from datetime import UTC, datetime

import httpx
from langgraph.errors import GraphRecursionError
from langgraph.types import Command

from app import observability
from app.backend_client import BackendClient, BackendError, Lease, LeaseLost
from app.config import Settings, get_settings
from app.graphs import report_graph
from app.graphs.hr_graph import RECURSION_LIMIT, HrDeps, ToolFailed, build_hr_graph, initial_state
from app.graphs.report_graph import ReportDeps, ReportFailed, build_report_graph
from app.mcp_client import DelegationToken, McpUnavailable, build_client, load_tools
from app.model_gateway import ModelGateway, ModelUnavailable, StructuredOutputInvalid
from app.schemas import JobClaim

log = logging.getLogger("peoplemind.worker")

WORKER_ERRORS = frozenset(
    {
        "STRUCTURED_OUTPUT_INVALID",
        "MODEL_UNAVAILABLE",
        "TOOL_FAILED",
        "TOOL_LIMIT_EXCEEDED",
        "NODE_LIMIT_EXCEEDED",
        "MCP_UNAVAILABLE",
        "AGENT_INTERNAL_ERROR",
        "CHECKPOINT_MISSING",
        "REPORT_VALIDATION_FAILED",
        "REPORT_NOT_PERMITTED",
    }
)
TOKEN_REFRESH_MARGIN_SECONDS = 60
HEARTBEAT_RETRY_SECONDS = 5
# nodes that consume tool outputs fetched by an earlier execution: never resume into them, re-run instead (a report
# run resumes into write / prepare on purpose: the job's metric snapshot is immutable and reused by Spring)
STALE_ON_RESUME = frozenset({"validate", "check"})
# which interrupt a recorded human decision answers (claim.resume.kind -> interrupt waitFor)
RESUME_ANSWERS = {
    "USER_CONFIRMATION": "USER_CONFIRMATION",
    "MANAGER_DECISION": "MANAGER_APPROVAL",
    "REPORT_DECISION": "REPORT_APPROVAL",
}
# Checkpoint retention: a finished thread is purged CHECKPOINT_RETENTION_DAYS after its last checkpoint. A thread
# paused at a HITL interrupt (an '__interrupt__' write on its latest checkpoint) is still needed by a waiting job
# (up to 7 days for the confirmation, then up to the approval TTL): it is kept for CHECKPOINT_WAITING_RETENTION_DAYS
# The worker cannot see agent_jobs (it never reads the business DB), hence the checkpoint test.
PURGE_SQL = """
    SELECT c.thread_id FROM checkpoints c
     WHERE c.checkpoint_ns = '' AND c.checkpoint->>'ts' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]+)?([+-][0-9]{2}:[0-9]{2}|Z)$'
     GROUP BY c.thread_id
    HAVING max((c.checkpoint->>'ts')::timestamptz) < now() - make_interval(days => %s)
       AND (max((c.checkpoint->>'ts')::timestamptz) < now() - make_interval(days => %s)
            OR NOT EXISTS (SELECT 1 FROM checkpoint_writes w
                            WHERE w.thread_id = c.thread_id AND w.checkpoint_ns = ''
                              AND w.checkpoint_id = max(c.checkpoint_id) AND w.channel = '__interrupt__'))
     LIMIT 500
"""
# the statuses with which Spring fails the job itself on /complete and /suspend (JobLeaseService.reject)
SPRING_FAILED_THE_JOB = frozenset({403, 422})
ALIVE_FILE = pathlib.Path("/tmp/worker-alive")  # liveness marker for the compose healthcheck


class CheckpointMissing(Exception):
    """A RESUMING job has no checkpoint (purged / lost): it cannot continue safely and is failed, never re-run
    from the start (that could create a second draft or skip the confirmation)."""

    error_code = "CHECKPOINT_MISSING"


class Suspend:
    """The graph stopped at a HITL interrupt; the worker reports it with POST /suspend."""

    def __init__(self, wait_for: str, resource_id: str, result: dict):
        self.wait_for = wait_for
        self.resource_id = resource_id
        self.result = result


def pending_interrupt(snapshot) -> dict | None:
    for task in getattr(snapshot, "tasks", ()) or ():
        for intr in getattr(task, "interrupts", ()) or ():
            if isinstance(intr.value, dict) and "waitFor" in intr.value:
                return intr.value
    return None


def error_code_of(exc: BaseException) -> str:
    """Map a run failure to the allow-listed worker errorCode (anything unknown -> AGENT_INTERNAL_ERROR)."""
    if isinstance(exc, GraphRecursionError):
        return "NODE_LIMIT_EXCEEDED"
    if isinstance(exc, BackendError) and exc.error_code == "MODEL_CALL_LIMIT_EXCEEDED":
        return "NODE_LIMIT_EXCEEDED"
    code = getattr(exc, "error_code", None)
    if (
        isinstance(
            exc,
            (
                ToolFailed,
                ReportFailed,
                McpUnavailable,
                ModelUnavailable,
                StructuredOutputInvalid,
                CheckpointMissing,
            ),
        )
        and code in WORKER_ERRORS
    ):
        return code
    return "AGENT_INTERNAL_ERROR"


def _parse_instant(value: str) -> datetime:
    return datetime.fromisoformat(value)


class Worker:
    def __init__(self, settings: Settings, backend: BackendClient | None = None, checkpointer=None):
        self.settings = settings
        self.backend = backend or BackendClient(settings)
        self.gateway = ModelGateway(self.backend)
        self.checkpointer = checkpointer
        self._stop = asyncio.Event()

    def stop(self) -> None:
        self._stop.set()

    async def run_forever(self) -> None:
        interval = self.settings.job_poll_interval_ms / 1000
        log.info("agent worker started poll_interval_s=%.1f", interval)
        next_purge = 0.0
        while not self._stop.is_set():
            with contextlib.suppress(OSError):
                ALIVE_FILE.touch()
            if self.checkpointer is not None and time.monotonic() >= next_purge:
                next_purge = time.monotonic() + self.settings.checkpoint_purge_interval_seconds
                await self.purge_checkpoints()
            try:
                claim = await self.backend.claim()
            except Exception as e:  # noqa: BLE001 - backend down / restarting: keep polling
                log.warning("claim failed type=%s", type(e).__name__)
                claim = None
            if claim is None:
                with contextlib.suppress(TimeoutError):
                    await asyncio.wait_for(self._stop.wait(), timeout=interval)
                continue
            try:
                await self.run_job(claim)
            except Exception as e:  # noqa: BLE001 - one bad job must not kill the worker; the lease expires
                log.error("job crashed job_id=%s type=%s", claim.jobId, type(e).__name__)
        log.info("agent worker stopped")

    async def purge_checkpoints(self) -> int:
        """Delete checkpoint threads whose newest checkpoint is older than the retention window."""
        saver = self.checkpointer
        try:
            async with saver.lock, saver.conn.cursor() as cur:
                await cur.execute(
                    PURGE_SQL,
                    (
                        self.settings.checkpoint_retention_days,
                        self.settings.checkpoint_waiting_retention_days,
                    ),
                )
                threads = [row["thread_id"] for row in await cur.fetchall()]
            for thread_id in threads:
                await saver.adelete_thread(thread_id)
        except Exception as e:  # noqa: BLE001 - retried at the next interval
            log.warning("checkpoint purge failed type=%s", type(e).__name__)
            return 0
        if threads:
            log.info(
                "checkpoint purge deleted_threads=%d retention_days=%d",
                len(threads),
                self.settings.checkpoint_retention_days,
            )
        return len(threads)

    async def run_job(self, claim: JobClaim) -> str:
        """Run one claimed job inside its trace span (child of the request that created the job)."""
        with (
            observability.job_span(claim.jobType, claim.attempt, claim.traceParent) as span,
            observability.operation_log(log, "agent.job") as operation,
        ):
            started = time.monotonic()
            outcome = await self._run_job(claim)
            operation.status = outcome
            observability.mark(span, outcome, None if outcome in ("SUCCEEDED", "SUSPENDED") else outcome)
            log.info(
                "job run finished job_id=%s outcome=%s",
                claim.jobId,
                outcome,
                extra={
                    "event": "agent_job_run",
                    "operation": claim.jobType,
                    "status": outcome,
                    "duration_ms": int((time.monotonic() - started) * 1000),
                },
            )
            return outcome

    async def _run_job(self, claim: JobClaim) -> str:
        """Run one claimed job; returns the outcome (SUCCEEDED / FAILED / REJECTED / LEASE_LOST)."""
        lease = Lease(claim.jobId, claim.leaseToken, claim.executionVersion)
        token = DelegationToken(claim.delegationToken)
        log.info(
            "job claimed job_id=%s type=%s attempt=%d exv=%d",
            claim.jobId,
            claim.jobType,
            claim.attempt,
            claim.executionVersion,
        )
        keeper = asyncio.create_task(
            self._keep_alive(lease, token, claim.delegationTokenExpiresAt, claim.leaseUntil)
        )
        try:
            run = asyncio.create_task(self._execute(claim, lease, token))
            max_run = (
                self.settings.agent_report_max_run_seconds
                if claim.jobType == "REPORT_AGENT"
                else self.settings.agent_hr_max_run_seconds
            )
            done, _ = await asyncio.wait({run, keeper}, timeout=max_run, return_when=asyncio.FIRST_COMPLETED)
            if run not in done:
                run.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await run
                if keeper in done and isinstance(keeper.exception(), LeaseLost):
                    log.warning("lease lost during run job_id=%s", claim.jobId)
                    return "LEASE_LOST"
                return await self._fail(lease, "AGENT_INTERNAL_ERROR")
            try:
                result = run.result()
            except LeaseLost:
                log.warning("lease lost job_id=%s", claim.jobId)
                return "LEASE_LOST"
            except Exception as e:  # noqa: BLE001 - every failure ends as an allow-listed errorCode
                code = error_code_of(e)
                log.warning(
                    "job run failed job_id=%s error_code=%s type=%s", claim.jobId, code, type(e).__name__
                )
                return await self._fail(lease, code)
            if isinstance(result, Suspend):
                return await self._suspend(lease, claim, result)
            try:
                await self.backend.complete(lease, result)
                log.info("job completed job_id=%s status=%s", claim.jobId, result.get("status"))
                return "SUCCEEDED"
            except LeaseLost:
                return "LEASE_LOST"
            except BackendError as e:
                if e.status >= 500:
                    log.warning("complete call failed job_id=%s status=%d", claim.jobId, e.status)
                    return "UNKNOWN"  # lease recovery re-queues; the finished checkpoint resubmits the result
                if e.status not in SPRING_FAILED_THE_JOB:
                    log.warning("complete call refused job_id=%s status=%d", claim.jobId, e.status)
                    return await self._fail(lease, "AGENT_INTERNAL_ERROR")
                # 422 / 403: Spring rejected the result (schema / facts / actor); it has already failed the job
                log.warning(
                    "result rejected job_id=%s error_code=%s violations=%s",
                    claim.jobId,
                    e.error_code,
                    [v.get("code") for v in e.violations if isinstance(v, dict)][:10],
                )
                return "REJECTED"
            except Exception as e:  # noqa: BLE001 - lost response: Spring's lease recovery settles the job
                log.warning("complete call failed job_id=%s type=%s", claim.jobId, type(e).__name__)
                return "UNKNOWN"
        finally:
            keeper.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await keeper
            token.clear()

    async def _suspend(self, lease: Lease, claim: JobClaim, s: Suspend) -> str:
        try:
            out = await self.backend.suspend(
                lease, wait_for=s.wait_for, resource_id=s.resource_id, result=s.result
            )
            log.info(
                "job suspended job_id=%s wait_for=%s status=%s", claim.jobId, s.wait_for, out.get("status")
            )
            return "SUSPENDED"
        except LeaseLost:
            return "LEASE_LOST"
        except BackendError as e:
            if e.status >= 500:
                log.warning("suspend call failed job_id=%s status=%d", claim.jobId, e.status)
                return "UNKNOWN"  # lease recovery re-queues the job; the pending interrupt is replayed
            if e.status not in SPRING_FAILED_THE_JOB:
                # e.g. 400 on a malformed request: Spring did not touch the job, so end it here
                log.warning("suspend call refused job_id=%s status=%d", claim.jobId, e.status)
                return await self._fail(lease, "AGENT_INTERNAL_ERROR")
            # 422 / 403: Spring rejected the pending result and has already failed the job
            log.warning(
                "suspend rejected job_id=%s error_code=%s violations=%s",
                claim.jobId,
                e.error_code,
                [v.get("code") for v in e.violations if isinstance(v, dict)][:10],
            )
            return "REJECTED"
        except Exception as e:  # noqa: BLE001 - lost response: lease recovery re-queues and the interrupt replays
            log.warning("suspend call failed job_id=%s type=%s", claim.jobId, type(e).__name__)
            return "UNKNOWN"

    async def _execute(self, claim: JobClaim, lease: Lease, token: DelegationToken) -> dict | Suspend:
        if claim.resume is not None and self.checkpointer is None:
            raise CheckpointMissing()
        url = self.settings.backend_internal_url.rstrip("/") + "/internal/mcp"
        tools = await load_tools(
            build_client(url, token, self.settings.mcp_call_timeout_seconds),
            self.settings.mcp_call_timeout_seconds,
        )
        can_pause = self.checkpointer is not None
        if claim.jobType == "REPORT_AGENT":
            graph = build_report_graph(
                ReportDeps(
                    self.gateway,
                    lease,
                    tools,
                    message=claim.input.message,
                    backend=self.backend,
                    scopes=frozenset(claim.scopes),
                    can_pause=can_pause,
                ),
                checkpointer=self.checkpointer,
            )
            graph_input = report_graph.initial_state(
                claim.input.intent, claim.context.businessDate, claim.input.reportParameters
            )
            recursion_limit = report_graph.RECURSION_LIMIT
        else:
            graph = build_hr_graph(
                HrDeps(
                    self.gateway,
                    lease,
                    tools,
                    message=claim.input.message,
                    backend=self.backend,
                    scopes=frozenset(claim.scopes),
                    can_pause=can_pause,
                    follow_up_year=claim.input.followUp.year if claim.input.followUp else None,
                ),
                checkpointer=self.checkpointer,
            )
            graph_input = initial_state(claim.input.intent, claim.context.businessDate)
            recursion_limit = RECURSION_LIMIT
        thread_id = str(claim.jobId)  # Agent Thread ID = job UUID
        config = {"recursion_limit": recursion_limit, "configurable": {"thread_id": thread_id}}
        if claim.resume is not None:
            # continuation after a human decision (ADR-017): never start over, never delete the thread
            snapshot = await graph.aget_state(config)
            if not snapshot.values:
                raise CheckpointMissing()
            pending = pending_interrupt(snapshot)
            if pending is not None and pending.get("waitFor") == RESUME_ANSWERS[claim.resume.kind]:
                log.info("resuming job_id=%s after %s", claim.jobId, claim.resume.kind)
                graph_input = Command(resume=claim.resume.model_dump(mode="json"))
            elif snapshot.next:
                # crashed after the decision was consumed (e.g. during submit) or paused again before /suspend
                # reached Spring: continue from the checkpoint; finalize replays, the interrupt is re-raised
                log.info("continuing job_id=%s next=%s", claim.jobId, list(snapshot.next))
                graph_input = None
            else:
                result = snapshot.values.get("result")
                if not isinstance(result, dict):
                    raise CheckpointMissing()
                return result  # finished, but /complete never reached Spring: resubmit the same result
        elif self.checkpointer is not None:
            snapshot = await graph.aget_state(config)
            if snapshot.values and snapshot.next and not STALE_ON_RESUME.intersection(snapshot.next):
                # a previous attempt crashed mid-run (lease expired and the job was re-queued): resume from the
                # last checkpoint instead of starting over on top of its state
                log.info(
                    "resuming job_id=%s attempt=%d next=%s", claim.jobId, claim.attempt, list(snapshot.next)
                )
                graph_input = None
            elif snapshot.values:
                # the previous attempt finished (its result never reached Spring) or stopped after the tool step:
                # its tool outputs may be stale, so re-run from fresh data
                await self.checkpointer.adelete_thread(thread_id)
        with observability.operation_log(log, "agent.graph") as operation:
            state = await graph.ainvoke(graph_input, config=config)
            if isinstance(state, dict) and state.get("__interrupt__"):
                operation.status = "SUSPENDED"
        interrupts = state.get("__interrupt__") if isinstance(state, dict) else None
        if interrupts:
            value = interrupts[0].value
            if not isinstance(value, dict) or not isinstance(value.get("result"), dict):
                raise ToolFailed("TOOL_FAILED")
            return Suspend(str(value["waitFor"]), str(value["resourceId"]), value["result"])
        result = state.get("result")
        if not isinstance(result, dict):
            raise ToolFailed("TOOL_FAILED")
        return result

    async def _keep_alive(
        self, lease: Lease, token: DelegationToken, token_expires_at: str, lease_until: str | None = None
    ) -> None:
        """Heartbeat + token refresh. Transient errors (network, 5xx) are retried until the lease would expire;
        LeaseLost (409) and other 4xx end the run."""
        expires = _parse_instant(token_expires_at)
        lease_deadline = _parse_instant(lease_until) if lease_until else None
        while True:
            await asyncio.sleep(self.settings.job_heartbeat_seconds)
            while True:
                try:
                    new_until = await self.backend.heartbeat(lease)
                    if isinstance(new_until, str):
                        lease_deadline = _parse_instant(new_until)
                    remaining = (expires - datetime.now(UTC)).total_seconds()
                    if remaining < TOKEN_REFRESH_MARGIN_SECONDS + self.settings.job_heartbeat_seconds:
                        new_token, new_exp = await self.backend.refresh_token(lease)
                        token.set(new_token)
                        expires = _parse_instant(new_exp)
                    break
                except LeaseLost:
                    raise
                except (httpx.TransportError, BackendError) as e:
                    if isinstance(e, BackendError) and e.status < 500:
                        raise
                    left = (lease_deadline - datetime.now(UTC)).total_seconds() if lease_deadline else 0
                    if left <= HEARTBEAT_RETRY_SECONDS:
                        raise
                    log.warning("heartbeat retry job_id=%s type=%s", lease.job_id, type(e).__name__)
                    await asyncio.sleep(HEARTBEAT_RETRY_SECONDS)
            with contextlib.suppress(OSError):
                ALIVE_FILE.touch()

    async def _fail(self, lease: Lease, code: str) -> str:
        try:
            await self.backend.fail(lease, code if code in WORKER_ERRORS else "AGENT_INTERNAL_ERROR")
        except LeaseLost:
            return "LEASE_LOST"
        except Exception as e:  # noqa: BLE001 - Spring's lease recovery fails the job later anyway
            log.warning("fail call failed job_id=%s type=%s", lease.job_id, type(e).__name__)
        return "FAILED"


async def _main() -> None:
    settings = get_settings()
    observability.setup_logging("peoplemind-agent-worker")
    observability.setup_tracing("peoplemind-agent-worker")
    checkpointer_cm = None
    checkpointer = None
    if settings.checkpoint_enabled:
        from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver

        checkpointer_cm = AsyncPostgresSaver.from_conn_string(settings.checkpoint_conninfo())
        checkpointer = await checkpointer_cm.__aenter__()
        await checkpointer.setup()
    worker = Worker(settings, checkpointer=checkpointer)
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, worker.stop)
    try:
        await worker.run_forever()
    finally:
        await worker.backend.aclose()
        if checkpointer_cm is not None:
            await checkpointer_cm.__aexit__(None, None, None)
        observability.shutdown_tracing()


if __name__ == "__main__":
    asyncio.run(_main())
