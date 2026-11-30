package com.peoplemind.ai.job;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.job.AgentJobRepository.JobRow;
import com.peoplemind.ai.mcp.security.DelegationTokenService;
import com.peoplemind.ai.observability.AiMetrics;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Worker side of the agent-job lifecycle: claim, heartbeat, delegation-token refresh, complete and
 * fail - all fenced by lease token + execution version - plus the lease-recovery sweep. Spring is the only writer
 * of job state and job events; the worker only proposes a result, which is schema-validated and business-verified
 * here before it is stored.
 */
@Service
public class JobLeaseService {

    private static final Logger log = LoggerFactory.getLogger(JobLeaseService.class);

    /** Error codes the worker may report; anything else is stored as AGENT_INTERNAL_ERROR. */
    static final Map<String, String> WORKER_ERRORS = Map.ofEntries(
            Map.entry("STRUCTURED_OUTPUT_INVALID", "The assistant could not produce a valid answer"),
            Map.entry("MODEL_UNAVAILABLE", "The AI model is temporarily unavailable"),
            Map.entry("TOOL_FAILED", "A required system lookup failed"),
            Map.entry("TOOL_LIMIT_EXCEEDED", "The request needed too many steps and was stopped"),
            Map.entry("NODE_LIMIT_EXCEEDED", "The request needed too many steps and was stopped"),
            Map.entry("MCP_UNAVAILABLE", "The internal tool service is temporarily unavailable"),
            Map.entry("CHECKPOINT_MISSING", "The saved progress of this request is no longer available"),
            Map.entry("REPORT_VALIDATION_FAILED", "The report narrative did not match the calculated figures"),
            Map.entry("REPORT_NOT_PERMITTED", "You are not allowed to generate this report"),
            Map.entry("AGENT_INTERNAL_ERROR", "The assistant failed unexpectedly"));

    static final Map<String, String> SERVER_ERRORS = Map.ofEntries(
            Map.entry("ACTOR_NOT_AUTHORIZED", "The account is no longer allowed to run this request"),
            Map.entry("RESULT_VALIDATION_FAILED", "The answer could not be verified against the HR records"),
            Map.entry("EXECUTION_TIMEOUT", "The request took too long and was stopped"),
            Map.entry("MAX_ATTEMPTS_EXCEEDED", "The request failed after several attempts"),
            Map.entry("NO_WORKER_AVAILABLE", "No assistant worker picked up the request in time"),
            Map.entry("LEASE_EXPIRED", "The assistant worker stopped responding; the request was re-queued"),
            Map.entry("CONFIRMATION_EXPIRED", "The leave draft was not confirmed in time and has been cancelled"),
            Map.entry("APPROVAL_EXPIRED", "The approver did not decide in time; the request was cancelled"),
            Map.entry("NO_APPROVER", "No independent HR Manager is available to approve this report"));

    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final IdentityRepository identities;
    private final DelegationTokenService tokens;
    private final ContractSchemas schemas;
    private final AgentResultVerifier verifier;
    private final AuditService audit;
    private final AgentProperties props;
    private final BusinessClock businessClock;
    private final com.peoplemind.ai.hr.AgentLeaveService agentLeave;
    private final com.peoplemind.ai.report.ReportAgentService reportAgent;
    private final JobReconciliation reconciliation;

    private final AiMetrics metrics;

    public JobLeaseService(AgentJobRepository jobs, AgentEventService events, IdentityRepository identities,
            DelegationTokenService tokens, ContractSchemas schemas, AgentResultVerifier verifier, AuditService audit,
            AgentProperties props, BusinessClock businessClock, com.peoplemind.ai.hr.AgentLeaveService agentLeave,
            com.peoplemind.ai.report.ReportAgentService reportAgent, JobReconciliation reconciliation,
            AiMetrics metrics) {
        this.metrics = metrics;
        this.jobs = jobs;
        this.events = events;
        this.identities = identities;
        this.tokens = tokens;
        this.schemas = schemas;
        this.verifier = verifier;
        this.audit = audit;
        this.props = props;
        this.businessClock = businessClock;
        this.agentLeave = agentLeave;
        this.reportAgent = reportAgent;
        this.reconciliation = reconciliation;
    }

    /**
     * Claims the next job, re-checks the actor (a disabled user's queued jobs fail instead of running) and issues
     * the execution-bound delegation token. Empty when nothing is claimable.
     */
    public Optional<Map<String, Object>> claim() {
        for (int i = 0; i < 5; i++) {
            Optional<AgentJobRepository.Claimed> claimed = jobs.claimNext(UUID.randomUUID(), props.leaseSeconds());
            if (claimed.isEmpty()) {
                return Optional.empty();
            }
            JobRow job = claimed.get().job();
            if (claimed.get().leaseExpired()) {
                // the previous worker died or hung: its lease lapsed and this claim takes the job over.
                // Counted here because a polling worker usually reclaims the job before the sweep sees it
                metrics.jobRecovery(job.jobType().name(), "RECLAIMED", "LEASE_EXPIRED");
                audit.record(AuditEntry.system(job.tenantId(), "AGENT_JOB_RECOVERY", "AGENT_JOB", job.id(),
                        Map.of("status", "RECLAIMED", "errorCode", "LEASE_EXPIRED")));
            }
            Optional<CurrentUser> actor = identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null);
            if (actor.isEmpty()) {
                if (jobs.failRunning(job.id(), job.executionVersion(), "ACTOR_NOT_AUTHORIZED")) {
                    emitFailure(job.tenantId(), job.id(), "ACTOR_NOT_AUTHORIZED");
                }
                audit.record(new AuditEntry(job.tenantId(), job.actorId(), "SERVICE", "AGENT_JOB_CLAIM", "AGENT_JOB",
                        job.id(), "DENIED", "ACTOR_NOT_AUTHORIZED", Map.of()));
                continue;
            }
            DelegationTokenService.IssuedToken token = tokens.issue(job.id(), job.tenantId(), job.actorId(),
                    job.executionVersion(), scopes(job));
            Map<String, Object> payload = claimPayload(job, token);
            List<String> invalid = schemas.validateAgentJobClaim(schemas.mapper().valueToTree(payload));
            if (!invalid.isEmpty()) {
                // stored input that does not satisfy the contract: never hand it to the worker
                log.error("agent job {} claim payload violates the contract: {}", job.id(), invalid);
                if (jobs.failRunning(job.id(), job.executionVersion(), "AGENT_INTERNAL_ERROR")) {
                    emitFailure(job.tenantId(), job.id(), "AGENT_INTERNAL_ERROR");
                }
                continue;
            }
            audit.record(new AuditEntry(job.tenantId(), job.actorId(), "SERVICE", "AGENT_JOB_CLAIM", "AGENT_JOB",
                    job.id(), "SUCCESS", null, Map.of("attempt", job.attemptCount(),
                            "executionVersion", job.executionVersion())));
            return Optional.of(payload);
        }
        return Optional.empty();
    }

    private Map<String, Object> claimPayload(JobRow job, DelegationTokenService.IssuedToken token) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("jobId", job.id().toString());
        p.put("tenantId", job.tenantId().toString());
        p.put("actorId", job.actorId().toString());
        p.put("jobType", job.jobType().name());
        p.put("status", JobStatus.RUNNING.name());
        p.put("executionVersion", job.executionVersion());
        p.put("leaseToken", job.leaseToken().toString());
        p.put("leaseUntil", iso(job.leaseUntil()));
        p.put("attempt", job.attemptCount());
        p.put("delegationToken", token.token());
        p.put("delegationTokenExpiresAt", token.expiresAt().toString());
        p.put("traceParent", jobs.traceParent(job.id()).orElse(null));
        // the human decision this execution resumes with (ADR-017); null for a fresh run or a crash-resume
        p.put("resume", job.resumeJson() == null ? null : schemas.mapper().readTree(job.resumeJson()));
        p.put("input", schemas.mapper().readTree(job.inputJson()));
        p.put("scopes", scopes(job));
        p.put("context", Map.of("businessDate", businessClock.today().toString(),
                "timezone", businessClock.zone().getId()));
        return p;
    }

    /** Per-intent scopes (ADR-017): leave:draft only for LEAVE_APPLICATION jobs. */
    List<String> scopes(JobRow job) {
        String intent = schemas.mapper().readTree(job.inputJson()).path("intent").asString(null);
        return job.jobType().scopes(intent);
    }

    private static String iso(OffsetDateTime t) {
        return t.withOffsetSameInstant(ZoneOffset.UTC).toInstant().toString();
    }

    public Map<String, Object> heartbeat(UUID jobId, UUID leaseToken, long executionVersion) {
        OffsetDateTime until = jobs.extendLease(jobId, leaseToken, executionVersion, props.leaseSeconds())
                .orElseThrow(JobLeaseService::leaseLost);
        return Map.of("leaseUntil", iso(until));
    }

    /** New delegation token for a still-current execution; permissions are re-read, a disabled actor stops. */
    public Map<String, Object> refreshToken(UUID jobId, UUID leaseToken, long executionVersion) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(JobLeaseService::leaseLost);
        if (identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null).isEmpty()) {
            if (jobs.failRunning(job.id(), job.executionVersion(), "ACTOR_NOT_AUTHORIZED")) {
                emitFailure(job.tenantId(), job.id(), "ACTOR_NOT_AUTHORIZED");
            }
            throw new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED",
                    "The account is no longer allowed to run this request");
        }
        DelegationTokenService.IssuedToken token = tokens.issue(job.id(), job.tenantId(), job.actorId(),
                job.executionVersion(), scopes(job));
        return Map.of("delegationToken", token.token(), "delegationTokenExpiresAt", token.expiresAt().toString());
    }

    /**
     * Stores a proposed result after (1) contract validation and (2) business verification. A result that fails
     * either check fails the job: an invalid or unverifiable answer never reaches the public job API.
     */
    // deliberately not @Transactional: a rejection must persist the FAILED state even though it then throws
    public Map<String, Object> complete(UUID jobId, UUID leaseToken, long executionVersion, JsonNode result) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(JobLeaseService::leaseLost);
        List<String> schemaErrors = result == null ? List.of("missing") : schemas.validateAgentResult(result);
        if (!schemaErrors.isEmpty()) {
            reject(job, "STRUCTURED_OUTPUT_INVALID", Map.of("violations", schemaErrors));
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID",
                    "The result does not match the agent result contract");
        }
        CurrentUser actor = identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null).orElse(null);
        if (actor == null) {
            reject(job, "ACTOR_NOT_AUTHORIZED", Map.of());
            throw new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED",
                    "The account is no longer allowed to run this request");
        }
        List<String> violations = verifier.verify(job, actor, result);
        if (!violations.isEmpty()) {
            reject(job, "RESULT_VALIDATION_FAILED", Map.of("violations", violations));
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RESULT_VALIDATION_FAILED",
                    "The result could not be verified",
                    violations.stream().map(v -> new ApiException.Violation("result", v)).toList());
        }
        String ref = "agent-job:" + job.id();
        if (!jobs.succeed(jobId, leaseToken, executionVersion, schemas.mapper().writeValueAsString(result), ref)) {
            throw leaseLost();
        }
        recordRun(job, "SUCCEEDED");
        events.append(job.tenantId(), job.id(), "completed", completed(job.id(), "SUCCEEDED"));
        audit.record(new AuditEntry(job.tenantId(), job.actorId(), "AGENT", "AGENT_JOB_COMPLETE", "AGENT_JOB",
                job.id(), "SUCCESS", null, Map.of("intent", result.path("intent").asString(),
                        "status", result.path("status").asString())));
        return Map.of("jobId", job.id().toString(), "status", JobStatus.SUCCEEDED.name());
    }

    /**
     * HITL pause (ADR-017): the graph hit an interrupt. The pending result is schema-validated and its shape and
     * facts verified like a final result; then the job waits for the human (or resumes at once if the human has
     * already decided). Nothing here confirms, submits or approves anything.
     */
    // not @Transactional for the same reason as complete(); the business part runs in its own transaction
    public Map<String, Object> suspend(UUID jobId, UUID leaseToken, long executionVersion, String waitFor,
            UUID resourceId, JsonNode result) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(JobLeaseService::leaseLost);
        if (!List.of("USER_CONFIRMATION", "MANAGER_APPROVAL", "REPORT_APPROVAL").contains(String.valueOf(waitFor))
                || resourceId == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "waitFor and resourceId are required");
        }
        List<String> schemaErrors = result == null ? List.of("missing") : schemas.validateAgentResult(result);
        if (!schemaErrors.isEmpty()) {
            reject(job, "STRUCTURED_OUTPUT_INVALID", Map.of("violations", schemaErrors));
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID",
                    "The result does not match the agent result contract");
        }
        CurrentUser actor = identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null).orElse(null);
        if (actor == null) {
            reject(job, "ACTOR_NOT_AUTHORIZED", Map.of());
            throw new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED",
                    "The account is no longer allowed to run this request");
        }
        List<String> violations = new java.util.ArrayList<>(
                verifier.verifyPending(job, actor, result, waitFor, resourceId));
        com.peoplemind.ai.hr.AgentLeaveService.SuspendResult outcome = null;
        if (violations.isEmpty()) {
            outcome = "REPORT_APPROVAL".equals(waitFor) ? reportAgent.suspend(job, actor, resourceId, result)
                    : agentLeave.suspend(job, actor, waitFor, resourceId, result);
            violations.addAll(outcome.violations());
        }
        if (!violations.isEmpty()) {
            // no independent approver is a business outcome, not a model error: report it as such
            String code = violations.contains("NO_APPROVER") ? "NO_APPROVER" : "RESULT_VALIDATION_FAILED";
            reject(job, code, Map.of("violations", violations));
            if ("NO_APPROVER".equals(code)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, safeMessage(code));
            }
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RESULT_VALIDATION_FAILED",
                    "The result could not be verified",
                    violations.stream().map(v -> new ApiException.Violation("result", v)).toList());
        }
        recordRun(job, "SUSPENDED");
        JobStatus next = switch (outcome.outcome()) {
            case WAITING -> "USER_CONFIRMATION".equals(waitFor) ? JobStatus.WAITING_USER_CONFIRMATION
                    : JobStatus.WAITING_APPROVAL;
            case RESUMING -> JobStatus.RESUMING;
            case ENDED -> jobs.findForActor(job.tenantId(), job.actorId(), job.id()).map(JobRow::status)
                    .orElse(JobStatus.CANCELLED);
        };
        return Map.of("jobId", job.id().toString(), "status", next.name());
    }

    private void reject(JobRow job, String code, Map<String, ?> details) {
        if (jobs.failFenced(job.id(), job.leaseToken(), job.executionVersion(), code)) {
            recordRun(job, "FAILED");
            emitFailure(job.tenantId(), job.id(), code);
        }
        audit.record(new AuditEntry(job.tenantId(), job.actorId(), "AGENT", "AGENT_JOB_COMPLETE", "AGENT_JOB",
                job.id(), "DENIED", code, details));
    }

    public Map<String, Object> fail(UUID jobId, UUID leaseToken, long executionVersion, String errorCode) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(JobLeaseService::leaseLost);
        String code = errorCode != null && WORKER_ERRORS.containsKey(errorCode) ? errorCode : "AGENT_INTERNAL_ERROR";
        if (!jobs.failFenced(jobId, leaseToken, executionVersion, code)) {
            throw leaseLost();
        }
        recordRun(job, "FAILED");
        emitFailure(job.tenantId(), job.id(), code);
        audit.record(new AuditEntry(job.tenantId(), job.actorId(), "AGENT", "AGENT_JOB_FAIL", "AGENT_JOB", job.id(),
                "FAILURE", code, Map.of()));
        return Map.of("jobId", job.id().toString(), "status", JobStatus.FAILED.name());
    }

    /** Lease recovery sweep; terminal outcomes are announced on the event stream. */
    @Scheduled(fixedDelayString = "${peoplemind.agent.recovery-interval-millis:15000}",
            initialDelayString = "${peoplemind.agent.recovery-interval-millis:15000}")
    public void recoverSweep() {
        recover();
    }

    public List<AgentJobRepository.Recovered> recover() {
        List<AgentJobRepository.Recovered> recovered = jobs.recover(props.hrMaxRunSeconds(),
                props.reportMaxRunSeconds(), props.queueTtlSeconds());
        for (AgentJobRepository.Recovered r : recovered) {
            metrics.jobRecovery(r.jobType().name(), r.status().name(), r.errorCode());
            if (r.status() == JobStatus.FAILED || r.status() == JobStatus.EXPIRED) {
                emitFailure(r.tenantId(), r.id(), r.errorCode());
            }
            audit.record(AuditEntry.system(r.tenantId(), "AGENT_JOB_RECOVERY", "AGENT_JOB", r.id(),
                    Map.of("status", r.status().name(), "errorCode", r.errorCode())));
        }
        if (!recovered.isEmpty()) {
            log.info("agent job recovery: {} job(s) changed state", recovered.size());
        }
        return recovered;
    }

    /** Active time of the execution that just ended (claim until now); waits for a human are never included. */
    private void recordRun(JobRow job, String outcome) {
        jobs.claimedAt(job.id()).ifPresent(start -> metrics.agentJobRun(job.jobType().name(), outcome,
                java.time.Duration.between(start, OffsetDateTime.now()).toNanos()));
    }

    /** User-safe text of an error code (never model output). */
    public static String safeMessage(String code) {
        return WORKER_ERRORS.getOrDefault(code, SERVER_ERRORS.getOrDefault(code, "The request failed"));
    }

    private void emitFailure(UUID tenantId, UUID jobId, String code) {
        // a failed leave job must not diverge from its leave request; the reconciliation emits its
        // own events when it parks or completes the job from the business state
        com.peoplemind.ai.hr.AgentLeaveService.Reconciled r = reconciliation.reconcileFailedJob(tenantId, jobId,
                !"ACTOR_NOT_AUTHORIZED".equals(code));
        if (r != com.peoplemind.ai.hr.AgentLeaveService.Reconciled.NONE) {
            log.info("agent job {} failed with {} and was reconciled from its business object: {}", jobId, code, r);
            return;
        }
        String safe = safeMessage(code);
        events.append(tenantId, jobId, "error", Map.of("errorCode", code, "safeMessage", safe));
        events.append(tenantId, jobId, "completed", completed(jobId, "FAILED"));
    }

    static Map<String, Object> completed(UUID jobId, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("resultRef", "agent-job:" + jobId);
        m.put("jobId", jobId.toString());
        m.put("outcome", outcome);
        return m;
    }

    static ApiException leaseLost() {
        return new ApiException(HttpStatus.CONFLICT, "LEASE_LOST",
                "This execution no longer owns the job (lease expired, cancelled or superseded)");
    }

    static Set<String> workerErrorCodes() {
        return WORKER_ERRORS.keySet();
    }
}
