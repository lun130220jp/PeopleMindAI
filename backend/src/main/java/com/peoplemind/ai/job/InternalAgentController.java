package com.peoplemind.ai.job;

import com.peoplemind.ai.common.error.ApiException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Internal API of the Python agent worker. Reachable only on the internal network and only with
 * the AGENT_SERVICE credential (SecurityConfig internalServiceChain). Every mutating call carries the lease token
 * and execution version of the claim; a stale worker gets 409 LEASE_LOST.
 */
@RestController
public class InternalAgentController {

    private final JobLeaseService leases;
    private final AgentModelService models;
    private final com.peoplemind.ai.hr.AgentLeaveService agentLeave;
    private final com.peoplemind.ai.report.ReportAgentService reportAgent;

    public InternalAgentController(JobLeaseService leases, AgentModelService models,
            com.peoplemind.ai.hr.AgentLeaveService agentLeave,
            com.peoplemind.ai.report.ReportAgentService reportAgent) {
        this.leases = leases;
        this.models = models;
        this.agentLeave = agentLeave;
        this.reportAgent = reportAgent;
    }

    /** Contract agent-job.schema.json $defs/suspendRequest. */
    public record SuspendRequest(UUID leaseToken, Long executionVersion, String waitFor, UUID resourceId,
            JsonNode result) {
    }

    /** Contract agent-job.schema.json $defs/finalizeLeaveRequest. */
    public record FinalizeLeaveRequest(UUID leaseToken, Long executionVersion, UUID draftId, UUID approvalId,
            UUID idempotencyKey) {
    }

    /** Contract agent-job.schema.json $defs/finalizeReportRequest (controlled action FINALIZE_REPORT). */
    public record FinalizeReportRequest(UUID leaseToken, Long executionVersion, UUID reportId, UUID approvalId,
            UUID idempotencyKey) {
    }

    public record LeaseRef(UUID leaseToken, Long executionVersion) {
    }

    public record CompleteRequest(UUID leaseToken, Long executionVersion, JsonNode result) {
    }

    public record FailRequest(UUID leaseToken, Long executionVersion, String errorCode) {
    }

    @PostMapping("/internal/v1/jobs/claim")
    public ResponseEntity<Map<String, Object>> claim() {
        Optional<Map<String, Object>> claimed = leases.claim();
        return claimed.map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/heartbeat")
    public Map<String, Object> heartbeat(@PathVariable UUID jobId, @RequestBody LeaseRef body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        return leases.heartbeat(jobId, body.leaseToken(), body.executionVersion());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/delegation-token")
    public Map<String, Object> refreshToken(@PathVariable UUID jobId, @RequestBody LeaseRef body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        return leases.refreshToken(jobId, body.leaseToken(), body.executionVersion());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/complete")
    public Map<String, Object> complete(@PathVariable UUID jobId, @RequestBody CompleteRequest body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        return leases.complete(jobId, body.leaseToken(), body.executionVersion(), body.result());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/suspend")
    public Map<String, Object> suspend(@PathVariable UUID jobId, @RequestBody SuspendRequest body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        return leases.suspend(jobId, body.leaseToken(), body.executionVersion(), body.waitFor(), body.resourceId(),
                body.result());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/finalize/leave")
    public Map<String, Object> finalizeLeave(@PathVariable UUID jobId, @RequestBody FinalizeLeaveRequest body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        if (body.draftId() == null || body.approvalId() == null || body.idempotencyKey() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "draftId, approvalId and idempotencyKey are required");
        }
        return agentLeave.finalizeLeave(jobId, body.leaseToken(), body.executionVersion(), body.draftId(),
                body.approvalId(), body.idempotencyKey());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/finalize/report")
    public Map<String, Object> finalizeReport(@PathVariable UUID jobId, @RequestBody FinalizeReportRequest body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        if (body.reportId() == null || body.approvalId() == null || body.idempotencyKey() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "reportId, approvalId and idempotencyKey are required");
        }
        return reportAgent.finalizeReport(jobId, body.leaseToken(), body.executionVersion(), body.reportId(),
                body.approvalId(), body.idempotencyKey());
    }

    @PostMapping("/internal/v1/jobs/{jobId}/fail")
    public Map<String, Object> fail(@PathVariable UUID jobId, @RequestBody FailRequest body) {
        requireLease(body == null ? null : body.leaseToken(), body == null ? null : body.executionVersion());
        return leases.fail(jobId, body.leaseToken(), body.executionVersion(), body.errorCode());
    }

    @PostMapping("/internal/v1/model/generate")
    public Map<String, Object> generate(@RequestBody AgentModelService.GenerateRequest body) {
        return models.generate(body);
    }

    private static void requireLease(UUID leaseToken, Long executionVersion) {
        if (leaseToken == null || executionVersion == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "leaseToken and executionVersion are required");
        }
    }
}
