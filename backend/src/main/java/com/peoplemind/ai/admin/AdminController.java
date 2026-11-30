package com.peoplemind.ai.admin;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import com.peoplemind.ai.outbox.OutboxAdminService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Administration and Operations: audit, model policy, AI usage, evaluation history and outbox
 * operations; ADMIN of the own tenant only.
 */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final AdminService admin;
    private final OutboxAdminService outbox;
    private final OperationsService operations;

    public AdminController(AdminService admin, OutboxAdminService outbox, OperationsService operations) {
        this.admin = admin;
        this.outbox = outbox;
        this.operations = operations;
    }

    @GetMapping("/audit-logs")
    public PageResponse<AdminService.AuditLogView> auditLogs(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) String action, @RequestParam(required = false) String result,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return admin.auditLogs(user, action, result, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @GetMapping("/audit-logs/summary")
    public AdminService.AuditSummary auditSummary(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(defaultValue = "7") int days) {
        return admin.auditSummary(user, days);
    }

    @GetMapping("/model-policies")
    public List<AdminService.ModelPolicyView> modelPolicies(@AuthenticationPrincipal CurrentUser user) {
        return admin.modelPolicies(user);
    }

    @PutMapping("/model-policies")
    public List<AdminService.ModelPolicyView> updateModelPolicies(@AuthenticationPrincipal CurrentUser user,
            @RequestBody List<AdminService.ModelPolicyUpdate> body) {
        return admin.updateModelPolicies(user, body);
    }

    /** aggregated token and cost metrics of the own tenant (business dates, inclusive). */
    @GetMapping("/ai-usage")
    public OperationsService.AiUsage aiUsage(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return operations.aiUsage(user, from, to);
    }

    /** benchmark history (platform-level aggregate metrics, newest first, at most 50 runs). */
    @GetMapping("/evaluation-runs")
    public List<OperationsService.EvaluationRunView> evaluationRuns() {
        return operations.evaluationRuns();
    }

    @GetMapping("/outbox-events")
    public PageResponse<OutboxAdminService.OutboxEventView> outboxEvents(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) String status, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return outbox.list(user, status, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping("/outbox-events/{id}/redeliver")
    public Map<String, Object> redeliver(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return outbox.redeliver(user, id);
    }
}
