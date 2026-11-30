package com.peoplemind.ai.report;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.report.ReportRepository.ReportRow;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Report authorization:
 * <ul>
 * <li>Generate a tenant report: HR_MANAGER, or the tenant's Report Scheduler service principal .</li>
 *   <li>Generate a department report: HR_MANAGER, or a MANAGER who manages that department ("Own Scope").</li>
 *   <li>View: the creator (own drafts), an assigned approver, and - once PUBLISHED - HR_MANAGER (any scope) or
 *       the MANAGER of the department of a department report. Everything else is indistinguishable from a
 *       missing report (404), including another tenant's report (S08).</li>
 * </ul>
 * HR officers and employees can neither generate nor see reports.
 */
@Component
public class ReportAccess {

    /** Oldest period a report may cover (the demo history starts in 2020). */
    static final YearMonth EARLIEST = YearMonth.of(2020, 1);

    private final ReportRepository reports;

    public ReportAccess(ReportRepository reports) {
        this.reports = reports;
    }

    public boolean mayGenerate(CurrentUser actor, UUID departmentId) {
        if (actor.has(RoleCode.HR_MANAGER)) {
            return true;
        }
        if (departmentId == null) {
            // the scheduler role only counts for the system principal (a human can never be given it, and even
            // if a row were changed by hand the role would not work for a HUMAN account)
            return actor.has(RoleCode.REPORT_SCHEDULER) && reports.isServicePrincipal(actor.tenantId(), actor.userId());
        }
        return actor.has(RoleCode.MANAGER)
                && reports.managedDepartments(actor.tenantId(), actor.employeeId()).contains(departmentId);
    }

    public void requireGenerate(CurrentUser actor, UUID departmentId) {
        if (!mayGenerate(actor, departmentId)) {
            throw notPermitted();
        }
    }

    public boolean mayView(CurrentUser actor, ReportRow r) {
        if (!r.tenantId().equals(actor.tenantId())) {
            return false;
        }
        // the creator and the assigned approver also see unpublished versions, but only while they still hold the
        // permission that made them creator / approver (roles and managed scope are re-read on every request)
        if (r.createdBy().equals(actor.userId()) && mayGenerate(actor, r.scopeId())) {
            return true;
        }
        if (actor.has(RoleCode.HR_MANAGER) && reports.isApproverOf(r.tenantId(), r.id(), actor.userId())) {
            return true;
        }
        if (!"PUBLISHED".equals(r.status())) {
            return false;
        }
        if (actor.has(RoleCode.HR_MANAGER)) {
            return true;
        }
        return r.scopeId() != null && actor.has(RoleCode.MANAGER)
                && reports.managedDepartments(actor.tenantId(), actor.employeeId()).contains(r.scopeId());
    }

    /**
     * A report period must be a completed month in the business timezone (no partial-month statistics) and not
     * before the demo history.
     */
    public static YearMonth completedPeriod(String period, LocalDate today) {
        YearMonth p;
        try {
            p = YearMonth.parse(period);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "period must be YYYY-MM");
        }
        if (!p.isBefore(YearMonth.from(today)) || p.isBefore(EARLIEST)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "PERIOD_NOT_COMPLETE",
                    "Reports cover completed months only");
        }
        return p;
    }

    public static ApiException notPermitted() {
        return new ApiException(HttpStatus.FORBIDDEN, "REPORT_NOT_PERMITTED",
                "You are not allowed to generate this report");
    }
}
