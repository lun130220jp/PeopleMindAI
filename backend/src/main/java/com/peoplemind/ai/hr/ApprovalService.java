package com.peoplemind.ai.hr;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.idempotency.IdempotencyService;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.hr.HrRepository.BalanceRow;
import com.peoplemind.ai.hr.HrRepository.LeaveRow;
import com.peoplemind.ai.outbox.OutboxService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

/**
 * Human approval of leave requests. Only the assigned approver, who must still be
 * the applicant's current direct manager and hold MANAGER or HR_MANAGER, may decide; self-approval is impossible.
 * The decision is bound to the leave request version captured at submission.
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    static final String DECIDE_SCOPE = "APPROVAL_DECIDE";

    private final JdbcClient jdbc;
    private final HrRepository hr;
    private final IdempotencyService idempotency;
    private final OutboxService outbox;
    private final AuditService audit;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final com.peoplemind.ai.job.AgentJobRepository jobs;
    private final LeaveService leaves;
    private final com.peoplemind.ai.report.ReportRepository reports;

    public ApprovalService(JdbcClient jdbc, HrRepository hr, IdempotencyService idempotency, OutboxService outbox,
            AuditService audit, Clock clock, PlatformTransactionManager txManager,
            com.peoplemind.ai.job.AgentJobRepository jobs, LeaveService leaves,
            com.peoplemind.ai.report.ReportRepository reports) {
        this.jdbc = jdbc;
        this.hr = hr;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.audit = audit;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
        this.jobs = jobs;
        this.leaves = leaves;
        this.reports = reports;
    }

    private List<Sortable> leaveApprovals(CurrentUser user, String status) {
        return jdbc.sql("""
                SELECT a.id, a.resource_type, a.resource_id, a.resource_version, a.requested_by, a.status, a.decision_at,
                       a.version, a.created_at, e.full_name, lr.start_date, lr.end_date, lr.working_days
                  FROM approval_requests a
                  JOIN leave_requests lr ON lr.tenant_id = a.tenant_id AND lr.id = a.resource_id
                  JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 WHERE a.tenant_id = :t AND a.approver_id = :u AND a.resource_type = 'LEAVE_REQUEST'
                   AND (CAST(:st AS varchar) IS NULL OR a.status = :st)
                 ORDER BY a.created_at DESC, a.id LIMIT 200
                """)
                .param("t", user.tenantId()).param("u", user.userId()).param("st", status)
                .query((rs, n) -> new Sortable(new ApprovalView(rs.getObject("id", UUID.class),
                        rs.getString("resource_type"), rs.getObject("resource_id", UUID.class),
                        rs.getLong("resource_version"), rs.getObject("requested_by", UUID.class),
                        "%s: annual leave %s to %s (%d working days)".formatted(rs.getString("full_name"),
                                rs.getDate("start_date"), rs.getDate("end_date"), rs.getInt("working_days")),
                        rs.getString("status"), rs.getObject("decision_at", OffsetDateTime.class), rs.getLong("version")),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    @Transactional(readOnly = true)
    public List<ApprovalView> assigned(CurrentUser user, String status) {
        List<Sortable> all = new java.util.ArrayList<>();
        all.addAll(leaveApprovals(user, status));
        all.addAll(reportApprovals(user, status));
        // newest first across both resource types (each query is already capped at 200)
        return all.stream().sorted(java.util.Comparator.comparing(Sortable::createdAt).reversed()
                        .thenComparing(x -> x.view().id()))
                .map(Sortable::view).limit(200).toList();
    }

    private record Sortable(ApprovalView view, OffsetDateTime createdAt) {
    }

    private List<Sortable> reportApprovals(CurrentUser user, String status) {
        return jdbc.sql("""
                SELECT a.id, a.resource_id, a.resource_version, a.requested_by, a.status, a.decision_at, a.version,
                       a.created_at, r.period, r.scope_type
                  FROM approval_requests a
                  JOIN reports r ON r.tenant_id = a.tenant_id AND r.id = a.resource_id
                 WHERE a.tenant_id = :t AND a.approver_id = :u AND a.resource_type = 'REPORT'
                   AND (CAST(:st AS varchar) IS NULL OR a.status = :st)
                 ORDER BY a.created_at DESC, a.id LIMIT 200
                """)
                .param("t", user.tenantId()).param("u", user.userId()).param("st", status)
                .query((rs, n) -> new Sortable(new ApprovalView(rs.getObject("id", UUID.class), "REPORT",
                        rs.getObject("resource_id", UUID.class), rs.getLong("resource_version"),
                        rs.getObject("requested_by", UUID.class),
                        "HR monthly report %s (%s, version %d)".formatted(rs.getString("period"),
                                "TENANT".equals(rs.getString("scope_type")) ? "company" : "department",
                                rs.getLong("resource_version")),
                        rs.getString("status"), rs.getObject("decision_at", OffsetDateTime.class), rs.getLong("version")),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    public ApprovalView decide(CurrentUser user, UUID approvalId, String decision, String reason, long version,
            UUID idempotencyKey) {
        try {
            return tx.execute(status -> decideInTx(user, approvalId, decision, reason, version, idempotencyKey));
        } catch (ApiException e) {
            if (e.status() == HttpStatus.FORBIDDEN) {
                audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "APPROVAL_DECIDE", "APPROVAL",
                        approvalId, "DENIED", e.errorCode(), Map.of("decision", decision)));
            }
            throw e;
        }
    }

    private ApprovalView decideInTx(CurrentUser user, UUID approvalId, String decision, String reason, long version,
            UUID idempotencyKey) {
        Head head = jdbc.sql("""
                SELECT resource_type, resource_id FROM approval_requests WHERE tenant_id = :t AND id = :id
                """)
                .param("t", user.tenantId()).param("id", approvalId)
                .query((rs, n) -> new Head(rs.getString("resource_type"), rs.getObject("resource_id", UUID.class)))
                .optional().orElseThrow(ApiException::notFound);
        if ("REPORT".equals(head.resourceType())) {
            return decideReport(user, approvalId, head.resourceId(), decision, reason, version, idempotencyKey);
        }
        if (!"LEAVE_REQUEST".equals(head.resourceType())) {
            throw ApiException.notFound();
        }
        // lock order: leave request, approval, balance
        LeaveRow leave = hr.leave(user.tenantId(), head.resourceId(), true).orElseThrow(ApiException::notFound);
        Locked a = jdbc.sql("""
                SELECT approver_id, requested_by, status, version, resource_version, expires_at FROM approval_requests
                 WHERE tenant_id = :t AND id = :id FOR UPDATE
                """)
                .param("t", user.tenantId()).param("id", approvalId)
                .query((rs, n) -> new Locked(rs.getObject("approver_id", UUID.class),
                        rs.getObject("requested_by", UUID.class), rs.getString("status"), rs.getLong("version"),
                        rs.getLong("resource_version"), rs.getObject("expires_at", OffsetDateTime.class)))
                .single();
        String requestHash = IdempotencyService.hash(approvalId, decision, reason, version);
        Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(), DECIDE_SCOPE,
                idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return view(user, approvalId);
        }
        // separation of duties first: nobody decides their own request, whatever else is true
        if (user.userId().equals(a.requestedBy()) || leave.employeeId().equals(user.employeeId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN", "You cannot decide your own request");
        }
        if (!user.userId().equals(a.approverId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_ASSIGNED_APPROVER", "You are not the assigned approver");
        }
        if (!user.hasAny(RoleCode.MANAGER, RoleCode.HR_MANAGER)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "APPROVER_ROLE_REQUIRED", "A manager role is required");
        }
        boolean stillDirectManager = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM employees e JOIN employees m ON m.tenant_id = e.tenant_id AND m.id = e.manager_id
                                WHERE e.tenant_id = :t AND e.id = :e AND m.user_id = :u AND m.status = 'ACTIVE')
                """)
                .param("t", user.tenantId()).param("e", leave.employeeId()).param("u", user.userId())
                .query(Boolean.class).single();
        if (!stillDirectManager) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_DIRECT_MANAGER", "You are no longer the direct manager");
        }
        if (!"PENDING".equals(a.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "APPROVAL_ALREADY_DECIDED", "This approval is no longer pending");
        }
        if (a.version() != version) {
            throw ApiException.versionConflict();
        }
        if (!a.expiresAt().toInstant().isAfter(clock.instant())) {
            throw new ApiException(HttpStatus.CONFLICT, "APPROVAL_EXPIRED", "This approval has expired");
        }
        if (!"PENDING_APPROVAL".equals(leave.status()) || leave.version() != a.resourceVersion()) {
            throw new ApiException(HttpStatus.CONFLICT, "STALE_APPROVAL", "The request changed after submission");
        }
        boolean approve = "APPROVE".equals(decision);
        BalanceRow balance = hr.balance(user.tenantId(), leave.employeeId(), leave.startDate().getYear(), true)
                .orElseThrow(() -> new IllegalStateException("pending leave without balance"));
        hr.adjustBalance(user.tenantId(), balance.id(), approve ? leave.workingDays() : 0, -leave.workingDays());
        String newStatus = approve ? "APPROVED" : "REJECTED";
        String trimmedReason = reason == null || reason.isBlank() ? null : reason.trim();
        jdbc.sql("""
                UPDATE leave_requests SET status = :s, decision_reason = :r, decided_at = now(), updated_at = now(),
                       version = version + 1
                 WHERE tenant_id = :t AND id = :id
                """).param("s", newStatus).param("r", trimmedReason).param("t", user.tenantId())
                .param("id", leave.id()).update();
        jdbc.sql("""
                UPDATE approval_requests SET status = :s, decision_reason = :r, decision_idempotency_key = :k,
                       decision_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id
                """).param("s", newStatus).param("r", trimmedReason).param("k", idempotencyKey)
                .param("t", user.tenantId()).param("id", approvalId).update();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("leaveRequestId", leave.id().toString());
        payload.put("approvalId", approvalId.toString());
        payload.put("decision", newStatus);
        if (a.requestedBy() != null) {
            payload.put("recipientUserIds", List.of(a.requestedBy().toString()));
        }
        outbox.publish(user.tenantId(), approve ? "LEAVE_APPROVED" : "LEAVE_REJECTED", "LEAVE_REQUEST", leave.id(), payload);
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "APPROVAL_DECIDE", "APPROVAL", approvalId, "SUCCESS",
                null, Map.of("decision", newStatus, "leaveRequestId", leave.id().toString(),
                        "workingDays", leave.workingDays())));
        if (leave.agentJobId() != null) {
            // the HR job that submitted this request resumes to report the decision (ADR-017); if it has not
            // paused yet, its suspend call sees the decided approval and resumes at once
            String resume = "{\"kind\":\"MANAGER_DECISION\",\"approvalId\":\"" + approvalId
                    + "\",\"decision\":\"" + newStatus + "\",\"idempotencyKey\":null}";
            jobs.requeueWaiting(user.tenantId(), leave.agentJobId(), com.peoplemind.ai.job.JobStatus.WAITING_APPROVAL,
                    leave.id(), resume);
        }
        ApprovalView result = view(user, approvalId);
        idempotency.save(user.tenantId(), user.userId(), DECIDE_SCOPE, idempotencyKey, requestHash, approvalId,
                Map.of("approvalId", approvalId.toString(), "status", newStatus));
        return result;
    }

    /**
     * Report publication approval (ADR-018). Only the assigned independent HR Manager decides; the
     * decision binds the exact version and content hash. APPROVE does not publish by itself: it resumes the report
     * job, whose controlled FINALIZE_REPORT action re-checks everything and publishes. Lock order report ->
     * approval -> job.
     */
    private ApprovalView decideReport(CurrentUser user, UUID approvalId, UUID reportId, String decision, String reason,
            long version, UUID idempotencyKey) {
        var report = reports.find(user.tenantId(), reportId, true).orElseThrow(ApiException::notFound);
        var a = reports.approval(user.tenantId(), reportId, approvalId, true).orElseThrow(ApiException::notFound);
        String requestHash = IdempotencyService.hash(approvalId, decision, reason, version);
        Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(), DECIDE_SCOPE,
                idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return view(user, approvalId);
        }
        // separation of duties first: the creator never approves their own report (also ck_approval_requests_sod)
        if (user.userId().equals(a.requestedBy()) || user.userId().equals(report.createdBy())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN", "You cannot decide your own request");
        }
        if (!user.userId().equals(a.approverId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_ASSIGNED_APPROVER", "You are not the assigned approver");
        }
        if (!user.has(RoleCode.HR_MANAGER)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "APPROVER_ROLE_REQUIRED", "The HR Manager role is required");
        }
        if (!"PENDING".equals(a.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "APPROVAL_ALREADY_DECIDED", "This approval is no longer pending");
        }
        if (a.version() != version) {
            throw ApiException.versionConflict();
        }
        if (!a.expiresAt().toInstant().isAfter(clock.instant())) {
            throw new ApiException(HttpStatus.CONFLICT, "APPROVAL_EXPIRED", "This approval has expired");
        }
        var latest = reports.latestVersion(user.tenantId(), reportId).orElse(null);
        if (!"WAITING_APPROVAL".equals(report.status()) || latest == null
                || latest.versionNumber() != a.resourceVersion() || !latest.contentHash().equals(a.contentHash())) {
            throw new ApiException(HttpStatus.CONFLICT, "STALE_APPROVAL", "The report changed after submission");
        }
        boolean approve = "APPROVE".equals(decision);
        String newStatus = approve ? "APPROVED" : "REJECTED";
        String trimmedReason = reason == null || reason.isBlank() ? null : reason.trim();
        jdbc.sql("""
                UPDATE approval_requests SET status = :s, decision_reason = :r, decision_idempotency_key = :k,
                       decision_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                """).param("s", newStatus).param("r", trimmedReason).param("k", idempotencyKey)
                .param("t", user.tenantId()).param("id", approvalId).update();
        if (!approve) {
            reports.transition(user.tenantId(), reportId, List.of("WAITING_APPROVAL"), "REJECTED", null);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reportId", reportId.toString());
        payload.put("approvalId", approvalId.toString());
        payload.put("period", report.period());
        payload.put("versionNumber", latest.versionNumber());
        payload.put("decision", newStatus);
        payload.put("resourceVersion", latest.versionNumber());
        if (!approve) {
            // report subscribers (ADR-019), as for REPORT_PUBLISHED / REPORT_APPROVAL_EXPIRED: the deciding approver
            // and the human creator; a scheduled report's service principal has no inbox (E2E finding)
            java.util.Set<String> recipients = new java.util.LinkedHashSet<>();
            recipients.add(user.userId().toString());
            if (!reports.isServicePrincipal(user.tenantId(), report.createdBy())) {
                recipients.add(report.createdBy().toString());
            }
            payload.put("recipientUserIds", List.copyOf(recipients));
            // publication is announced by FINALIZE_REPORT (REPORT_PUBLISHED) once it actually happened
            outbox.publish(user.tenantId(), "REPORT_REJECTED", "REPORT", reportId, payload);
        }
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "APPROVAL_DECIDE", "APPROVAL", approvalId,
                "SUCCESS", null, Map.of("decision", newStatus, "reportId", reportId.toString(),
                        "versionNumber", latest.versionNumber(), "contentHash", latest.contentHash())));
        if (report.agentJobId() != null) {
            // resume the report job (if it has not paused yet, its suspend sees the decided approval)
            String resume = com.peoplemind.ai.report.CanonicalJson.write(
                    com.peoplemind.ai.report.ReportAgentService.decisionResume(approvalId, newStatus));
            jobs.requeueWaiting(user.tenantId(), report.agentJobId(), com.peoplemind.ai.job.JobStatus.WAITING_APPROVAL,
                    reportId, resume);
        }
        ApprovalView result = view(user, approvalId);
        idempotency.save(user.tenantId(), user.userId(), DECIDE_SCOPE, idempotencyKey, requestHash, approvalId,
                Map.of("approvalId", approvalId.toString(), "status", newStatus));
        return result;
    }

    private ApprovalView view(CurrentUser user, UUID approvalId) {
        return assigned(user, null).stream().filter(v -> v.id().equals(approvalId)).findFirst()
                .orElseThrow(ApiException::notFound);
    }

    /** Expires overdue approvals and cancels the linked leave, releasing reserved days. */
    @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT1M")
    public void expireOverdue() {
        // Batches of 100 until none are left; rows that fail are skipped for the rest of this run so they cannot
        // starve the others. Conditional updates keep concurrent instances safe.
        Set<UUID> failed = new HashSet<>();
        for (int batch = 0; batch < 50; batch++) {
            List<Overdue> overdue = jdbc.sql("""
                    SELECT tenant_id, id, resource_id, resource_type FROM approval_requests
                     WHERE status = 'PENDING' AND resource_type IN ('LEAVE_REQUEST', 'REPORT') AND expires_at <= :now
                       AND NOT (id = ANY (:failed))
                     ORDER BY expires_at LIMIT 100
                    """)
                    .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                    .param("failed", failed.toArray(UUID[]::new))
                    .query((rs, n) -> new Overdue(rs.getObject("tenant_id", UUID.class), rs.getObject("id", UUID.class),
                            rs.getObject("resource_id", UUID.class), rs.getString("resource_type")))
                    .list();
            for (Overdue o : overdue) {
                try {
                    tx.executeWithoutResult(s -> expire(o));
                } catch (RuntimeException e) {
                    failed.add(o.id());
                    log.warn("approval expiry failed approvalId={} type={}", o.id(), e.getClass().getSimpleName());
                }
            }
            if (overdue.size() < 100) {
                return;
            }
        }
    }

    private void expire(Overdue o) {
        if ("REPORT".equals(o.resourceType())) {
            expireReport(o);
            return;
        }
        Optional<LeaveRow> leave = hr.leave(o.tenantId(), o.resourceId(), true);
        int updated = jdbc.sql("""
                UPDATE approval_requests SET status = 'EXPIRED', decision_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status = 'PENDING' AND expires_at <= :now
                """).param("t", o.tenantId()).param("id", o.id())
                .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)).update();
        if (updated == 0 || leave.isEmpty() || !"PENDING_APPROVAL".equals(leave.get().status())) {
            return;
        }
        LeaveRow l = leave.get();
        hr.balance(o.tenantId(), l.employeeId(), l.startDate().getYear(), true)
                .ifPresent(b -> hr.adjustBalance(o.tenantId(), b.id(), 0, -l.workingDays()));
        jdbc.sql("""
                UPDATE leave_requests SET status = 'CANCELLED', decision_reason = 'APPROVAL_EXPIRED', updated_at = now(),
                       version = version + 1
                 WHERE tenant_id = :t AND id = :id
                """).param("t", o.tenantId()).param("id", l.id()).update();
        outbox.publish(o.tenantId(), "LEAVE_APPROVAL_EXPIRED", "LEAVE_REQUEST", l.id(),
                l.createdBy() == null
                        ? Map.of("leaveRequestId", l.id().toString(), "approvalId", o.id().toString())
                        : Map.of("leaveRequestId", l.id().toString(), "approvalId", o.id().toString(),
                                "recipientUserIds", List.of(l.createdBy().toString())));
        audit.record(AuditEntry.system(o.tenantId(), "APPROVAL_EXPIRE", "APPROVAL", o.id(),
                Map.of("leaveRequestId", l.id().toString())));
        if (l.agentJobId() != null) {
            leaves.endAgentJob(o.tenantId(), l.agentJobId(), com.peoplemind.ai.job.JobStatus.EXPIRED, "APPROVAL_EXPIRED");
        }
    }

    /** An undecided report approval fails the report (never published without a decision) and ends its job. */
    private void expireReport(Overdue o) {
        var report = reports.find(o.tenantId(), o.resourceId(), true);
        int updated = jdbc.sql("""
                UPDATE approval_requests SET status = 'EXPIRED', decision_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status = 'PENDING' AND expires_at <= :now
                """).param("t", o.tenantId()).param("id", o.id())
                .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)).update();
        if (updated == 0 || report.isEmpty() || !"WAITING_APPROVAL".equals(report.get().status())) {
            return;
        }
        var r = report.get();
        reports.transition(o.tenantId(), r.id(), List.of("WAITING_APPROVAL"), "FAILED", "APPROVAL_EXPIRED");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reportId", r.id().toString());
        payload.put("approvalId", o.id().toString());
        payload.put("period", r.period());
        // the approver who let it lapse, and the human creator (a scheduler principal has no inbox)
        List<String> recipients = new java.util.ArrayList<>();
        reports.approval(o.tenantId(), r.id(), o.id(), false)
                .ifPresent(a -> recipients.add(a.approverId().toString()));
        if (!reports.isServicePrincipal(o.tenantId(), r.createdBy())) {
            recipients.add(r.createdBy().toString());
        }
        payload.put("recipientUserIds", recipients);
        outbox.publish(o.tenantId(), "REPORT_APPROVAL_EXPIRED", "REPORT", r.id(), payload);
        audit.record(AuditEntry.system(o.tenantId(), "APPROVAL_EXPIRE", "APPROVAL", o.id(),
                Map.of("reportId", r.id().toString())));
        if (r.agentJobId() != null) {
            leaves.endAgentJob(o.tenantId(), r.agentJobId(), com.peoplemind.ai.job.JobStatus.EXPIRED,
                    "APPROVAL_EXPIRED");
        }
    }

    /** Contract Approval schema. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalView(UUID id, String resourceType, UUID resourceId, long resourceVersion, UUID requestedBy,
            String summary, String status, OffsetDateTime decisionAt, long version) {
    }

    private record Head(String resourceType, UUID resourceId) {
    }

    private record Locked(UUID approverId, UUID requestedBy, String status, long version, long resourceVersion,
            OffsetDateTime expiresAt) {
    }

    private record Overdue(UUID tenantId, UUID id, UUID resourceId, String resourceType) {
    }
}
