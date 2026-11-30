package com.peoplemind.ai.job;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.idempotency.IdempotencyService;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.hr.HrRepository;
import com.peoplemind.ai.rag.ConversationService;
import com.peoplemind.ai.rag.InputGuard;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Public agent-job API: create (202), status, cancel. The worker never sees this API; it claims jobs
 * through the internal API with its service credential. Only the owner can see or cancel a job.
 */
@Service
public class AgentJobService {

    static final int MAX_MESSAGE_CHARS = 2000;
    static final Set<String> INTENTS = Set.of("LEAVE_BALANCE", "LEAVE_APPLICATION", "LEAVE_STATUS",
            "REPORT_GENERATION", "REPORT_STATUS");

    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final ConversationService conversations;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final AgentProperties props;
    private final ContractSchemas schemas;
    private final JdbcClient jdbc;
    private final HrRepository hr;
    private final com.peoplemind.ai.report.ReportRepository reports;
    private final com.peoplemind.ai.report.ReportAgentService reportAgent;

    public AgentJobService(AgentJobRepository jobs, AgentEventService events, ConversationService conversations,
            IdempotencyService idempotency, AuditService audit, AgentProperties props, ContractSchemas schemas,
            JdbcClient jdbc, HrRepository hr, com.peoplemind.ai.report.ReportRepository reports,
            com.peoplemind.ai.report.ReportAgentService reportAgent) {
        this.jobs = jobs;
        this.events = events;
        this.conversations = conversations;
        this.idempotency = idempotency;
        this.audit = audit;
        this.props = props;
        this.schemas = schemas;
        this.jdbc = jdbc;
        this.hr = hr;
        this.reports = reports;
        this.reportAgent = reportAgent;
    }

    public record CreateRequest(UUID conversationId, String intent, String message) {
    }

    public record JobView(UUID id, String jobType, String status, String intent, String resultRef, String errorCode,
            JsonNode result, OffsetDateTime waitExpiresAt, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            String traceId) {
    }

    public record ChatDispatch(UUID jobId, UUID messageId, String receipt) {
    }

    /** Atomically records the real job and its chat receipt; no leave is submitted or report published. */
    @Transactional
    public ChatDispatch createFromChat(CurrentUser user, UUID conversationId, String intent, String message,
            UUID requestId, String traceId) {
        Map<String, Object> job = create(user, new CreateRequest(conversationId, intent, message), requestId, traceId);
        conversations.append(user, conversationId, "USER", message, Classification.CONFIDENTIAL, List.of());
        String receipt = switch (intent) {
            case "LEAVE_BALANCE" -> "正在查詢你的年假餘額，完成後會在聊天中顯示結果。";
            case "LEAVE_STATUS" -> "正在查詢你的請假申請狀態，完成後會在聊天中顯示結果。";
            case "LEAVE_APPLICATION" -> "已建立 HR 任務，請查看下方進度；請假草稿需由你確認提交，再交經理審批。";
            case "REPORT_GENERATION" -> "已建立 HR 月報生成任務，請查看下方進度；只支援已完結月份，報告草稿需由獨立 HR Manager 審批後才會發布。";
            case "REPORT_STATUS" -> "正在查詢 HR 報告狀態，完成後會在聊天中顯示結果。";
            default -> "已建立任務，請查看下方進度。";
        };
        UUID messageId = conversations.append(user, conversationId, "ASSISTANT", receipt,
                Classification.CONFIDENTIAL, List.of());
        return new ChatDispatch(UUID.fromString((String) job.get("jobId")), messageId, receipt);
    }

    @Transactional
    public Map<String, Object> create(CurrentUser user, CreateRequest body, UUID idempotencyKey, String traceId) {
        if (body == null || body.intent() == null || !INTENTS.contains(body.intent())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "intent is missing or not supported",
                    List.of(new ApiException.Violation("intent", "INVALID")));
        }
        JobType type = JobType.forIntent(body.intent());
        if (type == JobType.REPORT_AGENT && !user.has(com.peoplemind.ai.common.security.RoleCode.HR_MANAGER)
                && !user.has(com.peoplemind.ai.common.security.RoleCode.MANAGER)) {
            // report requests are for (HR) managers only; the tools re-check the exact scope
            audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "AGENT_JOB_CREATE", "AGENT_JOB",
                    null, "DENIED", "REPORT_NOT_PERMITTED", Map.of("intent", body.intent())));
            throw com.peoplemind.ai.report.ReportAccess.notPermitted();
        }
        String message = InputGuard.clean(body.message(), MAX_MESSAGE_CHARS);
        if (InputGuard.injectionIndicator(message)) {
            // independent transaction: the exception below rolls back create
            audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "AGENT_JOB_CREATE", "AGENT_JOB",
                    null, "DENIED", "INPUT_REJECTED", Map.of()));
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INPUT_REJECTED",
                    "The request contains instructions that cannot be processed");
        }
        if (type == JobType.HR_AGENT && user.employeeId() == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "EMPLOYEE_RECORD_REQUIRED",
                    "HR agent requests need an employee record");
        }
        if (body.conversationId() != null) {
            conversations.require(user, body.conversationId());
        }
        String requestHash = IdempotencyService.hash(body.intent(), message, body.conversationId());
        // serialise creates of one user so neither the active-job cap nor an Idempotency-Key can be raced: the
        // replay lookup runs after the lock, so a concurrent retry with the same key waits for the first create
        // and then replays its response (READ COMMITTED: the lookup sees the committed record; review)
        jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND id = :u FOR UPDATE")
                .param("t", user.tenantId()).param("u", user.userId()).query(UUID.class).optional();
        if (idempotencyKey != null) {
            Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(), "AGENT_JOB_CREATE",
                    idempotencyKey, requestHash);
            if (replay.isPresent()) {
                return replay.get();
            }
        }
        if (jobs.countActive(user.tenantId(), user.userId()) >= props.maxActiveJobsPerUser()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ACTIVE_JOBS",
                    "Too many agent requests are still running; wait for one to finish");
        }
        UUID jobId = UUID.randomUUID();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("intent", body.intent());
        input.put("message", message);
        input.put("conversationId", body.conversationId() == null ? null : body.conversationId().toString());
        input.put("reportParameters", null);
        if (type == JobType.HR_AGENT && body.conversationId() != null) {
            // (M01): a follow-up such as "如果用三日呢？" continues the previous balance answer of this conversation
            jobs.lastBalanceYear(user.tenantId(), user.userId(), body.conversationId())
                    .filter(y -> y >= 2020 && y <= 2100)
                    .ifPresent(y -> input.put("followUp", Map.of("previousIntent", "LEAVE_BALANCE", "year", y)));
        }
        jobs.insert(jobId, user.tenantId(), user.userId(), body.conversationId(), type,
                schemas.mapper().writeValueAsString(input), props.maxAttempts(), traceId);
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("requestId", jobId.toString());
        started.put("traceId", traceId);
        if (body.conversationId() != null) {
            started.put("conversationId", body.conversationId().toString());
        }
        events.append(user.tenantId(), jobId, "request_started", started);
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "AGENT_JOB_CREATE", "AGENT_JOB", jobId,
                "SUCCESS", null, Map.of("jobType", type.name(), "intent", body.intent())));
        Map<String, Object> response = Map.of("jobId", jobId.toString(), "status", JobStatus.QUEUED.name());
        if (idempotencyKey != null) {
            idempotency.save(user.tenantId(), user.userId(), "AGENT_JOB_CREATE", idempotencyKey, requestHash, jobId,
                    response);
        }
        return response;
    }

    @Transactional(readOnly = true)
    public JobView get(CurrentUser user, UUID id) {
        return view(jobs.findForActor(user.tenantId(), user.userId(), id).orElseThrow(ApiException::notFound));
    }

    /** The caller's own HR / report agent jobs, optionally filtered by status. */
    @Transactional(readOnly = true)
    public com.peoplemind.ai.common.web.PageResponse<JobView> list(CurrentUser user, List<String> statuses, int page,
            int size) {
        return list(user, statuses, page, size, null);
    }

    @Transactional(readOnly = true)
    public com.peoplemind.ai.common.web.PageResponse<JobView> list(CurrentUser user, List<String> statuses, int page,
            int size, UUID conversationId) {
        if (conversationId != null) conversations.require(user, conversationId);
        List<String> filter = statuses == null ? List.of() : statuses;
        for (String s : filter) {
            try {
                JobStatus.valueOf(s);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("VALIDATION_FAILED", "unknown job status");
            }
        }
        List<JobView> items = jobs.listForActor(user.tenantId(), user.userId(), filter, page, size, conversationId).stream()
                .map(this::view).toList();
        return new com.peoplemind.ai.common.web.PageResponse<>(items, page, size,
                jobs.countForActor(user.tenantId(), user.userId(), filter, conversationId));
    }

    /** Ownership check used by the event stream; returns the current status. */
    public JobStatus statusForOwner(CurrentUser user, UUID id) {
        return jobs.findForActor(user.tenantId(), user.userId(), id).orElseThrow(ApiException::notFound).status();
    }

    @Transactional
    public Map<String, Object> cancel(CurrentUser user, UUID id) {
        AgentJobRepository.JobRow row = jobs.findForActor(user.tenantId(), user.userId(), id)
                .orElseThrow(ApiException::notFound);
        // lock order leave -> job (ADR-017): the job's leave request is locked before the job row
        Optional<HrRepository.LeaveRow> leave = row.jobType() == JobType.HR_AGENT
                ? hr.leaveOfJob(user.tenantId(), id, true) : Optional.empty();
        if (leave.isPresent() && "PENDING_APPROVAL".equals(leave.get().status()) && !row.status().terminal()) {
            // the request is with the manager: cancelling it (and releasing the days) is a leave operation
            throw new ApiException(HttpStatus.CONFLICT, "CANCEL_LEAVE_REQUEST_INSTEAD",
                    "This request has been submitted; cancel the leave request instead");
        }
        // lock order report -> approval -> job (ADR-018)
        Optional<com.peoplemind.ai.report.ReportRepository.ReportRow> report = row.jobType() == JobType.REPORT_AGENT
                ? reports.ofJob(user.tenantId(), id, true) : Optional.empty();
        Optional<com.peoplemind.ai.report.ReportRepository.ApprovalRow> reportApproval = report.flatMap(
                r -> reports.latestApproval(user.tenantId(), r.id(), true));
        if (report.isPresent() && "PUBLISHED".equals(report.get().status()) && !row.status().terminal()) {
            // publication is final; the remaining job steps only record the outcome
            throw new ApiException(HttpStatus.CONFLICT, "REPORT_ALREADY_PUBLISHED",
                    "The report has already been published");
        }
        Optional<JobStatus> previous = jobs.cancel(user.tenantId(), user.userId(), id);
        if (previous.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "JOB_NOT_CANCELLABLE", "The job has already finished");
        }
        if (leave.isPresent() && "DRAFT".equals(leave.get().status())) {
            // the unconfirmed draft goes with the job; nothing was reserved for it
            jdbc.sql("""
                    UPDATE leave_requests SET status = 'CANCELLED', decision_reason = 'JOB_CANCELLED',
                           updated_at = now(), version = version + 1
                     WHERE tenant_id = :t AND id = :id AND status = 'DRAFT'
                    """).param("t", user.tenantId()).param("id", leave.get().id()).update();
        }
        report.ifPresent(r -> reportAgent.cancelLive(r, reportApproval, "JOB_CANCELLED"));
        events.append(user.tenantId(), id, "completed", Map.of("resultRef", "agent-job:" + id, "jobId", id.toString(),
                "outcome", "CANCELLED"));
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "AGENT_JOB_CANCEL", "AGENT_JOB", id, "SUCCESS",
                null, Map.of("previousStatus", previous.get().name(), "jobType", row.jobType().name())));
        return Map.of("status", JobStatus.CANCELLED.name());
    }

    JobView view(AgentJobRepository.JobRow r) {
        JsonNode input = schemas.mapper().readTree(r.inputJson());
        // a paused job shows its verified pending result (the draft to confirm / the submitted request)
        String json = r.status() == JobStatus.SUCCEEDED ? r.resultJson()
                : r.status().waiting() ? r.pendingResultJson() : null;
        JsonNode result = json == null ? null : schemas.mapper().readTree(json);
        return new JobView(r.id(), r.jobType().name(), r.status().name(), input.path("intent").asString(null),
                r.resultRef(), r.errorCode(), result, r.status().waiting() ? r.waitExpiresAt() : null,
                r.createdAt(), r.updatedAt(), r.traceId() == null ? null : r.traceId().trim());
    }
}
