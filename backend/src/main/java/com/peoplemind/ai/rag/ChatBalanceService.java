package com.peoplemind.ai.rag;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.mcp.tools.OwnLeaveBalanceTool;
import com.peoplemind.ai.observability.AiMetrics;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Executes a validated model decision: one read, no model generation and no jobs. */
@Service
public class ChatBalanceService {
    private final OwnLeaveBalanceTool balance;
    private final com.peoplemind.ai.mcp.tools.LeaveStatusTool status;
    private final IdentityRepository identities;
    private final BusinessClock clock;
    private final AuditService audit;
    private final AiMetrics metrics;

    public ChatBalanceService(OwnLeaveBalanceTool balance, com.peoplemind.ai.mcp.tools.LeaveStatusTool status,
            IdentityRepository identities, BusinessClock clock, AuditService audit, AiMetrics metrics) {
        this.balance = balance;
        this.status = status;
        this.identities = identities;
        this.clock = clock;
        this.audit = audit;
        this.metrics = metrics;
    }
    public record Reply(String text, String outcome, Integer balanceYear, Map<String, Object> usage) { }

    public Reply answer(CurrentUser user, String message, Integer previousYear, UUID requestId,
            String traceId, ChatSink sink, ChatIntentRouter.Decision decision) {
        CurrentUser actor = refresh(user);
        BalanceQuestion question = BalanceQuestion.parse(message, clock.today().getYear(), previousYear);
        if (question.unsupportedLeaveType()) {
            return new Reply("此查詢只支援年假餘額及年假試算；其他假別不會從年假餘額扣除。請確認要查詢的假別。",
                    "CLARIFICATION_REQUIRED", null, decision.usage());
        }
        if (question.needsContext()) {
            return new Reply("請先查詢你的年假餘額，再進行假設試算。", "CLARIFICATION_REQUIRED", null, decision.usage());
        }
        if (question.year() == null) {
            return new Reply("請指定一個要查詢的年度（2020 至 2100）。", "CLARIFICATION_REQUIRED", null, decision.usage());
        }
        JsonNode selection = decision.tool();
        Map<String, Object> usage = decision.usage();
        if (selection.path("arguments").path("year").asInt() != question.year()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID", "工具年度驗證失敗，請重試。");
        }
        if (decision.aboutAnotherPerson()) {
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_BALANCE_READ", "CHAT", requestId,
                    "DENIED", "OTHER_PERSON_NOT_SUPPORTED", Map.of()));
            return new Reply("此查詢只支援你自己的年假餘額，無法查詢其他人的資料。", "REFUSED", null, usage);
        }
        actor = refresh(user);
        sink.send("tool_started", Map.of("safeToolName", "get_leave_balance"));
        long readStarted = System.nanoTime();
        Map<String, Object> facts;
        try {
            facts = balance.read(actor, selection.path("arguments"));
            refresh(user);
            sink.send("tool_completed", Map.of("success", true, "durationMs", elapsed(readStarted)));
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_BALANCE_READ", "CHAT", requestId,
                    "SUCCESS", null, Map.of("tool", "get_leave_balance")));
            metrics.toolCall("get_leave_balance", "SUCCESS", null);
        } catch (RuntimeException e) {
            sink.send("tool_completed", Map.of("success", false, "durationMs", elapsed(readStarted)));
            String code = e instanceof ApiException api ? api.errorCode() : "TOOL_FAILED";
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_BALANCE_READ", "CHAT", requestId,
                    "DENIED", code, Map.of("tool", "get_leave_balance")));
            metrics.toolCall("get_leave_balance", "DENIED", code);
            throw e;
        }
        int available = ((Number) facts.get("availableDays")).intValue();
        String text = "%d 年度，你尚有 %d 天可用年假（全年 %d 天、已批核 %d 天、待審批預留 %d 天）。".formatted(
                question.year(), available, facts.get("entitlementDays"), facts.get("approvedDays"), facts.get("reservedDays"));
        if (question.days() != null) {
            int remaining = available - question.days();
            text += " 若再使用 %d 天，餘額將為 %d 天%s；這是假設試算，並未提交請假申請。".formatted(
                    question.days(), remaining, remaining < 0 ? "（餘額不足）" : "");
        }
        return new Reply(text, "ANSWERED", question.year(), usage);
    }

    public Reply status(CurrentUser user, String message, UUID requestId, ChatSink sink,
            ChatIntentRouter.Decision decision) {
        CurrentUser actor = refresh(user);
        String id = decision.tool().path("arguments").path("requestId").asString();
        // Never execute a model-invented request id, even if the actor could otherwise access it.
        java.util.regex.Matcher ids = java.util.regex.Pattern.compile(
                "(?i)(?<![0-9a-f])[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?![0-9a-f])").matcher(message);
        java.util.Set<UUID> explicitIds = new java.util.HashSet<>();
        while (ids.find()) explicitIds.add(UUID.fromString(ids.group()));
        if (explicitIds.size() != 1 || !explicitIds.contains(UUID.fromString(id))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID", "請提供唯一一個要查詢的請假單 ID。");
        }
        if (decision.aboutAnotherPerson()) {
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_STATUS_READ", "CHAT", requestId,
                    "DENIED", "OTHER_PERSON_NOT_SUPPORTED", Map.of()));
            return new Reply("此查詢只支援你自己的請假資料。", "REFUSED", null, decision.usage());
        }
        sink.send("tool_started", Map.of("safeToolName", "get_leave_status"));
        long started = System.nanoTime();
        try {
            Map<String, Object> facts = status.read(actor, decision.tool().path("arguments"));
            refresh(user);
            sink.send("tool_completed", Map.of("success", true, "durationMs", elapsed(started)));
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_STATUS_READ", "CHAT", requestId,
                    "SUCCESS", null, Map.of("tool", "get_leave_status")));
            metrics.toolCall("get_leave_status", "SUCCESS", null);
            String label = switch (String.valueOf(facts.get("status"))) {
                case "DRAFT" -> "草稿";
                case "PENDING_APPROVAL" -> "待審批";
                case "APPROVED" -> "已批准";
                case "REJECTED" -> "已拒絕";
                case "CANCELLED" -> "已取消";
                default -> "處理中";
            };
            return new Reply("請假單 %s：狀態 %s，%s 至 %s，共 %s 天。".formatted(facts.get("requestId"),
                    label, facts.get("startDate"), facts.get("endDate"), facts.get("requestedDays")),
                    "ANSWERED", null, decision.usage());
        } catch (RuntimeException e) {
            String code = e instanceof ApiException api ? api.errorCode() : "TOOL_FAILED";
            sink.send("tool_completed", Map.of("success", false, "durationMs", elapsed(started)));
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "CHAT_STATUS_READ", "CHAT", requestId,
                    "DENIED", code, Map.of("tool", "get_leave_status")));
            metrics.toolCall("get_leave_status", "DENIED", code);
            throw e;
        }
    }
    private CurrentUser refresh(CurrentUser user) {
        if (!user.tokenExpiresAt().isAfter(clock.instant()) || identities.isRevoked(user.tokenId())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "TOKEN_INVALID", "登入已失效，請重新登入。");
        }
        CurrentUser actor = identities.loadPrincipal(user.userId(), user.tenantId(), user.tokenId(), user.tokenExpiresAt())
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED", "此帳戶目前無法查詢。"));
        if (actor.employeeId() == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "EMPLOYEE_RECORD_REQUIRED", "此查詢需要員工紀錄。");
        }
        return actor;
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
