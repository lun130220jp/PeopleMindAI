package com.peoplemind.ai.hr;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.error.GlobalExceptionHandler;
import com.peoplemind.ai.common.idempotency.IdempotencyService;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import com.peoplemind.ai.hr.HrRepository.BalanceRow;
import com.peoplemind.ai.hr.HrRepository.EmployeeContext;
import com.peoplemind.ai.hr.HrRepository.LeaveRow;
import com.peoplemind.ai.hr.HrRepository.LeaveView;
import com.peoplemind.ai.outbox.OutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Leave application workflow: validate → draft → confirm (submit, reserve days) → manager decision.
 * All numbers come from {@link LeaveRules}; the employee is always derived from the authenticated user, never from
 * request parameters. Lock order everywhere: leave_requests → approval_requests → leave_balances.
 */
@Service
public class LeaveService {
    private static final Logger log = LoggerFactory.getLogger(LeaveService.class);

    /** a pending approval expires after at most 7 days. */
    static final int MAX_APPROVAL_EXPIRY_DAYS = 7;
    static final String CONFIRM_SCOPE = "LEAVE_CONFIRM";

    private final HrRepository hr;
    private final JdbcClient jdbc;
    private final BusinessClock businessClock;
    private final Clock clock;
    private final IdempotencyService idempotency;
    private final OutboxService outbox;
    private final AuditService audit;
    private final Duration approvalTtl;
    private final com.peoplemind.ai.job.AgentJobRepository jobs;
    private final com.peoplemind.ai.job.AgentEventService events;

    public LeaveService(HrRepository hr, JdbcClient jdbc, BusinessClock businessClock, Clock clock,
            IdempotencyService idempotency, OutboxService outbox, AuditService audit,
            @Value("${peoplemind.approval-expiry-days:7}") int approvalExpiryDays,
            com.peoplemind.ai.job.AgentJobRepository jobs, com.peoplemind.ai.job.AgentEventService events) {
        if (approvalExpiryDays < 1 || approvalExpiryDays > MAX_APPROVAL_EXPIRY_DAYS) {
            throw new IllegalStateException("APPROVAL_EXPIRY_DAYS must be between 1 and " + MAX_APPROVAL_EXPIRY_DAYS);
        }
        this.approvalTtl = Duration.ofDays(approvalExpiryDays);
        this.hr = hr;
        this.jdbc = jdbc;
        this.businessClock = businessClock;
        this.clock = clock;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.audit = audit;
        this.jobs = jobs;
        this.events = events;
    }

    public Duration approvalTtl() {
        return approvalTtl;
    }

    @Transactional(readOnly = true)
    public BalanceView myBalance(CurrentUser user, int year) {
        EmployeeContext emp = requireEmployee(user);
        BalanceRow b = hr.balance(user.tenantId(), emp.id(), year, false).orElseThrow(ApiException::notFound);
        return new BalanceView(b.year(), b.entitlement(), b.approved(), b.reserved(), b.available(), b.version());
    }

    /**
     * Status of one leave request for the MCP tool get_leave_status: visible to the owner, to the
     * assigned manager and to HR. Drafts are visible to the owner only. Anything else is indistinguishable from a
     * missing request (404), so a request id of another employee leaks nothing.
     */
    @Transactional(readOnly = true)
    public StatusView statusForUser(CurrentUser user, UUID requestId) {
        LeaveRow r = hr.leave(user.tenantId(), requestId, false).orElseThrow(ApiException::notFound);
        boolean owner = user.employeeId() != null && user.employeeId().equals(r.employeeId());
        boolean visible = owner;
        if (!owner && !"DRAFT".equals(r.status())) {
            boolean manager = user.employeeId() != null && user.employeeId().equals(r.managerId())
                    && user.hasAny(RoleCode.MANAGER, RoleCode.HR_MANAGER);
            boolean hrStaff = user.hasAny(RoleCode.HR, RoleCode.HR_MANAGER);
            visible = manager || hrStaff;
        }
        if (!visible) {
            throw ApiException.notFound();
        }
        return new StatusView(r.id(), r.status(), r.startDate(), r.endDate(), r.workingDays());
    }

    public record StatusView(UUID requestId, String status, LocalDate startDate, LocalDate endDate, int requestedDays) {
    }

    /** scope: mine (default) | team (direct reports, MANAGER/HR_MANAGER) | all (HR / HR_MANAGER). */
    @Transactional(readOnly = true)
    public PageResponse<LeaveView> list(CurrentUser user, String status, String scope, int page, int size) {
        String effectiveScope = scope == null ? "mine" : scope;
        StringBuilder where = new StringBuilder("lr.tenant_id = :t");
        Consumer<JdbcClient.StatementSpec> base = s -> s.param("t", user.tenantId());
        Consumer<JdbcClient.StatementSpec> binder;
        switch (effectiveScope) {
            case "mine" -> {
                UUID employeeId = user.employeeId();
                if (employeeId == null) {
                    return new PageResponse<>(List.of(), page, size, 0);
                }
                where.append(" AND lr.employee_id = :e");
                binder = base.andThen(s -> s.param("e", employeeId));
            }
            case "team" -> {
                if (!user.hasAny(RoleCode.MANAGER, RoleCode.HR_MANAGER) || user.employeeId() == null) {
                    throw ApiException.forbidden();
                }
                // unsubmitted drafts stay private to the employee
                where.append(" AND e.manager_id = :m AND lr.status <> 'DRAFT'");
                binder = base.andThen(s -> s.param("m", user.employeeId()));
            }
            case "all" -> {
                if (!user.hasAny(RoleCode.HR, RoleCode.HR_MANAGER)) {
                    throw ApiException.forbidden();
                }
                where.append(" AND lr.status <> 'DRAFT'");
                binder = base;
            }
            default -> throw ApiException.badRequest("INVALID_SCOPE", "scope must be mine, team or all");
        }
        if (status != null) {
            where.append(" AND lr.status = :st");
            binder = binder.andThen(s -> s.param("st", status));
        }
        long total = hr.countLeaves(where.toString(), binder);
        List<LeaveView> items = hr.listLeaves(where.toString(), binder, size, (long) page * size).stream()
                .map(LeaveRow::view).toList();
        return new PageResponse<>(items, page, size, total);
    }

    @Transactional(readOnly = true)
    public ValidationView validate(CurrentUser user, String leaveType, LocalDate start, LocalDate end) {
        EmployeeContext emp = requireEmployee(user);
        LeaveRules.Result r = evaluate(user.tenantId(), emp, leaveType, start, end, null);
        return ValidationView.of(r);
    }

    @Transactional
    public LeaveView createDraft(CurrentUser user, String leaveType, LocalDate start, LocalDate end) {
        EmployeeContext emp = requireEmployee(user);
        LeaveRules.Result r = evaluate(user.tenantId(), emp, leaveType, start, end, null);
        if (!r.valid()) {
            throw validationFailed(r);
        }
        UUID id = insertDraft(user, emp, start, end, r.workingDays(), null);
        return hr.leave(user.tenantId(), id, false).orElseThrow().view();
    }

    /** Result of {@link #createAgentDraft}: the DRAFT row plus the Java-computed facts shown to the employee. */
    public record AgentDraft(LeaveRow draft, LeaveRules.Result rules, BalanceRow balance, String managerName,
            List<LocalDate> weekendDates, List<LocalDate> holidayDates) {
    }

    /**
     * MCP prepare_leave_draft (ADR-017): one DRAFT per agent job, created only after the leave rules pass and
     * reserving nothing. A retry with the same dates returns the same draft (worker retry after a lost response);
     * different dates are a conflict - the agent cannot silently replace what the employee will be asked to confirm.
     */
    @Transactional
    public AgentDraft createAgentDraft(CurrentUser actor, UUID jobId, String leaveType, LocalDate start, LocalDate end) {
        EmployeeContext emp = requireEmployee(actor);
        Optional<UUID> existing = jdbc.sql("""
                SELECT id FROM leave_requests WHERE tenant_id = :t AND agent_job_id = :j FOR UPDATE
                """).param("t", actor.tenantId()).param("j", jobId).query(UUID.class).optional();
        UUID id;
        LeaveRules.Result r;
        if (existing.isPresent()) {
            LeaveRow row = hr.leave(actor.tenantId(), existing.get(), false).orElseThrow();
            if (!"DRAFT".equals(row.status()) || !row.employeeId().equals(emp.id())
                    || !row.leaveType().equals(leaveType) || !row.startDate().equals(start)
                    || !row.endDate().equals(end)) {
                throw new ApiException(HttpStatus.CONFLICT, "DRAFT_ALREADY_EXISTS",
                        "This request already has a different leave draft");
            }
            r = evaluate(actor.tenantId(), emp, leaveType, start, end, row.id());
            if (!r.valid()) {
                throw validationFailed(r);
            }
            id = row.id();
        } else {
            r = evaluate(actor.tenantId(), emp, leaveType, start, end, null);
            if (!r.valid()) {
                throw validationFailed(r);
            }
            try {
                id = insertDraft(actor, emp, start, end, r.workingDays(), jobId);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // a concurrent call of the same job won the unique (tenant_id, agent_job_id) index
                throw new ApiException(HttpStatus.CONFLICT, "DRAFT_ALREADY_EXISTS",
                        "This request already has a leave draft");
            }
        }
        LeaveRow draft = hr.leave(actor.tenantId(), id, false).orElseThrow();
        BalanceRow balance = hr.balance(actor.tenantId(), emp.id(), start.getYear(), false).orElseThrow();
        String managerName = emp.managerId() == null ? null : jdbc.sql(
                        "SELECT full_name FROM employees WHERE tenant_id = :t AND id = :m")
                .param("t", actor.tenantId()).param("m", emp.managerId()).query(String.class).optional().orElse(null);
        java.util.Set<LocalDate> holidays = hr.holidays(actor.tenantId(), start, end);
        List<LocalDate> weekends = new java.util.ArrayList<>();
        List<LocalDate> holidayDates = new java.util.ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            java.time.DayOfWeek dow = d.getDayOfWeek();
            if (dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY) {
                weekends.add(d);
            } else if (holidays.contains(d)) {
                holidayDates.add(d);
            }
        }
        return new AgentDraft(draft, r, balance, managerName, weekends, holidayDates);
    }

    private UUID insertDraft(CurrentUser user, EmployeeContext emp, LocalDate start, LocalDate end, int workingDays,
            UUID agentJobId) {
        UUID id = jdbc.sql("""
                INSERT INTO leave_requests (tenant_id, employee_id, manager_id, leave_type, start_date, end_date,
                                            working_days, status, created_by, agent_job_id)
                VALUES (:t, :e, :m, 'ANNUAL', :s, :en, :d, 'DRAFT', :u, :j) RETURNING id
                """)
                .param("t", user.tenantId()).param("e", emp.id()).param("m", emp.managerId())
                .param("s", Date.valueOf(start)).param("en", Date.valueOf(end)).param("d", workingDays)
                .param("u", user.userId()).param("j", agentJobId)
                .query(UUID.class).single();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("startDate", start.toString());
        details.put("endDate", end.toString());
        details.put("workingDays", workingDays);
        if (agentJobId != null) {
            details.put("agentJobId", agentJobId.toString());
        }
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "LEAVE_DRAFT_CREATE", "LEAVE_REQUEST", id,
                "SUCCESS", null, details));
        return id;
    }

    /**
     * Confirms a manual draft and submits it synchronously (ADR-011). Agent-created drafts are confirmed through
     * {@link AgentLeaveService#confirm} (202 + jobId, ADR-017); HrController routes them there.
     */
    @Transactional
    public Map<String, Object> confirm(CurrentUser user, UUID draftId, long version, UUID idempotencyKey) {
        EmployeeContext emp = requireEmployee(user);
        // lock the draft first: concurrent confirms of the same draft serialise here
        LeaveRow draft = hr.leave(user.tenantId(), draftId, true)
                .filter(l -> l.employeeId().equals(emp.id()))
                .orElseThrow(ApiException::notFound);
        String requestHash = IdempotencyService.hash(draftId, version);
        Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(), CONFIRM_SCOPE,
                idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (!"DRAFT".equals(draft.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "Only drafts can be confirmed");
        }
        if (draft.version() != version) {
            throw ApiException.versionConflict();
        }
        if (draft.agentJobId() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "AGENT_CONFIRMATION_REQUIRED",
                    "This draft belongs to an agent job and must be confirmed through that job");
        }
        Submitted submitted = submitLocked(user, emp, draft, idempotencyKey);
        if (!submitted.rules().valid()) {
            throw validationFailed(submitted.rules());
        }
        long newVersion = submitted.version();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("requestId", draftId.toString());
        response.put("status", "PENDING_APPROVAL");
        response.put("version", newVersion);
        idempotency.save(user.tenantId(), user.userId(), CONFIRM_SCOPE, idempotencyKey, requestHash, draftId, response);
        return response;
    }


    /** Outcome of {@link #submitLocked}; {@code approvalId} is null when the rules failed and nothing changed. */
    public record Submitted(LeaveRules.Result rules, UUID approvalId, long version) {
    }

    /**
     * The one submit path for manual and agent drafts: with the draft row already locked by
     * the caller, lock the balance, re-validate with current data, reserve the days, move the draft to
     * PENDING_APPROVAL bound to {@code idempotencyKey}, create the approval for the current direct manager and
     * publish LEAVE_SUBMITTED through the outbox. When the rules fail nothing is written.
     */
    Submitted submitLocked(CurrentUser user, EmployeeContext emp, LeaveRow draft, UUID idempotencyKey) {
        int year = draft.startDate().getYear();
        // lock the balance row, then re-validate everything with current data
        hr.balance(user.tenantId(), emp.id(), year, true);
        LeaveRules.Result r = evaluate(user.tenantId(), emp, draft.leaveType(), draft.startDate(), draft.endDate(),
                draft.id());
        if (!r.valid()) {
            return new Submitted(r, null, draft.version());
        }
        BalanceRow balance = hr.balance(user.tenantId(), emp.id(), year, false).orElseThrow();
        hr.adjustBalance(user.tenantId(), balance.id(), 0, r.workingDays());
        long newVersion = draft.version() + 1;
        try{
            int updated = jdbc.sql("""
                    UPDATE leave_requests SET status = 'PENDING_APPROVAL', manager_id = :m, working_days = :d,
                        idempotency_key = :k, submitted_at = now(), updated_at = now(), version = :nv
                    WHERE tenant_id = :t AND id = :id AND version = :v AND status = 'DRAFT'
                    """)
                    .param("m", emp.managerId()).param("d", r.workingDays()).param("k", idempotencyKey)
                    .param("nv", newVersion).param("t", user.tenantId()).param("id", draft.id())
                    .param("v", draft.version())
                    .update();
            if (updated != 1) {
                throw new IllegalStateException("locked draft changed during submit");
            }
        }catch (Exception e){
            log.error("Error during submitLocked for draftId {}: {}", draft.id(), e.getMessage(), e);
            throw e;
        }
        
        UUID approvalId = jdbc.sql("""
                INSERT INTO approval_requests (tenant_id, resource_type, resource_id, resource_version, requested_by,
                                               approver_id, expires_at)
                VALUES (:t, 'LEAVE_REQUEST', :rid, :rv, :by, :ap, :exp) RETURNING id
                """)
                .param("t", user.tenantId()).param("rid", draft.id()).param("rv", newVersion)
                .param("by", user.userId()).param("ap", emp.managerUserId())
                .param("exp", OffsetDateTime.ofInstant(clock.instant().plus(approvalTtl), ZoneOffset.UTC))
                .query(UUID.class).single();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("leaveRequestId", draft.id().toString());
        payload.put("approvalId", approvalId.toString());
        payload.put("recipientUserIds", List.of(emp.managerUserId().toString()));
        payload.put("startDate", draft.startDate().toString());
        payload.put("endDate", draft.endDate().toString());
        payload.put("workingDays", r.workingDays());
        outbox.publish(user.tenantId(), "LEAVE_SUBMITTED", "LEAVE_REQUEST", draft.id(), payload);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("workingDays", r.workingDays());
        details.put("approvalId", approvalId.toString());
        if (draft.agentJobId() != null) {
            details.put("agentJobId", draft.agentJobId().toString());
        }
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "LEAVE_SUBMIT", "LEAVE_REQUEST", draft.id(),
                "SUCCESS", null, details));
        return new Submitted(r, approvalId, newVersion);
    }

    /**
     * Binds an employee confirmation to exactly what was shown: type, dates, Java-computed working days and the
     * draft version (ADR-017). Finalize refuses to submit a draft whose hash differs.
     */
    public static String contentHash(LeaveRow draft) {
        String canonical = draft.leaveType() + "|" + draft.startDate() + "|" + draft.endDate() + "|"
                + draft.workingDays() + "|" + draft.version();
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public Map<String, Object> cancel(CurrentUser user, UUID requestId, long version) {
        EmployeeContext emp = requireEmployee(user);
        LeaveRow leave = hr.leave(user.tenantId(), requestId, true)
                .filter(l -> l.employeeId().equals(emp.id()))
                .orElseThrow(ApiException::notFound);
        if (leave.version() != version) {
            throw ApiException.versionConflict();
        }
        if (!"DRAFT".equals(leave.status()) && !"PENDING_APPROVAL".equals(leave.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "Only draft or pending requests can be cancelled");
        }
        if ("PENDING_APPROVAL".equals(leave.status())) {
            jdbc.sql("""
                    UPDATE approval_requests SET status = 'CANCELLED', decision_at = now(), updated_at = now(),
                           version = version + 1
                     WHERE tenant_id = :t AND resource_type = 'LEAVE_REQUEST' AND resource_id = :id AND status = 'PENDING'
                    """).param("t", user.tenantId()).param("id", requestId).update();
            BalanceRow balance = hr.balance(user.tenantId(), emp.id(), leave.startDate().getYear(), true)
                    .orElseThrow(() -> new IllegalStateException("pending leave without balance"));
            hr.adjustBalance(user.tenantId(), balance.id(), 0, -leave.workingDays());
            outbox.publish(user.tenantId(), "LEAVE_CANCELLED", "LEAVE_REQUEST", requestId,
                    emp.managerUserId() == null ? Map.of("leaveRequestId", requestId.toString())
                            : Map.of("leaveRequestId", requestId.toString(), "recipientUserIds",
                                    List.of(emp.managerUserId().toString())));
        }
        jdbc.sql("""
                UPDATE leave_requests SET status = 'CANCELLED', updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND version = :v
                """).param("t", user.tenantId()).param("id", requestId).param("v", version).update();
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "LEAVE_CANCEL", "LEAVE_REQUEST", requestId,
                "SUCCESS", null, Map.of("previousStatus", leave.status())));
        if (leave.agentJobId() != null) {
            endAgentJob(user.tenantId(), leave.agentJobId(), com.peoplemind.ai.job.JobStatus.CANCELLED, null);
        }
        return Map.of("status", "CANCELLED", "version", version + 1);
    }

    /**
     * The leave of a paused agent job reached a final state outside the job (cancel / expiry): the job ends too,
     * so it can never resume and act on it. Lock order leave -> job: the caller holds the leave row lock.
     */
    public void endAgentJob(UUID tenantId, UUID jobId, com.peoplemind.ai.job.JobStatus terminal, String errorCode) {
        // every active state; a RUNNING execution loses its lease here and gets LEASE_LOST at its next fenced
        // call, so the job ends CANCELLED / EXPIRED instead of FAILED
        for (com.peoplemind.ai.job.JobStatus waiting : List.of(com.peoplemind.ai.job.JobStatus.WAITING_USER_CONFIRMATION,
                com.peoplemind.ai.job.JobStatus.WAITING_APPROVAL, com.peoplemind.ai.job.JobStatus.RESUMING,
                com.peoplemind.ai.job.JobStatus.QUEUED, com.peoplemind.ai.job.JobStatus.RUNNING)) {
            boolean ended = waiting == com.peoplemind.ai.job.JobStatus.RUNNING
                    ? jobs.endRunning(tenantId, jobId, terminal, errorCode)
                    : jobs.endWaiting(tenantId, jobId, waiting, terminal, errorCode);
            if (ended) {
                if (errorCode != null) {
                    events.append(tenantId, jobId, "error", Map.of("errorCode", errorCode, "safeMessage",
                            com.peoplemind.ai.job.JobLeaseService.safeMessage(errorCode)));
                }
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("resultRef", "agent-job:" + jobId);
                done.put("jobId", jobId.toString());
                done.put("outcome", terminal == com.peoplemind.ai.job.JobStatus.CANCELLED ? "CANCELLED" : "FAILED");
                events.append(tenantId, jobId, "completed", done);
                audit.record(AuditEntry.system(tenantId, "AGENT_JOB_END_WAIT", "AGENT_JOB", jobId,
                        Map.of("status", terminal.name(), "previousStatus", waiting.name())));
                return;
            }
        }
    }

    LeaveRules.Result evaluate(UUID tenantId, EmployeeContext emp, String leaveType, LocalDate start, LocalDate end,
            UUID excludeId) {
        int maxDays = hr.maxDaysPerRequest(tenantId).orElseThrow(() -> new ApiException(
                HttpStatus.UNPROCESSABLE_CONTENT, "NO_LEAVE_POLICY", "No annual leave policy is configured"));
        boolean datesUsable = start != null && end != null && !end.isBefore(start)
                && start.until(end).toTotalMonths() < 3;
        LeaveRules.Balance balance = start == null ? null
                : hr.balance(tenantId, emp.id(), start.getYear(), false).map(BalanceRow::rules).orElse(null);
        return LeaveRules.validate(new LeaveRules.Input(leaveType, start, end, businessClock.today(),
                datesUsable ? hr.holidays(tenantId, start, end) : java.util.Set.of(), maxDays, balance,
                datesUsable && hr.overlapping(tenantId, emp.id(), start, end, excludeId),
                emp.active(), emp.approverAvailable()));
    }

    EmployeeContext requireEmployee(CurrentUser user) {
        return hr.employeeOfUser(user.tenantId(), user.userId()).orElseThrow(() -> new ApiException(
                HttpStatus.NOT_FOUND, "NO_EMPLOYEE_RECORD", "No employee record is linked to this account"));
    }

    static ApiException validationFailed(LeaveRules.Result r) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "LEAVE_VALIDATION_FAILED",
                "The leave request does not satisfy the leave policy",
                r.violations().stream().map(v -> new ApiException.Violation("leave", v)).toList());
    }

    /** Contract LeaveBalance schema. */
    public record BalanceView(int year, int entitlementDays, int approvedDays, int reservedDays, int availableDays,
            long version) {
    }

    public record ValidationView(boolean valid, int workingDays, Integer availableDays, Integer remainingDaysAfter,
            List<String> violations) {
        static ValidationView of(LeaveRules.Result r) {
            return new ValidationView(r.valid(), r.workingDays(), r.availableBefore(), r.availableAfter(), r.violations());
        }
    }
}
