package com.peoplemind.ai.hr;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HR and approval endpoints. The employee and tenant always come from the authenticated principal. */
@RestController
@RequestMapping("/api/v1")
@Validated
public class HrController {

    private static final String STATUS = "DRAFT|PENDING_APPROVAL|APPROVED|REJECTED|CANCELLED";

    private final LeaveService leave;
    private final ApprovalService approvals;
    private final EmployeeService employees;
    private final AgentLeaveService agentLeave;

    public HrController(LeaveService leave, ApprovalService approvals, EmployeeService employees,
            AgentLeaveService agentLeave) {
        this.agentLeave = agentLeave;
        this.leave = leave;
        this.approvals = approvals;
        this.employees = employees;
    }

    @GetMapping("/hr/leave-balances/me")
    public LeaveService.BalanceView balance(@AuthenticationPrincipal CurrentUser user,
            @RequestParam @Min(2020) @Max(2100) int year) {
        return leave.myBalance(user, year);
    }

    @GetMapping("/hr/leave-requests")
    public PageResponse<HrRepository.LeaveView> list(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) @Pattern(regexp = STATUS) String status,
            @RequestParam(required = false) @Pattern(regexp = "mine|team|all") String scope,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return leave.list(user, status, scope, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping("/hr/leave-requests/validate")
    public LeaveService.ValidationView validate(@AuthenticationPrincipal CurrentUser user,
            @Valid @RequestBody LeaveInput input) {
        return leave.validate(user, input.leaveType(), input.startDate(), input.endDate());
    }

    @PostMapping("/hr/leave-drafts")
    public ResponseEntity<HrRepository.LeaveView> draft(@AuthenticationPrincipal CurrentUser user,
            @Valid @RequestBody LeaveInput input) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(leave.createDraft(user, input.leaveType(), input.startDate(), input.endDate()));
    }

    /**
     * Manual drafts are submitted synchronously (200). Agent drafts (ADR-017) record the confirmation and resume
     * the waiting HR job, which then submits through the same path (202 + jobId).
     */
    @PostMapping("/hr/leave-drafts/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody ConfirmRequest request) {
        if (agentLeave.isAgentDraft(user, id)) {
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(agentLeave.confirm(user, id, request.version(), request.idempotencyKey()));
        }
        return ResponseEntity.ok(leave.confirm(user, id, request.version(), request.idempotencyKey()));
    }

    @PostMapping("/hr/leave-requests/{id}/cancel")
    public Map<String, Object> cancel(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody VersionRequest request) {
        return leave.cancel(user, id, request.version());
    }

    @GetMapping("/hr/employees/me")
    public EmployeeService.EmployeeView me(@AuthenticationPrincipal CurrentUser user) {
        return employees.me(user);
    }

    @GetMapping("/hr/employees")
    public PageResponse<EmployeeService.EmployeeView> employees(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) @Pattern(regexp = "^[A-Z]{2,16}$") String departmentCode,
            @RequestParam(required = false) @Pattern(regexp = "ACTIVE|TERMINATED") String status,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return employees.list(user, departmentCode, status, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @GetMapping("/approvals")
    public java.util.List<ApprovalService.ApprovalView> approvals(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) @Pattern(regexp = "PENDING|APPROVED|REJECTED|EXPIRED|CANCELLED") String status) {
        return approvals.assigned(user, status);
    }

    @PostMapping("/approvals/{id}/decide")
    public ApprovalService.ApprovalView decide(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID idempotencyKey, @Valid @RequestBody DecisionRequest request) {
        return approvals.decide(user, id, request.decision(), request.reason(), request.version(), idempotencyKey);
    }

    /** MVP supports annual leave only; matches the contract {@code const: ANNUAL}. */
    public record LeaveInput(@NotNull @Pattern(regexp = "ANNUAL") String leaveType,
            @NotNull LocalDate startDate, @NotNull LocalDate endDate) {
    }

    public record ConfirmRequest(@NotNull @Min(0) Long version, @NotNull UUID idempotencyKey) {
    }

    public record VersionRequest(@NotNull @Min(0) Long version) {
    }

    public record DecisionRequest(@NotNull @Pattern(regexp = "APPROVE|REJECT") String decision,
            @Size(max = 500) String reason, @NotNull @Min(0) Long version) {
    }
}
