package com.peoplemind.ai.job;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for agent jobs. Every worker-side mutation is fenced by job id + lease token + execution
 * version + RUNNING + unexpired lease, so a worker that lost its lease can never overwrite a newer execution.
 * Only HR_AGENT / REPORT_AGENT rows are visible here; the Java-owned ingestion jobs share the table.
 */
@Repository
public class AgentJobRepository {

    static final String AGENT_TYPES = "job_type IN ('HR_AGENT', 'REPORT_AGENT')";

    private final JdbcClient jdbc;

    private final com.peoplemind.ai.common.error.TraceIds traceIds;

    public AgentJobRepository(JdbcClient jdbc, com.peoplemind.ai.common.error.TraceIds traceIds) {
        this.jdbc = jdbc;
        this.traceIds = traceIds;
    }

    public record JobRow(UUID id, UUID tenantId, UUID actorId, UUID conversationId, JobType jobType, JobStatus status,
            String inputJson, String resultJson, String resultRef, String errorCode, int attemptCount, int maxAttempts,
            long executionVersion, UUID leaseToken, OffsetDateTime leaseUntil, OffsetDateTime createdAt,
            OffsetDateTime updatedAt, String traceId, String pendingResultJson, String waitKind, UUID waitResourceId,
            OffsetDateTime waitExpiresAt, String resumeJson) {

    }

    /** Columns every terminal transition clears (V012 ck_agent_jobs_waiting / ck_agent_jobs_pending_result). */
    static final String CLEAR_WAIT = """
            pending_result_json = NULL, wait_kind = NULL, wait_resource_id = NULL, wait_expires_at = NULL,
            resume_json = NULL""";

    private static final String COLUMNS = """
            id, tenant_id, actor_id, conversation_id, job_type, status, input_json::text AS input_json,
            result_json::text AS result_json, result_ref, error_code, attempt_count, max_attempts, execution_version,
            lease_token, lease_until, created_at, updated_at, trace_id, pending_result_json::text AS pending_result_json,
            wait_kind, wait_resource_id, wait_expires_at, resume_json::text AS resume_json
            """;

    private static JobRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new JobRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getObject("actor_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                JobType.valueOf(rs.getString("job_type")), JobStatus.valueOf(rs.getString("status")),
                rs.getString("input_json"), rs.getString("result_json"), rs.getString("result_ref"),
                rs.getString("error_code"), rs.getInt("attempt_count"), rs.getInt("max_attempts"),
                rs.getLong("execution_version"), rs.getObject("lease_token", UUID.class),
                rs.getObject("lease_until", OffsetDateTime.class), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class), rs.getString("trace_id"),
                rs.getString("pending_result_json"), rs.getString("wait_kind"), rs.getObject("wait_resource_id", UUID.class),
                rs.getObject("wait_expires_at", OffsetDateTime.class), rs.getString("resume_json"));
    }

    public void insert(UUID id, UUID tenantId, UUID actorId, UUID conversationId, JobType type, String inputJson,
            int maxAttempts, String traceId) {
        jdbc.sql("""
                INSERT INTO agent_jobs (id, tenant_id, actor_id, conversation_id, job_type, status, input_json,
                                        max_attempts, trace_id, trace_parent)
                VALUES (:id, :t, :a, :c, :type, 'QUEUED', CAST(:input AS jsonb), :max, :trace, :parent)
                """).param("id", id).param("t", tenantId).param("a", actorId).param("c", conversationId)
                .param("type", type.name()).param("input", inputJson).param("max", maxAttempts)
                .param("trace", traceId).param("parent", traceIds.currentParent()).update();
    }

    /** Own job only: a job of another user or tenant is indistinguishable from a missing one. */
    public Optional<JobRow> findForActor(UUID tenantId, UUID actorId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM agent_jobs WHERE tenant_id = :t AND actor_id = :a AND id = :id AND "
                        + AGENT_TYPES)
                .param("t", tenantId).param("a", actorId).param("id", id)
                .query((rs, n) -> map(rs)).optional();
    }

    /** The actor's own agent jobs, newest first (Agent Tasks page / dashboard). */
    public List<JobRow> listForActor(UUID tenantId, UUID actorId, List<String> statuses, int page, int size) {
        return listForActor(tenantId, actorId, statuses, page, size, null);
    }

    public List<JobRow> listForActor(UUID tenantId, UUID actorId, List<String> statuses, int page, int size,
            UUID conversationId) {
        String filter = statuses.isEmpty() ? "" : " AND status IN (:s)";
        if (conversationId != null) filter += " AND conversation_id = :c";
        var spec = jdbc.sql("SELECT " + COLUMNS + " FROM agent_jobs WHERE tenant_id = :t AND actor_id = :a AND "
                        + AGENT_TYPES + filter + " ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset")
                .param("t", tenantId).param("a", actorId).param("size", size).param("offset", (long) page * size);
        if (!statuses.isEmpty()) {
            spec = spec.param("s", statuses);
        }
        if (conversationId != null) spec = spec.param("c", conversationId);
        return spec.query((rs, n) -> map(rs)).list();
    }

    public long countForActor(UUID tenantId, UUID actorId, List<String> statuses) {
        return countForActor(tenantId, actorId, statuses, null);
    }

    public long countForActor(UUID tenantId, UUID actorId, List<String> statuses, UUID conversationId) {
        String filter = statuses.isEmpty() ? "" : " AND status IN (:s)";
        if (conversationId != null) filter += " AND conversation_id = :c";
        var spec = jdbc.sql("SELECT count(*) FROM agent_jobs WHERE tenant_id = :t AND actor_id = :a AND " + AGENT_TYPES
                        + filter).param("t", tenantId).param("a", actorId);
        if (!statuses.isEmpty()) {
            spec = spec.param("s", statuses);
        }
        if (conversationId != null) spec = spec.param("c", conversationId);
        return spec.query(Long.class).single();
    }

    /**
     * (M01): the year of the latest completed HR answer in this conversation when that answer was the actor's own
     * leave balance. Only the intent and the year leave the database - never the balance figures - and the lookup
     * is fenced by tenant, actor and conversation.
     */
    public Optional<Integer> lastBalanceYear(UUID tenantId, UUID actorId, UUID conversationId) {
        return jdbc.sql("""
                SELECT CASE WHEN result_json->>'intent' = 'LEAVE_BALANCE' AND result_json->>'status' = 'COMPLETED'
                                 AND result_json->'data'->>'kind' = 'LEAVE_BALANCE'
                            THEN (result_json->'data'->>'year')::int ELSE 0 END
                  FROM agent_jobs
                 WHERE tenant_id = :t AND actor_id = :a AND conversation_id = :c AND job_type = 'HR_AGENT'
                   AND status = 'SUCCEEDED'
                 ORDER BY updated_at DESC, id DESC
                 LIMIT 1
                """).param("t", tenantId).param("a", actorId).param("c", conversationId)
                .query(Integer.class).optional()
                .filter(year -> year > 0);
    }

    public Optional<JobRow> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM agent_jobs WHERE id = :id AND " + AGENT_TYPES)
                .param("id", id).query((rs, n) -> map(rs)).optional();
    }

    /**
     * Jobs counted against the per-user cap. WAITING_APPROVAL is excluded (ADR-017): the job holds no worker and
     * waits up to 7 days for somebody else, so it must not block the employee's other requests.
     */
    public int countActive(UUID tenantId, UUID actorId) {
        return jdbc.sql("""
                SELECT count(*) FROM agent_jobs
                 WHERE tenant_id = :t AND actor_id = :a AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                   AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION')
                """).param("t", tenantId).param("a", actorId).query(Integer.class).single();
    }

    /**
     * Atomic claim: the oldest QUEUED / RESUMING agent job, or a RUNNING one whose lease expired, with
     * attempts left. SKIP LOCKED lets several workers poll without blocking or double-claiming. Every claim
     * starts a new execution: new lease token, execution version + 1, fresh per-run budgets.
     */
    /** A claimed execution; {@code leaseExpired} = the job was RUNNING and its previous worker's lease had lapsed. */
    public record Claimed(JobRow job, boolean leaseExpired) {
    }

    public Optional<Claimed> claimNext(UUID leaseToken, int leaseSeconds) {
        return jdbc.sql("""
                WITH c AS (SELECT id AS cid, status AS prev_status FROM agent_jobs
                            WHERE job_type IN ('HR_AGENT', 'REPORT_AGENT') AND attempt_count < max_attempts
                              AND (status IN ('QUEUED', 'RESUMING')
                                   OR (status = 'RUNNING' AND lease_until < now()))
                            ORDER BY created_at
                            LIMIT 1 FOR UPDATE SKIP LOCKED)
                UPDATE agent_jobs SET status = 'RUNNING', lease_token = :lt,
                       lease_until = now() + make_interval(secs => :lease), heartbeat_at = now(), claimed_at = now(),
                       attempt_count = attempt_count + 1, started_at = coalesce(started_at, now()),
                       execution_version = execution_version + 1, tool_call_count = 0, model_call_count = 0,
                       updated_at = now(), version = version + 1
                  FROM c
                 WHERE agent_jobs.id = c.cid
                RETURNING c.prev_status,
                """ + COLUMNS).param("lt", leaseToken).param("lease", leaseSeconds)
                .query((rs, n) -> new Claimed(map(rs), "RUNNING".equals(rs.getString("prev_status")))).optional();
    }

    /** The fenced execution, or empty when the caller no longer owns the job. */
    public Optional<JobRow> findFenced(UUID jobId, UUID leaseToken, long executionVersion) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM agent_jobs
                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND lease_until > clock_timestamp() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("id", jobId).param("lt", leaseToken).param("ev", executionVersion)
                .query((rs, n) -> map(rs)).optional();
    }

    /** Same check for MCP calls, which carry the execution version inside the signed delegation token. */
    public Optional<JobRow> findRunningExecution(UUID tenantId, UUID jobId, UUID actorId, long executionVersion) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM agent_jobs
                 WHERE tenant_id = :t AND id = :id AND actor_id = :a AND execution_version = :ev AND status = 'RUNNING'
                   AND lease_until > clock_timestamp() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("t", tenantId).param("id", jobId).param("a", actorId).param("ev", executionVersion)
                .query((rs, n) -> map(rs)).optional();
    }

    public Optional<OffsetDateTime> extendLease(UUID jobId, UUID leaseToken, long executionVersion, int leaseSeconds) {
        return jdbc.sql("""
                UPDATE agent_jobs SET lease_until = now() + make_interval(secs => :lease), heartbeat_at = now(),
                       updated_at = now()
                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND lease_until > clock_timestamp() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                RETURNING lease_until
                """).param("lease", leaseSeconds).param("id", jobId).param("lt", leaseToken)
                .param("ev", executionVersion)
                .query(OffsetDateTime.class).optional();
    }

    /**
     * Consumes one unit of a per-run budget (tool or model calls) for a running execution; false when the budget
     * is exhausted or the execution is no longer current.
     */
    public boolean consumeBudget(UUID jobId, long executionVersion, String column, int limit) {
        if (!"tool_call_count".equals(column) && !"model_call_count".equals(column)) {
            throw new IllegalArgumentException("unknown budget");
        }
        return jdbc.sql("UPDATE agent_jobs SET " + column + " = " + column + " + 1 WHERE id = :id AND execution_version = :ev"
                        + " AND status = 'RUNNING' AND " + column + " < :limit")
                .param("id", jobId).param("ev", executionVersion).param("limit", limit).update() == 1;
    }

    public boolean succeed(UUID jobId, UUID leaseToken, long executionVersion, String resultJson, String resultRef) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'SUCCEEDED', result_json = CAST(:result AS jsonb), result_ref = :ref,
                       error_code = NULL, lease_token = NULL, lease_until = NULL, completed_at = now(),
                       updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """

                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND lease_until > clock_timestamp() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("result", resultJson).param("ref", resultRef).param("id", jobId).param("lt", leaseToken)
                .param("ev", executionVersion).update() == 1;
    }

    public boolean failFenced(UUID jobId, UUID leaseToken, long executionVersion, String errorCode) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = :code, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """
                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("code", errorCode).param("id", jobId).param("lt", leaseToken).param("ev", executionVersion)
                .update() == 1;
    }

    /** Server-side failure of whatever execution is current (actor revoked, budgets, timeouts). */
    public boolean failRunning(UUID jobId, long executionVersion, String errorCode) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = :code, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """
                 WHERE id = :id AND execution_version = :ev AND status = 'RUNNING'
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("code", errorCode).param("id", jobId).param("ev", executionVersion).update() == 1;
    }

    /**
     * HITL pause (ADR-017): the fenced execution stops holding the job. With {@code resumeJson == null} the job
     * waits (WAITING_USER_CONFIRMATION / WAITING_APPROVAL) until {@code waitExpiresAt}; with a resume payload (the
     * human decided before the worker suspended) it is re-queued at once as RESUMING. Either way the lease is
     * released, attempts restart (a new segment) and the verified pending result is stored.
     */
    public boolean suspend(UUID jobId, UUID leaseToken, long executionVersion, JobStatus waitStatus, String waitKind,
            UUID resourceId, OffsetDateTime waitExpiresAt, String pendingResultJson, String resumeJson) {
        boolean resumeNow = resumeJson != null;
        return jdbc.sql("""
                UPDATE agent_jobs SET status = :st, lease_token = NULL, lease_until = NULL, attempt_count = 0,
                       pending_result_json = CAST(:pending AS jsonb), resume_json = CAST(:resume AS jsonb),
                       wait_kind = :wk, wait_resource_id = :wr, wait_expires_at = :we, error_code = NULL,
                       updated_at = now(), version = version + 1
                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND lease_until > clock_timestamp() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("st", resumeNow ? JobStatus.RESUMING.name() : waitStatus.name())
                .param("pending", pendingResultJson).param("resume", resumeJson)
                .param("wk", resumeNow ? null : waitKind).param("wr", resumeNow ? null : resourceId)
                .param("we", resumeNow ? null : waitExpiresAt)
                .param("id", jobId).param("lt", leaseToken).param("ev", executionVersion).update() == 1;
    }

    /** The current execution ends the job without a result (its HITL resource was cancelled or expired). */
    public boolean endFenced(UUID jobId, UUID leaseToken, long executionVersion, JobStatus terminal, String errorCode) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = :term, error_code = :code, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """

                 WHERE id = :id AND lease_token = :lt AND execution_version = :ev AND status = 'RUNNING'
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("term", terminal.name()).param("code", errorCode).param("id", jobId)
                .param("lt", leaseToken).param("ev", executionVersion).update() == 1;
    }

    /** Locks one agent job row (lock order: leave_requests -> approval_requests -> agent_jobs). */
    public Optional<JobRow> lock(UUID tenantId, UUID jobId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM agent_jobs WHERE tenant_id = :t AND id = :id AND " + AGENT_TYPES
                        + " FOR UPDATE")
                .param("t", tenantId).param("id", jobId).query((rs, n) -> map(rs)).optional();
    }

    /**
     * A human decided: a job waiting for exactly this resource is re-queued as RESUMING with the decision as its
     * resume payload. The next claim is a fresh execution (new lease, execution version and delegation token).
     */
    public boolean requeueWaiting(UUID tenantId, UUID jobId, JobStatus expected, UUID resourceId, String resumeJson) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'RESUMING', resume_json = CAST(:resume AS jsonb), attempt_count = 0,
                       wait_kind = NULL, wait_resource_id = NULL, wait_expires_at = NULL, updated_at = now(),
                       version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status = :st AND wait_resource_id = :r
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("resume", resumeJson).param("t", tenantId).param("id", jobId).param("st", expected.name())
                .param("r", resourceId).update() == 1;
    }

    /** A paused job ends without any business operation (expiry / cancellation of the linked resource). */
    public boolean endWaiting(UUID tenantId, UUID jobId, JobStatus expected, JobStatus terminal, String errorCode) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = :term, error_code = :code, completed_at = now(), updated_at = now(),
                       version = version + 1, """ + CLEAR_WAIT + """

                 WHERE tenant_id = :t AND id = :id AND status = :st AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("term", terminal.name()).param("code", errorCode).param("t", tenantId).param("id", jobId)
                .param("st", expected.name()).update() == 1;
    }

    /**
     * Reconciliation of a failed leave job whose request is already submitted (ADR-017, review): the job
     * waits for the manager again instead of reporting FAILED next to a live PENDING_APPROVAL request. Only a job
     * that has just failed (FAILED / EXPIRED) is revived; the pending result is rendered by Spring.
     */
    public boolean parkFailedForApproval(UUID tenantId, UUID jobId, UUID requestId, OffsetDateTime expiresAt,
            String pendingResultJson) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'WAITING_APPROVAL', error_code = NULL, completed_at = NULL,
                       lease_token = NULL, lease_until = NULL, attempt_count = 0,
                       pending_result_json = CAST(:pending AS jsonb), resume_json = NULL,
                       wait_kind = 'MANAGER_APPROVAL', wait_resource_id = :r, wait_expires_at = :we,
                       updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status IN ('FAILED', 'EXPIRED') AND job_type = 'HR_AGENT'
                """).param("pending", pendingResultJson).param("r", requestId).param("we", expiresAt)
                .param("t", tenantId).param("id", jobId).update() == 1;
    }

    /**
     * Reconciliation of a failed leave / report job whose request / report is already decided: the job reports
     * the business outcome (a Spring-rendered, schema-validated result) instead of FAILED.
     */
    public boolean completeFailedFromBusinessState(UUID tenantId, UUID jobId, String resultJson) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'SUCCEEDED', error_code = NULL, result_json = CAST(:result AS jsonb),
                       result_ref = 'agent-job:' || id::text, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """

                 WHERE tenant_id = :t AND id = :id AND status IN ('FAILED', 'EXPIRED')
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("result", resultJson).param("t", tenantId).param("id", jobId).update() == 1;
    }

    /** A user-cancelled / expired leave also ends the running execution; its next call fails. */
    public boolean endRunning(UUID tenantId, UUID jobId, JobStatus terminal, String errorCode) {
        return jdbc.sql("""
                UPDATE agent_jobs SET status = :term, error_code = :code, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """

                 WHERE tenant_id = :t AND id = :id AND status = 'RUNNING' AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                """).param("term", terminal.name()).param("code", errorCode).param("t", tenantId).param("id", jobId)
                .update() == 1;
    }

    public record Waiting(UUID tenantId, UUID jobId, UUID resourceId) {
    }

    /** Jobs whose confirmation window is over (7 days). */
    public List<Waiting> expiredConfirmations(int limit) {
        return jdbc.sql("""
                SELECT tenant_id, id, wait_resource_id FROM agent_jobs
                 WHERE status = 'WAITING_USER_CONFIRMATION' AND wait_expires_at <= now()
                   AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                 ORDER BY wait_expires_at LIMIT :l
                """).param("l", limit)
                .query((rs, n) -> new Waiting(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class)))
                .list();
    }

    /** User cancel: only active jobs; returns the previous status or empty when nothing was cancelled. */
    public Optional<JobStatus> cancel(UUID tenantId, UUID actorId, UUID jobId) {
        return jdbc.sql("""
                WITH prev AS (SELECT id, status FROM agent_jobs
                               WHERE tenant_id = :t AND actor_id = :a AND id = :id
                                 AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                                 AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION',
                                                'WAITING_APPROVAL')
                               FOR UPDATE)
                UPDATE agent_jobs j SET status = 'CANCELLED', error_code = NULL, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = j.version + 1, """ + CLEAR_WAIT + """

                  FROM prev WHERE j.id = prev.id
                RETURNING prev.status
                """).param("t", tenantId).param("a", actorId).param("id", jobId)
                .query((rs, n) -> JobStatus.valueOf(rs.getString(1))).optional();
    }

    /** W3C traceparent stored when the job was created (V016); empty for older jobs. */
    public Optional<String> traceParent(UUID jobId) {
        return jdbc.sql("SELECT trace_parent FROM agent_jobs WHERE id = :id").param("id", jobId)
                .query((rs, n) -> rs.getString(1)).optional().filter(v -> v != null);
    }

    /** Start of the current execution (V011 claimed_at), for the active-run duration metric. */
    public Optional<OffsetDateTime> claimedAt(UUID jobId) {
        return jdbc.sql("SELECT claimed_at FROM agent_jobs WHERE id = :id").param("id", jobId)
                .query((rs, n) -> rs.getObject(1, OffsetDateTime.class)).optional();
    }

    public record Recovered(UUID id, UUID tenantId, JobType jobType, JobStatus status, String errorCode) {
    }

    /**
     * Lease recovery: an expired RUNNING lease is re-queued while attempts remain (the next
     * claim resumes from the checkpoint), otherwise the job fails. A run that exceeds its maximum active time
     * fails, and a job nobody claimed within the queue TTL expires (no worker running).
     */
    public List<Recovered> recover(int hrMaxRunSeconds, int reportMaxRunSeconds, int queueTtlSeconds) {
        List<Recovered> out = new java.util.ArrayList<>();
        out.addAll(jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = 'EXECUTION_TIMEOUT', lease_token = NULL,
                       lease_until = NULL, completed_at = now(), updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """

                 WHERE status = 'RUNNING' AND ((job_type = 'HR_AGENT' AND claimed_at < now() - make_interval(secs => :hr))
                    OR (job_type = 'REPORT_AGENT' AND claimed_at < now() - make_interval(secs => :rep)))
                RETURNING id, tenant_id, job_type, status, error_code
                """).param("hr", hrMaxRunSeconds).param("rep", reportMaxRunSeconds).query(this::mapRecovered).list());
        out.addAll(jdbc.sql("""
                UPDATE agent_jobs SET status = CASE WHEN attempt_count < max_attempts THEN 'QUEUED' ELSE 'FAILED' END,
                       pending_result_json = CASE WHEN attempt_count < max_attempts THEN pending_result_json END,
                       resume_json = CASE WHEN attempt_count < max_attempts THEN resume_json END,
                       error_code = CASE WHEN attempt_count < max_attempts THEN 'LEASE_EXPIRED' ELSE 'MAX_ATTEMPTS_EXCEEDED' END,
                       completed_at = CASE WHEN attempt_count < max_attempts THEN NULL ELSE now() END,
                       lease_token = NULL, lease_until = NULL, updated_at = now(), version = version + 1
                 WHERE status = 'RUNNING' AND lease_until < now() AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                RETURNING id, tenant_id, job_type, status, error_code
                """).query(this::mapRecovered).list());
        out.addAll(jdbc.sql("""
                UPDATE agent_jobs SET status = 'EXPIRED', error_code = 'NO_WORKER_AVAILABLE', completed_at = now(),
                       updated_at = now(), version = version + 1, """ + CLEAR_WAIT + """
                 WHERE status IN ('QUEUED', 'RESUMING') AND job_type IN ('HR_AGENT', 'REPORT_AGENT')
                   AND updated_at < now() - make_interval(secs => :ttl)
                RETURNING id, tenant_id, job_type, status, error_code
                """).param("ttl", queueTtlSeconds).query(this::mapRecovered).list());
        return out;
    }

    private Recovered mapRecovered(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Recovered(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                JobType.valueOf(rs.getString("job_type")), JobStatus.valueOf(rs.getString("status")), rs.getString("error_code"));
    }
}
