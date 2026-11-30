package com.peoplemind.ai.hr;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.idempotency.IdempotencyService;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.hr.HrRepository.BalanceRow;
import com.peoplemind.ai.hr.HrRepository.EmployeeContext;
import com.peoplemind.ai.hr.HrRepository.LeaveRow;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.job.AgentEventService;
import com.peoplemind.ai.job.AgentJobRepository;
import com.peoplemind.ai.job.AgentJobRepository.JobRow;
import com.peoplemind.ai.job.JobLeaseService;
import com.peoplemind.ai.job.JobStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Human-in-the-loop part of the agent leave application (ADR-017). The agent can only create a
 * DRAFT; it pauses (suspend) until the employee confirms through the REST API, which records a job confirmation
 * and re-queues the job; the resumed execution then asks Spring to finalize, which runs the same submit path as a
 * manual confirmation (reserve days, approval for the direct manager, outbox). The manager's decision re-queues the
 * job once more so it can report the outcome. Lock order: the leave_requests row is always locked first, and
 * one job has exactly one leave, so the paths cannot deadlock - finalize takes leave -> agent_jobs ->
 * leave_balances (submitLocked), a manager decision leave -> approval_requests -> leave_balances -> agent_jobs, and
 * cancel / expiry / failure reconciliation leave -> agent_jobs.
 */
@Service
public class AgentLeaveService {

    private static final Logger log = LoggerFactory.getLogger(AgentLeaveService.class);

    public enum SuspendOutcome { WAITING, RESUMING, ENDED }

    public record SuspendResult(SuspendOutcome outcome, List<String> violations) {
        static SuspendResult rejected(String violation) {
            return new SuspendResult(null, List.of(violation));
        }
    }

    private final LeaveService leave;
    private final HrRepository hr;
    private final JdbcClient jdbc;
    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final IdempotencyService idempotency;
    private final IdentityRepository identities;
    private final AuditService audit;
    private final ContractSchemas schemas;
    private final Clock clock;
    private final TransactionTemplate tx;

    public AgentLeaveService(LeaveService leave, HrRepository hr, JdbcClient jdbc, AgentJobRepository jobs,
            AgentEventService events, IdempotencyService idempotency, IdentityRepository identities,
            AuditService audit, ContractSchemas schemas, Clock clock, PlatformTransactionManager txManager) {
        this.leave = leave;
        this.hr = hr;
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.events = events;
        this.idempotency = idempotency;
        this.identities = identities;
        this.audit = audit;
        this.schemas = schemas;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    /** True when the draft was created by an agent job (it is then confirmed through {@link #confirm}). */
    @Transactional(readOnly = true)
    public boolean isAgentDraft(CurrentUser user, UUID draftId) {
        return hr.leave(user.tenantId(), draftId, false)
                .filter(l -> user.employeeId() != null && l.employeeId().equals(user.employeeId()))
                .map(l -> l.agentJobId() != null).orElse(false);
    }

    // ---------------------------------------------------------------------------------------------------------
    // 1. the employee confirms (REST, real user JWT) -> job confirmation + re-queue (202)
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Explicit confirmation of an agent draft. A chat message such as "確認" never reaches this method: only this
     * authenticated call with the draft version and an Idempotency-Key creates a confirmation. The draft
     * is re-validated; if the rules fail the call is rejected (422) and the job keeps waiting.
     */
    @Transactional
    public Map<String, Object> confirm(CurrentUser user, UUID draftId, long version, UUID idempotencyKey) {
        EmployeeContext emp = leave.requireEmployee(user);
        LeaveRow draft = hr.leave(user.tenantId(), draftId, true)
                .filter(l -> l.employeeId().equals(emp.id()) && l.agentJobId() != null)
                .orElseThrow(ApiException::notFound);
        String requestHash = IdempotencyService.hash(draftId, version);
        Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(),
                LeaveService.CONFIRM_SCOPE, idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (!"DRAFT".equals(draft.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "Only drafts can be confirmed");
        }
        if (draft.version() != version) {
            throw ApiException.versionConflict();
        }
        JobRow job = jobs.lock(user.tenantId(), draft.agentJobId()).orElseThrow(ApiException::notFound);
        if (!job.actorId().equals(user.userId()) || job.status() != JobStatus.WAITING_USER_CONFIRMATION
                || !draftId.equals(job.waitResourceId())) {
            // e.g. the worker has not paused yet, or the job already ended: nothing may be submitted
            throw new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_NOT_EXPECTED",
                    "This draft is not waiting for confirmation");
        }
        if (job.waitExpiresAt() == null || !job.waitExpiresAt().toInstant().isAfter(clock.instant())) {
            throw new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_EXPIRED", "The confirmation window has ended");
        }
        LeaveRules.Result r = leave.evaluate(user.tenantId(), emp, draft.leaveType(), draft.startDate(),
                draft.endDate(), draftId);
        if (!r.valid() || r.workingDays() != draft.workingDays()) {
            throw LeaveService.validationFailed(r.valid()
                    ? new LeaveRules.Result(r.workingDays(), r.availableBefore(), r.availableAfter(),
                            List.of("DRAFT_OUTDATED"))
                    : r);
        }
        if (job.resumeJson() != null || confirmationOf(user.tenantId(), job.id())) {
            throw confirmationAlreadyRecorded();
        }
        UUID confirmationId;
        try {
            confirmationId = jdbc.sql("""
                    INSERT INTO job_confirmations (tenant_id, job_id, actor_id, resource_type, resource_id,
                                                   resource_version, content_hash, idempotency_key)
                    VALUES (:t, :j, :a, 'LEAVE_REQUEST', :r, :v, :h, :k) RETURNING id
                    """)
                    .param("t", user.tenantId()).param("j", job.id()).param("a", user.userId()).param("r", draftId)
                    .param("v", draft.version()).param("h", LeaveService.contentHash(draft))
                    .param("k", idempotencyKey)
                    .query(UUID.class).single();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // uq_job_confirmations_job: a job is confirmed at most once
            throw confirmationAlreadyRecorded();
        }
        Map<String, Object> resume = new LinkedHashMap<>();
        resume.put("kind", "USER_CONFIRMATION");
        resume.put("approvalId", confirmationId.toString());
        resume.put("decision", "CONFIRMED");
        resume.put("idempotencyKey", idempotencyKey.toString());
        if (!jobs.requeueWaiting(user.tenantId(), job.id(), JobStatus.WAITING_USER_CONFIRMATION, draftId,
                schemas.mapper().writeValueAsString(resume))) {
            throw new IllegalStateException("locked waiting job changed during confirm");
        }
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "LEAVE_CONFIRM", "LEAVE_REQUEST", draftId,
                "SUCCESS", null, Map.of("agentJobId", job.id().toString(), "confirmationId",
                        confirmationId.toString(), "workingDays", draft.workingDays())));
        Map<String, Object> response = Map.of("jobId", job.id().toString());
        idempotency.save(user.tenantId(), user.userId(), LeaveService.CONFIRM_SCOPE, idempotencyKey, requestHash,
                draftId, response);
        return response;
    }

    private boolean confirmationOf(UUID tenantId, UUID jobId) {
        return jdbc.sql("SELECT count(*) FROM job_confirmations WHERE tenant_id = :t AND job_id = :j")
                .param("t", tenantId).param("j", jobId).query(Long.class).single() > 0;
    }

    private static ApiException confirmationAlreadyRecorded() {
        return new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_ALREADY_RECORDED",
                "This request has already been confirmed");
    }

    // ---------------------------------------------------------------------------------------------------------
    // 2. the resumed worker finalizes (internal API, fenced) -> same submit path as a manual confirm
    // ---------------------------------------------------------------------------------------------------------

    /**
     * SUBMIT_LEAVE controlled action of a resumed job (ADR-017). Only the current execution can call it, only for
     * the confirmation recorded for this job, actor and draft, and only with the key the employee confirmed with.
     * A repeated call (worker retry, crash after commit) replays: the days are reserved exactly once.
     */
    @Transactional
    public Map<String, Object> finalizeLeave(UUID jobId, UUID leaseToken, long executionVersion, UUID draftId,
            UUID confirmationId, UUID idempotencyKey) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(AgentLeaveService::leaseLost);
        JsonNode resume = job.resumeJson() == null ? null : schemas.mapper().readTree(job.resumeJson());
        String resumeKind = resume == null ? "" : resume.path("kind").asString("");
        // A submit whose response was lost can be re-run after the manager already decided (re-review R3): the
        // job then resumes with MANAGER_DECISION and the call may only replay, never submit.
        boolean replayOnly = "MANAGER_DECISION".equals(resumeKind);
        if (!replayOnly && (!"USER_CONFIRMATION".equals(resumeKind)
                || !confirmationId.toString().equals(resume.path("approvalId").asString(""))
                || !idempotencyKey.toString().equals(resume.path("idempotencyKey").asString("")))) {
            throw new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_MISMATCH",
                    "This execution has no matching user confirmation");
        }
        Confirmation c = jdbc.sql("""
                SELECT actor_id, resource_id, resource_version, content_hash, idempotency_key, consumed_at
                  FROM job_confirmations WHERE tenant_id = :t AND id = :id AND job_id = :j
                """).param("t", job.tenantId()).param("id", confirmationId).param("j", job.id())
                .query((rs, n) -> new Confirmation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getLong(3), rs.getString(4), rs.getObject(5, UUID.class),
                        rs.getObject(6, OffsetDateTime.class)))
                .optional()
                .filter(x -> x.actorId().equals(job.actorId()) && x.resourceId().equals(draftId)
                        && x.idempotencyKey().equals(idempotencyKey))
                .filter(x -> !replayOnly || x.consumedAt() != null)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_MISMATCH",
                        "This execution has no matching user confirmation"));
        CurrentUser actor = identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED",
                        "The account is no longer allowed to run this request"));
        EmployeeContext emp = leave.requireEmployee(actor);
        LeaveRow draft = hr.leave(job.tenantId(), draftId, true)
                .filter(l -> job.id().equals(l.agentJobId()) && l.employeeId().equals(emp.id()))
                .orElseThrow(ApiException::notFound);
        // lock order leave -> job; the execution must still own the job when the reservation happens
        jobs.lock(job.tenantId(), job.id()).orElseThrow(AgentLeaveService::leaseLost);
        jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(AgentLeaveService::leaseLost);
        if (replayOnly && (!idempotencyKey.equals(draft.idempotencyKey()) || "DRAFT".equals(draft.status()))) {
            throw new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_MISMATCH",
                    "This execution has no matching user confirmation");
        }
        if (!"DRAFT".equals(draft.status())) {
            if (idempotencyKey.equals(draft.idempotencyKey())) {
                // already submitted by an earlier attempt of this resume: replay the current business state
                // (the manager may have decided meanwhile, review), never reserve again
                return finalizeResponse(draft.id(), draft.status(), latestApproval(job.tenantId(), draft.id()),
                        draft.workingDays(), true, List.of());
            }
            if ("CANCELLED".equals(draft.status()) && c.consumedAt() != null) {
                return finalizeResponse(draft.id(), "CANCELLED", null, draft.workingDays(), true,
                        cancelledViolations(draft));
            }
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The draft can no longer be submitted");
        }
        if (draft.version() != c.resourceVersion() || !LeaveService.contentHash(draft).equals(c.contentHash())) {
            throw new ApiException(HttpStatus.CONFLICT, "CONFIRMATION_STALE",
                    "The draft changed after it was confirmed");
        }
        LeaveService.Submitted s = leave.submitLocked(actor, emp, draft, idempotencyKey);
        jdbc.sql("UPDATE job_confirmations SET consumed_at = now() WHERE tenant_id = :t AND id = :id")
                .param("t", job.tenantId()).param("id", confirmationId).update();
        if (s.approvalId() == null) {
            // rules no longer pass at submission time (e.g. balance used elsewhere): cancel, reserve nothing
            jdbc.sql("""
                    UPDATE leave_requests SET status = 'CANCELLED', decision_reason = :r, updated_at = now(),
                           version = version + 1
                     WHERE tenant_id = :t AND id = :id AND status = 'DRAFT'
                    """).param("r", reason(s.rules().violations())).param("t", job.tenantId())
                    .param("id", draft.id()).update();
            audit.record(AuditEntry.user(job.tenantId(), job.actorId(), "LEAVE_SUBMIT", "LEAVE_REQUEST", draft.id(),
                    "DENIED", "LEAVE_VALIDATION_FAILED", Map.of("violations", s.rules().violations(),
                            "agentJobId", job.id().toString())));
            return finalizeResponse(draft.id(), "CANCELLED", null, s.rules().workingDays(), false,
                    s.rules().violations());
        }
        return finalizeResponse(draft.id(), "PENDING_APPROVAL", s.approvalId(), s.rules().workingDays(), false,
                List.of());
    }

    /** decision_reason prefix of a confirmed draft whose rules failed at submission (nothing was reserved). */
    public static final String SUBMIT_REJECTED = "SUBMIT_REJECTED:";
    private static final String VIOLATION_PREFIX = SUBMIT_REJECTED;

    private static String reason(List<String> violations) {
        String r = VIOLATION_PREFIX + String.join(",", violations);
        return r.length() > 500 ? r.substring(0, 500) : r;
    }

    private static List<String> cancelledViolations(LeaveRow draft) {
        String r = draft.decisionReason();
        if (r == null || !r.startsWith(VIOLATION_PREFIX)) {
            return List.of();
        }
        return List.of(r.substring(VIOLATION_PREFIX.length()).split(","));
    }

    private UUID latestApproval(UUID tenantId, UUID leaveId) {
        return jdbc.sql("""
                SELECT id FROM approval_requests WHERE tenant_id = :t AND resource_type = 'LEAVE_REQUEST'
                   AND resource_id = :r ORDER BY created_at DESC, id LIMIT 1
                """).param("t", tenantId).param("r", leaveId).query(UUID.class).optional().orElse(null);
    }

    private static Map<String, Object> finalizeResponse(UUID requestId, String status, UUID approvalId,
            int workingDays, boolean replayed, List<String> violations) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", requestId.toString());
        m.put("status", status);
        m.put("approvalId", approvalId == null ? null : approvalId.toString());
        m.put("workingDays", workingDays);
        m.put("replayed", replayed);
        m.put("violations", violations);
        return m;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 3. the graph pauses (internal API, fenced) -> WAITING_* or, if the human already decided, RESUMING
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Verifies a pending (WAITING_*) result against the locked business rows and pauses the job. The caller has
     * schema-validated the result and checked its shape. Facts that do not match fail the job (violations).
     */
    public SuspendResult suspend(JobRow job, CurrentUser actor, String waitFor, UUID resourceId, JsonNode result) {
        return tx.execute(status -> {
            SuspendResult r = "USER_CONFIRMATION".equals(waitFor)
                    ? suspendForConfirmation(job, actor, resourceId, result)
                    : suspendForApproval(job, actor, resourceId, result);
            if (r.violations().isEmpty()) {
                audit.record(new AuditEntry(job.tenantId(), job.actorId(), "AGENT", "AGENT_JOB_SUSPEND", "AGENT_JOB",
                        job.id(), "SUCCESS", null, Map.of("waitFor", waitFor, "outcome", r.outcome().name(),
                                "resourceId", resourceId.toString())));
            }
            return r;
        });
    }

    private SuspendResult suspendForConfirmation(JobRow job, CurrentUser actor, UUID draftId, JsonNode result) {
        JsonNode data = result.path("data");
        Optional<LeaveRow> locked = hr.leave(job.tenantId(), draftId, true);
        if (locked.isEmpty() || !job.id().equals(locked.get().agentJobId())
                || !locked.get().employeeId().equals(actor.employeeId())) {
            return SuspendResult.rejected("FACT_NOT_FOUND");
        }
        LeaveRow draft = locked.get();
        if (!"DRAFT".equals(draft.status())) {
            return SuspendResult.rejected("DRAFT_NOT_PENDING");
        }
        if (job.resumeJson() != null || confirmationOf(job.tenantId(), job.id())) {
            // the employee already confirmed: pausing for confirmation again would strand the confirmed draft
            return SuspendResult.rejected("CONFIRMATION_ALREADY_RECORDED");
        }
        BalanceRow balance = hr.balance(job.tenantId(), draft.employeeId(), draft.startDate().getYear(), false)
                .orElse(null);
        if (balance == null || data.path("draftVersion").asLong(-1) != draft.version()
                || !draft.leaveType().equals(data.path("leaveType").asString(""))
                || !draft.startDate().toString().equals(data.path("startDate").asString(""))
                || !draft.endDate().toString().equals(data.path("endDate").asString(""))
                || data.path("workingDays").asInt(-1) != draft.workingDays()
                || data.path("availableDaysBefore").asInt(Integer.MIN_VALUE) != balance.available()
                || data.path("availableDaysAfter").asInt(Integer.MIN_VALUE) != balance.available() - draft.workingDays()) {
            return SuspendResult.rejected("FACT_MISMATCH");
        }
        OffsetDateTime expires = OffsetDateTime.ofInstant(clock.instant().plus(leave.approvalTtl()), ZoneOffset.UTC);
        if (!jobs.suspend(job.id(), job.leaseToken(), job.executionVersion(), JobStatus.WAITING_USER_CONFIRMATION,
                "USER_CONFIRMATION", draftId, expires, schemas.mapper().writeValueAsString(result), null)) {
            throw leaseLost();
        }
        events.append(job.tenantId(), job.id(), "approval_required", approvalEvent("USER_CONFIRMATION", draftId, null,
                "年假草稿：%s 至 %s，共 %d 個工作天，批核後尚餘 %d 日。請按「確認提交」交給直屬經理審批。"
                        .formatted(draft.startDate(), draft.endDate(), draft.workingDays(),
                                balance.available() - draft.workingDays()), expires));
        return new SuspendResult(SuspendOutcome.WAITING, List.of());
    }

    private SuspendResult suspendForApproval(JobRow job, CurrentUser actor, UUID requestId, JsonNode result) {
        JsonNode data = result.path("data");
        Optional<LeaveRow> locked = hr.leave(job.tenantId(), requestId, true);
        if (locked.isEmpty() || !job.id().equals(locked.get().agentJobId())
                || !locked.get().employeeId().equals(actor.employeeId())) {
            return SuspendResult.rejected("FACT_NOT_FOUND");
        }
        LeaveRow req = locked.get();
        if ("DRAFT".equals(req.status())
                || !req.startDate().toString().equals(data.path("startDate").asString(""))
                || !req.endDate().toString().equals(data.path("endDate").asString(""))
                || data.path("requestedDays").asInt(-1) != req.workingDays()) {
            return SuspendResult.rejected("FACT_MISMATCH");
        }
        Optional<Approval> approval = jdbc.sql("""
                SELECT id, status, expires_at FROM approval_requests
                 WHERE tenant_id = :t AND resource_type = 'LEAVE_REQUEST' AND resource_id = :r
                 ORDER BY created_at DESC, id LIMIT 1 FOR UPDATE
                """).param("t", job.tenantId()).param("r", requestId)
                .query((rs, n) -> new Approval(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class)))
                .optional();
        if (approval.isEmpty()) {
            return SuspendResult.rejected("FACT_NOT_FOUND");
        }
        Approval a = approval.get();
        String pending = schemas.mapper().writeValueAsString(result);
        switch (a.status()) {
            case "PENDING" -> {
                if (!jobs.suspend(job.id(), job.leaseToken(), job.executionVersion(), JobStatus.WAITING_APPROVAL,
                        "MANAGER_APPROVAL", requestId, a.expiresAt(), pending, null)) {
                    throw leaseLost();
                }
                events.append(job.tenantId(), job.id(), "approval_required", approvalEvent("MANAGER_APPROVAL",
                        requestId, a.id(), "年假申請 %s 至 %s（共 %d 個工作天）已提交，正等待直屬經理審批。"
                                .formatted(req.startDate(), req.endDate(), req.workingDays()), a.expiresAt()));
                return new SuspendResult(SuspendOutcome.WAITING, List.of());
            }
            case "APPROVED", "REJECTED" -> {
                // the manager was faster than the worker: resume at once with the recorded decision
                Map<String, Object> resume = new LinkedHashMap<>();
                resume.put("kind", "MANAGER_DECISION");
                resume.put("approvalId", a.id().toString());
                resume.put("decision", a.status());
                resume.put("idempotencyKey", null);
                if (!jobs.suspend(job.id(), job.leaseToken(), job.executionVersion(), JobStatus.WAITING_APPROVAL,
                        "MANAGER_APPROVAL", requestId, a.expiresAt(), pending,
                        schemas.mapper().writeValueAsString(resume))) {
                    throw leaseLost();
                }
                return new SuspendResult(SuspendOutcome.RESUMING, List.of());
            }
            default -> {
                // CANCELLED by the employee or EXPIRED: nothing to wait for
                boolean expired = "EXPIRED".equals(a.status());
                JobStatus terminal = expired ? JobStatus.EXPIRED : JobStatus.CANCELLED;
                String code = expired ? "APPROVAL_EXPIRED" : null;
                if (!jobs.endFenced(job.id(), job.leaseToken(), job.executionVersion(), terminal, code)) {
                    throw leaseLost();
                }
                if (code != null) {
                    events.append(job.tenantId(), job.id(), "error", Map.of("errorCode", code,
                            "safeMessage", JobLeaseService.safeMessage(code)));
                }
                events.append(job.tenantId(), job.id(), "completed", completed(job.id(),
                        expired ? "FAILED" : "CANCELLED"));
                return new SuspendResult(SuspendOutcome.ENDED, List.of());
            }
        }
    }

    private static Map<String, Object> approvalEvent(String kind, UUID resourceId, UUID approvalId, String summary,
            OffsetDateTime expiresAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("resourceId", resourceId.toString());
        m.put("approvalId", approvalId == null ? null : approvalId.toString());
        m.put("summary", summary);
        m.put("expiresAt", expiresAt.withOffsetSameInstant(ZoneOffset.UTC).toInstant().toString());
        return m;
    }

    static Map<String, Object> completed(UUID jobId, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("resultRef", "agent-job:" + jobId);
        m.put("jobId", jobId.toString());
        m.put("outcome", outcome);
        return m;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 4. confirmation window over -> job EXPIRED, draft CANCELLED (nothing was reserved)
    // ---------------------------------------------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${peoplemind.agent.recovery-interval-millis:15000}",
            initialDelayString = "${peoplemind.agent.recovery-interval-millis:15000}")
    public void expireConfirmationsSweep() {
        expireConfirmations();
    }

    public int expireConfirmations() {
        int expired = 0;
        for (AgentJobRepository.Waiting w : jobs.expiredConfirmations(100)) {
            try {
                Boolean done = tx.execute(s -> expireOne(w));
                if (Boolean.TRUE.equals(done)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("confirmation expiry failed jobId={} type={}", w.jobId(), e.getClass().getSimpleName());
            }
        }
        return expired;
    }

    private boolean expireOne(AgentJobRepository.Waiting w) {
        Optional<LeaveRow> draft = w.resourceId() == null ? Optional.empty()
                : hr.leave(w.tenantId(), w.resourceId(), true);
        Optional<JobRow> job = jobs.lock(w.tenantId(), w.jobId());
        if (job.isEmpty() || job.get().status() != JobStatus.WAITING_USER_CONFIRMATION
                || job.get().waitExpiresAt() == null || job.get().waitExpiresAt().toInstant().isAfter(clock.instant())) {
            return false;
        }
        if (!jobs.endWaiting(w.tenantId(), w.jobId(), JobStatus.WAITING_USER_CONFIRMATION, JobStatus.EXPIRED,
                "CONFIRMATION_EXPIRED")) {
            return false;
        }
        if (draft.isPresent() && "DRAFT".equals(draft.get().status()) && w.jobId().equals(draft.get().agentJobId())) {
            jdbc.sql("""
                    UPDATE leave_requests SET status = 'CANCELLED', decision_reason = 'CONFIRMATION_EXPIRED',
                           updated_at = now(), version = version + 1
                     WHERE tenant_id = :t AND id = :id AND status = 'DRAFT'
                    """).param("t", w.tenantId()).param("id", draft.get().id()).update();
        }
        events.append(w.tenantId(), w.jobId(), "error", Map.of("errorCode", "CONFIRMATION_EXPIRED",
                "safeMessage", JobLeaseService.safeMessage("CONFIRMATION_EXPIRED")));
        events.append(w.tenantId(), w.jobId(), "completed", completed(w.jobId(), "FAILED"));
        audit.record(AuditEntry.system(w.tenantId(), "AGENT_JOB_CONFIRMATION_EXPIRE", "AGENT_JOB", w.jobId(),
                Map.of("draftId", String.valueOf(w.resourceId()))));
        return true;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 5. a leave job failed -> business state and job state must not diverge
    // ---------------------------------------------------------------------------------------------------------

    public enum Reconciled { NONE, PARKED, COMPLETED }

    /**
     * Called right after any terminal failure of an HR job (worker /fail, rejected result, lease recovery,
     * expiry). The leave the job created decides what the job means for the employee:
     * <ul>
     *   <li>DRAFT (never confirmed, or confirmed but not yet submitted): cancelled - nothing was reserved, the
     *       employee can start a new application; the job stays FAILED.</li>
     *   <li>PENDING_APPROVAL (submitted): the job waits for the manager again (WAITING_APPROVAL) with a pending
     *       result Spring renders from the request - it never reports FAILED next to a live request.</li>
     *   <li>APPROVED / REJECTED (decided): the job SUCCEEDS with a Spring-rendered COMPLETED result.</li>
     * </ul>
     * Spring-rendered results contain only business facts read in this transaction and pass the same contract
     * validation as worker results. Any error leaves the job FAILED (fail closed); so does a revoked actor
     * ({@code mayRevive == false}: drafts are still cancelled).
     */
    /**
     * Safety net for {@link #reconcileFailedJob} (re-review R1): the failure commits before the reconciliation
     * runs, so a crash or an error in between would leave the original divergence. The sweep finds failed HR
     * jobs whose own leave request still needs reconciling and runs the same idempotent reconciliation. A
     * revoked actor's job ({@code ACTOR_NOT_AUTHORIZED}) is only considered for its draft.
     */
    @Scheduled(fixedDelayString = "${peoplemind.agent.recovery-interval-millis:15000}",
            initialDelayString = "${peoplemind.agent.recovery-interval-millis:15000}")
    public void reconcileSweep() {
        // the in-line reconciliation runs right after the failure; the sweep leaves it a minute so the two never
        // race over which events to emit
        reconcileStranded(60);
    }

    /** Returns the number of stranded jobs it reconciled (attempts; each one is idempotent). */
    public int reconcileStranded(int settleSeconds) {
        record Stranded(UUID tenantId, UUID jobId, String errorCode) {
        }
        List<Stranded> stranded = jdbc.sql("""
                SELECT j.tenant_id, j.id, j.error_code FROM agent_jobs j
                  JOIN leave_requests l ON l.tenant_id = j.tenant_id AND l.agent_job_id = j.id
                 WHERE j.job_type = 'HR_AGENT' AND j.status IN ('FAILED', 'EXPIRED')
                   AND (l.status = 'DRAFT'
                        OR (j.error_code IS DISTINCT FROM 'ACTOR_NOT_AUTHORIZED'
                            AND (l.status IN ('APPROVED', 'REJECTED')
                                 OR (l.status = 'PENDING_APPROVAL' AND EXISTS (
                                        SELECT 1 FROM approval_requests a
                                         WHERE a.tenant_id = l.tenant_id AND a.resource_type = 'LEAVE_REQUEST'
                                           AND a.resource_id = l.id AND a.status = 'PENDING')))))
                   AND COALESCE(j.completed_at, j.updated_at) <= now() - make_interval(secs => :settle)
                   AND COALESCE(j.completed_at, j.updated_at) > now() - interval '30 days'
                 ORDER BY COALESCE(j.completed_at, j.updated_at) DESC LIMIT 100
                """).param("settle", settleSeconds).query((rs, n) -> new Stranded(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3))).list();
        int done = 0;
        Instant now = Instant.now();
        sweepCoolDown.values().removeIf(until -> until.isBefore(now));
        for (Stranded st : stranded) {
            if (sweepCoolDown.containsKey(st.jobId())) {
                continue; // a row that could not be repaired is retried hourly, never in every run (re-review R8)
            }
            reconcileFailedJob(st.tenantId(), st.jobId(), !"ACTOR_NOT_AUTHORIZED".equals(st.errorCode()));
            if (stillStranded(st.tenantId(), st.jobId(), st.errorCode())) {
                sweepCoolDown.put(st.jobId(), now.plus(Duration.ofHours(1)));
                log.warn("stranded agent leave job could not be reconciled jobId={}; retried in 1 h", st.jobId());
            } else {
                log.info("stranded agent leave job reconciled by the sweep jobId={}", st.jobId());
                done++;
            }
        }
        return done;
    }

    /** Jobs whose reconciliation changed nothing, and until when the sweep leaves them alone. */
    private final Map<UUID, Instant> sweepCoolDown = new java.util.concurrent.ConcurrentHashMap<>();

    /** TEST-ONLY: lets an integration test end the 1 h cool-down without waiting. */
    void clearSweepCoolDownForTest() {
        sweepCoolDown.clear();
    }

    private boolean stillStranded(UUID tenantId, UUID jobId, String errorCode) {
        String job = jdbc.sql("SELECT status FROM agent_jobs WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", jobId).query(String.class).optional().orElse("");
        if (!"FAILED".equals(job) && !"EXPIRED".equals(job)) {
            return false;
        }
        String leave = hr.leaveOfJob(tenantId, jobId, false).map(LeaveRow::status).orElse("");
        return "DRAFT".equals(leave) || !"ACTOR_NOT_AUTHORIZED".equals(errorCode)
                && List.of("PENDING_APPROVAL", "APPROVED", "REJECTED").contains(leave);
    }

    public Reconciled reconcileFailedJob(UUID tenantId, UUID jobId, boolean mayRevive) {
        try {
            Reconciled r = tx.execute(s -> reconcileLocked(tenantId, jobId, mayRevive));
            return r == null ? Reconciled.NONE : r;
        } catch (RuntimeException e) {
            log.warn("leave job reconciliation failed jobId={} type={}", jobId, e.getClass().getSimpleName());
            return Reconciled.NONE;
        }
    }

    private Reconciled reconcileLocked(UUID tenantId, UUID jobId, boolean mayRevive) {
        Optional<LeaveRow> own = hr.leaveOfJob(tenantId, jobId, true);
        if (own.isEmpty()) {
            return Reconciled.NONE;
        }
        LeaveRow l = own.get();
        Optional<Approval> approval = "PENDING_APPROVAL".equals(l.status())
                ? latestApprovalLocked(tenantId, l.id()) : Optional.empty();
        JobRow job = jobs.lock(tenantId, jobId).orElse(null);
        if (job == null || job.jobType() != com.peoplemind.ai.job.JobType.HR_AGENT
                || (job.status() != JobStatus.FAILED && job.status() != JobStatus.EXPIRED)) {
            return Reconciled.NONE;
        }
        switch (l.status()) {
            case "DRAFT" -> {
                jdbc.sql("""
                        UPDATE leave_requests SET status = 'CANCELLED', decision_reason = 'AGENT_JOB_FAILED',
                               updated_at = now(), version = version + 1
                         WHERE tenant_id = :t AND id = :id AND status = 'DRAFT'
                        """).param("t", tenantId).param("id", l.id()).update();
                audit.record(AuditEntry.system(tenantId, "AGENT_LEAVE_RECONCILE", "LEAVE_REQUEST", l.id(),
                        Map.of("agentJobId", jobId.toString(), "action", "DRAFT_CANCELLED",
                                "jobErrorCode", String.valueOf(job.errorCode()))));
                return Reconciled.NONE;
            }
            case "PENDING_APPROVAL" -> {
                if (!mayRevive || approval.isEmpty() || !"PENDING".equals(approval.get().status())) {
                    return Reconciled.NONE;
                }
                Approval a = approval.get();
                Map<String, Object> pending = statusResult(l, "WAITING_APPROVAL", waitingApprovalMessage(l), true);
                String json = validResultJson(pending);
                if (json == null || !jobs.parkFailedForApproval(tenantId, jobId, l.id(), a.expiresAt(), json)) {
                    return Reconciled.NONE;
                }
                events.append(tenantId, jobId, "approval_required", approvalEvent("MANAGER_APPROVAL", l.id(),
                        a.id(), "年假申請 %s 至 %s（共 %d 個工作天）已提交，正等待直屬經理審批。"
                                .formatted(l.startDate(), l.endDate(), l.workingDays()), a.expiresAt()));
                audit.record(AuditEntry.system(tenantId, "AGENT_LEAVE_RECONCILE", "AGENT_JOB", jobId,
                        Map.of("leaveRequestId", l.id().toString(), "action", "WAITING_APPROVAL",
                                "jobErrorCode", String.valueOf(job.errorCode()))));
                return Reconciled.PARKED;
            }
            case "APPROVED", "REJECTED" -> {
                if (!mayRevive) {
                    return Reconciled.NONE;
                }
                Map<String, Object> done = statusResult(l, "COMPLETED", decisionMessage(l), false);
                String json = validResultJson(done);
                if (json == null || !jobs.completeFailedFromBusinessState(tenantId, jobId, json)) {
                    return Reconciled.NONE;
                }
                events.append(tenantId, jobId, "completed", completed(jobId, "SUCCEEDED"));
                audit.record(AuditEntry.system(tenantId, "AGENT_LEAVE_RECONCILE", "AGENT_JOB", jobId,
                        Map.of("leaveRequestId", l.id().toString(), "action", "COMPLETED_FROM_BUSINESS_STATE",
                                "jobErrorCode", String.valueOf(job.errorCode()))));
                return Reconciled.COMPLETED;
            }
            default -> {
                return Reconciled.NONE;
            }
        }
    }

    private Optional<Approval> latestApprovalLocked(UUID tenantId, UUID requestId) {
        return jdbc.sql("""
                SELECT id, status, expires_at FROM approval_requests
                 WHERE tenant_id = :t AND resource_type = 'LEAVE_REQUEST' AND resource_id = :r
                 ORDER BY created_at DESC, id LIMIT 1 FOR UPDATE
                """).param("t", tenantId).param("r", requestId)
                .query((rs, n) -> new Approval(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class)))
                .optional();
    }

    private String validResultJson(Map<String, Object> result) {
        JsonNode node = schemas.mapper().valueToTree(result);
        if (!schemas.validateAgentResult(node).isEmpty()) {
            return null;
        }
        return schemas.mapper().writeValueAsString(node);
    }

    private static Map<String, Object> statusResult(LeaveRow l, String status, String message,
            boolean requiresApproval) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "LEAVE_STATUS");
        data.put("requestId", l.id().toString());
        data.put("status", l.status());
        data.put("startDate", l.startDate().toString());
        data.put("endDate", l.endDate().toString());
        data.put("requestedDays", l.workingDays());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("schemaVersion", "1.1");
        r.put("intent", "LEAVE_APPLICATION");
        r.put("status", status);
        r.put("message", message);
        r.put("data", data);
        r.put("citations", List.of());
        r.put("requiresApproval", requiresApproval);
        r.put("warnings", List.of());
        return r;
    }

    /** Same wording as the agent's waiting_approval_message (agent-service hr_graph.py). */
    static String waitingApprovalMessage(LeaveRow l) {
        return "已提交請假申請 %s（%s 至 %s，共 %d 個工作天），已預留相關日數，正等待直屬經理審批。"
                .formatted(l.id(), l.startDate(), l.endDate(), l.workingDays());
    }

    /** Same wording as the agent's decision_message (agent-service hr_graph.py). */
    static String decisionMessage(LeaveRow l) {
        String verdict = switch (l.status()) {
            case "APPROVED" -> "經理已批核，假期已從年假餘額扣除";
            case "REJECTED" -> "經理已拒絕，預留的日數已退回";
            default -> "申請已取消，預留的日數已退回";
        };
        return "請假申請 %s（%s 至 %s，共 %d 個工作天）：%s。"
                .formatted(l.id(), l.startDate(), l.endDate(), l.workingDays(), verdict);
    }

    static ApiException leaseLost() {
        return new ApiException(HttpStatus.CONFLICT, "LEASE_LOST",
                "This execution no longer owns the job (lease expired, cancelled or superseded)");
    }

    private record Confirmation(UUID actorId, UUID resourceId, long resourceVersion, String contentHash,
            UUID idempotencyKey, OffsetDateTime consumedAt) {
    }

    private record Approval(UUID id, String status, OffsetDateTime expiresAt) {
    }

}
