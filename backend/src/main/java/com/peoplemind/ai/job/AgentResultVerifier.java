package com.peoplemind.ai.job;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.hr.LeaveService;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Business verification of a schema-valid agent result before it is stored: the
 * schema proves the shape, this class proves the content. Every number in the result must equal what the business
 * service returns for the same actor right now, the user-facing message may only contain numbers that appear in
 * the verified data, and a final result can never request an approval (only a HITL pause sets
 * requiresApproval, ADR-017). A failing result is rejected; it never
 * reaches the job API.
 */
@Component
public class AgentResultVerifier {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private static final java.util.Set<String> LIVE_REPORT = java.util.Set.of("QUEUED", "GENERATING", "VALIDATING",
            "WAITING_APPROVAL");

    private final LeaveService leave;
    private final com.peoplemind.ai.hr.HrRepository hr;
    private final com.peoplemind.ai.report.ReportRepository reports;
    private final com.peoplemind.ai.report.ReportAccess reportAccess;

    public AgentResultVerifier(LeaveService leave, com.peoplemind.ai.hr.HrRepository hr,
            com.peoplemind.ai.report.ReportRepository reports, com.peoplemind.ai.report.ReportAccess reportAccess) {
        this.leave = leave;
        this.hr = hr;
        this.reports = reports;
        this.reportAccess = reportAccess;
    }

    /**
     * Final result (/complete). Empty when the result may be stored; otherwise stable violation codes (no
     * values). A WAITING_* status can only be proposed through /suspend, and the model can never ask for an
     * approval in a final result (Draft -> Confirmation by Spring).
     */
    public List<String> verify(AgentJobRepository.JobRow job, CurrentUser actor, JsonNode result) {
        return verify(job, actor, result, null, null);
    }

    /**
     * Pending result (/suspend, ADR-017): the shape must match the wait and the resource. The facts are verified
     * by AgentLeaveService against the locked rows.
     */
    public List<String> verifyPending(AgentJobRepository.JobRow job, CurrentUser actor, JsonNode result,
            String waitFor, UUID resourceId) {
        return verify(job, actor, result, waitFor, resourceId);
    }

    private List<String> verify(AgentJobRepository.JobRow job, CurrentUser actor, JsonNode result, String waitFor,
            UUID resourceId) {
        List<String> violations = new ArrayList<>();
        JobType jobType = job.jobType();
        String intent = result.path("intent").asString("");
        String status = result.path("status").asString("");
        JsonNode data = result.path("data");
        String kind = data.isObject() ? data.path("kind").asString("") : "";
        boolean waiting = "WAITING_USER_CONFIRMATION".equals(status) || "WAITING_APPROVAL".equals(status);
        boolean suspending = waitFor != null;

        if (result.path("requiresApproval").asBoolean(true) != waiting) {
            violations.add("APPROVAL_NOT_ALLOWED");
        }
        if (!result.path("citations").isArray() || !result.path("citations").isEmpty()) {
            violations.add("CITATIONS_NOT_ALLOWED");
        }
        if (waiting != suspending) {
            violations.add("STATUS_DATA_MISMATCH");
        }
        boolean application = jobType == JobType.HR_AGENT && "LEAVE_APPLICATION".equals(intent);
        boolean reportJob = jobType == JobType.REPORT_AGENT;
        boolean generation = reportJob && "REPORT_GENERATION".equals(intent);
        // a job only answers intents of its own type (a leave job cannot claim a report and vice versa)
        if (!reportJob && List.of("REPORT_GENERATION", "REPORT_STATUS").contains(intent)
                || reportJob && List.of("LEAVE_BALANCE", "LEAVE_APPLICATION", "LEAVE_STATUS").contains(intent)) {
            violations.add("STATUS_DATA_MISMATCH");
        }
        switch (status) {
            case "COMPLETED" -> {
                boolean ok = jobType == JobType.HR_AGENT
                        && (("LEAVE_BALANCE".equals(intent) && "LEAVE_BALANCE".equals(kind))
                        || ("LEAVE_STATUS".equals(intent) && "LEAVE_STATUS".equals(kind))
                        || (application && "LEAVE_STATUS".equals(kind)))
                        || reportJob && ("REPORT_GENERATION".equals(intent) || "REPORT_STATUS".equals(intent))
                        && "REPORT_STATUS".equals(kind);
                if (!ok) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "WAITING_USER_CONFIRMATION" -> {
                if (!application || !"LEAVE_DRAFT".equals(kind) || !"USER_CONFIRMATION".equals(waitFor)
                        || resourceId == null || !resourceId.toString().equals(data.path("draftId").asString(""))) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "WAITING_APPROVAL" -> {
                if (reportJob) {
                    if (!generation || !"REPORT_STATUS".equals(kind) || !"REPORT_APPROVAL".equals(waitFor)
                            || !"WAITING_APPROVAL".equals(data.path("status").asString(""))
                            || resourceId == null
                            || !resourceId.toString().equals(data.path("reportId").asString(""))) {
                        violations.add("STATUS_DATA_MISMATCH");
                    }
                } else if (!application || !"LEAVE_STATUS".equals(kind) || !"MANAGER_APPROVAL".equals(waitFor)
                        || !"PENDING_APPROVAL".equals(data.path("status").asString(""))
                        || resourceId == null || !resourceId.toString().equals(data.path("requestId").asString(""))) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "VALIDATION_FAILED" -> {
                if (!application || !"LEAVE_VALIDATION".equals(kind)) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "CLARIFICATION_REQUIRED" -> {
                if (!"CLARIFICATION".equals(kind)) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "UNSUPPORTED" -> {
                if (!data.isNull()) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            case "REDIRECTED" -> {
                if (!data.isNull() || !"KNOWLEDGE_QA".equals(intent)) {
                    violations.add("STATUS_DATA_MISMATCH");
                }
            }
            default -> violations.add("STATUS_DATA_MISMATCH");
        }
        if (violations.isEmpty() && application && !suspending && !"COMPLETED".equals(status)) {
            // once this job created a leave, its only possible final answer is the outcome of that leave:
            // a clarification or "unsupported" would hide a live draft / request. The one exception is
            // the rejection of a confirmed draft whose rules failed at submission (nothing was reserved).
            var own = hr.leaveOfJob(job.tenantId(), job.id(), false);
            boolean submitRejected = own.isPresent() && "CANCELLED".equals(own.get().status())
                    && own.get().decisionReason() != null
                    && own.get().decisionReason().startsWith(com.peoplemind.ai.hr.AgentLeaveService.SUBMIT_REJECTED)
                    && "VALIDATION_FAILED".equals(status);
            if (own.isPresent() && !submitRejected) {
                violations.add("LEAVE_IN_PROGRESS");
            }
        }
        if (violations.isEmpty() && reportJob && !suspending && !"COMPLETED".equals(status)) {
            // a job that owns a live report may only end with the outcome of that report:
            // anything else would leave the report stranded
            var own = reports.ofJob(job.tenantId(), job.id(), false);
            if (own.isPresent() && LIVE_REPORT.contains(own.get().status())) {
                violations.add("REPORT_IN_PROGRESS");
            }
        }
        if (violations.isEmpty() && reportJob && "COMPLETED".equals(status)) {
            verifyReport(job, actor, generation, data, violations);
        } else if (violations.isEmpty() && "COMPLETED".equals(status)) {
            if (application) {
                verifyApplicationOutcome(job, actor, data, violations);
            } else {
                verifyFacts(actor, kind, data, violations);
            }
        }
        if (violations.isEmpty() && "VALIDATION_FAILED".equals(status)) {
            verifyValidation(actor, data, violations);
        }
        verifyMessage(result.path("message").asString(""), data, violations);
        return violations.stream().distinct().toList();
    }

    /**
     * A finished report generation reports the decided (PUBLISHED / REJECTED) report of this job; a status answer
     * reports a report the actor may view. Every field is re-read; report numbers are never part of a result.
     */
    private void verifyReport(AgentJobRepository.JobRow job, CurrentUser actor, boolean generation, JsonNode data,
            List<String> violations) {
        UUID reportId;
        try {
            reportId = UUID.fromString(data.path("reportId").asString(""));
        } catch (IllegalArgumentException e) {
            violations.add("FACT_NOT_FOUND");
            return;
        }
        var row = generation ? reports.ofJob(job.tenantId(), job.id(), false).filter(r -> r.id().equals(reportId))
                : reports.find(actor.tenantId(), reportId, false).filter(r -> reportAccess.mayView(actor, r));
        if (row.isEmpty()) {
            violations.add("FACT_NOT_FOUND");
            return;
        }
        var r = row.get();
        if (generation && !"PUBLISHED".equals(r.status()) && !"REJECTED".equals(r.status())) {
            violations.add("FACT_MISMATCH");
            return;
        }
        int versionNumber = reports.latestVersion(r.tenantId(), r.id())
                .map(com.peoplemind.ai.report.ReportRepository.VersionRow::versionNumber).orElse(0);
        if (!r.status().equals(data.path("status").asString("")) || !r.period().equals(data.path("period").asString(""))
                || !r.scopeType().equals(data.path("scopeType").asString(""))
                || data.path("versionNumber").asInt(-1) != versionNumber) {
            violations.add("FACT_MISMATCH");
        }
    }

    /** A finished leave application reports the decided request of this job, never another one. */
    private void verifyApplicationOutcome(AgentJobRepository.JobRow job, CurrentUser actor, JsonNode data,
            List<String> violations) {
        var own = hr.leaveOfJob(job.tenantId(), job.id(), false);
        if (own.isEmpty() || !own.get().id().toString().equals(data.path("requestId").asString(""))) {
            violations.add("FACT_NOT_FOUND");
            return;
        }
        String st = own.get().status();
        if (!"APPROVED".equals(st) && !"REJECTED".equals(st) && !"CANCELLED".equals(st)) {
            violations.add("FACT_MISMATCH");
            return;
        }
        verifyFacts(actor, "LEAVE_STATUS", data, violations);
    }

    /**
     * A rejection must be the rejection Java computes now: with dates, the full rule evaluation; with a duration
     * only (no dates yet), the per-request maximum of the policy.
     */
    private void verifyValidation(CurrentUser actor, JsonNode data, List<String> violations) {
        try {
            Integer max = hr.maxDaysPerRequest(actor.tenantId()).orElse(null);
            JsonNode maxNode = data.path("maxWorkingDaysPerRequest");
            if (!maxNode.isNull() && (max == null || maxNode.asInt() != max)) {
                violations.add("FACT_MISMATCH");
                return;
            }
            List<String> claimed = new ArrayList<>();
            data.path("violations").forEach(v -> claimed.add(v.asString()));
            boolean hasDates = data.path("startDate").isString() && data.path("endDate").isString();
            if (hasDates) {
                LeaveService.ValidationView v = leave.validate(actor, "ANNUAL",
                        java.time.LocalDate.parse(data.path("startDate").asString()),
                        java.time.LocalDate.parse(data.path("endDate").asString()));
                if (v.valid() || !new HashSet<>(v.violations()).equals(new HashSet<>(claimed))
                        || !equalsNullable(data.path("workingDays"), v.workingDays())
                        || !equalsNullable(data.path("availableDays"), v.availableDays())) {
                    violations.add("FACT_MISMATCH");
                }
            } else {
                JsonNode requested = data.path("requestedWorkingDays");
                if (max == null || !data.path("startDate").isNull() || !data.path("endDate").isNull()
                        || !data.path("workingDays").isNull() || !requested.isIntegralNumber()
                        || requested.asInt() <= max || maxNode.isNull() || !data.path("availableDays").isNull()
                        || !claimed.equals(List.of("EXCEEDS_MAX_PER_REQUEST"))) {
                    violations.add("FACT_MISMATCH");
                }
            }
        } catch (ApiException | IllegalArgumentException | java.time.format.DateTimeParseException e) {
            violations.add("FACT_NOT_FOUND");
        }
    }

    /**
     * (M01) what-if follow-up: both fields or neither, and the remainder is recomputed from the live balance, so
     * the model can never present an invented "after N days" figure.
     */
    static void verifyWhatIf(int availableDays, JsonNode data, List<String> violations) {
        JsonNode days = data.path("whatIfDays");
        JsonNode remaining = data.path("whatIfRemainingDays");
        if (days.isMissingNode() && remaining.isMissingNode()) {
            return;
        }
        if (!days.isIntegralNumber() || !remaining.isIntegralNumber() || days.asInt() < 1
                || remaining.asInt() != availableDays - days.asInt()) {
            violations.add("FACT_MISMATCH");
        }
    }

    private static boolean equalsNullable(JsonNode node, Integer expected) {
        if (expected == null) {
            return node.isNull();
        }
        return node.isIntegralNumber() && node.asInt() == expected;
    }

    private void verifyFacts(CurrentUser actor, String kind, JsonNode data, List<String> violations) {
        try {
            if ("LEAVE_BALANCE".equals(kind)) {
                LeaveService.BalanceView b = leave.myBalance(actor, data.path("year").asInt());
                if (b.year() != data.path("year").asInt()
                        || b.entitlementDays() != data.path("entitlementDays").asInt()
                        || b.approvedDays() != data.path("approvedDays").asInt()
                        || b.reservedDays() != data.path("reservedDays").asInt()
                        || b.availableDays() != data.path("availableDays").asInt()) {
                    violations.add("FACT_MISMATCH");
                }
                verifyWhatIf(b.availableDays(), data, violations);
            } else if ("LEAVE_STATUS".equals(kind)) {
                LeaveService.StatusView s = leave.statusForUser(actor,
                        UUID.fromString(data.path("requestId").asString()));
                if (!s.status().equals(data.path("status").asString())
                        || !s.startDate().toString().equals(data.path("startDate").asString())
                        || !s.endDate().toString().equals(data.path("endDate").asString())
                        || s.requestedDays() != data.path("requestedDays").asInt()) {
                    violations.add("FACT_MISMATCH");
                }
            }
        } catch (ApiException | IllegalArgumentException e) {
            // the actor cannot see this record (or it does not exist): the result must not be stored
            violations.add("FACT_NOT_FOUND");
        }
    }

    /**
     * Numbers in the message must come from the verified data (a hallucinated day count can therefore never be
     * shown); a UUID in the message must be the verified request id. Full-width digits are normalized first.
     */
    static void verifyMessage(String message, JsonNode data, List<String> violations) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC);
        String requestId = data != null && data.isObject() ? data.path("requestId").asString("") : "";
        String reportId = data != null && data.isObject() ? data.path("reportId").asString("") : "";
        Matcher uuids = UUID_PATTERN.matcher(text);
        while (uuids.find()) {
            if (!uuids.group().equalsIgnoreCase(requestId) && !uuids.group().equalsIgnoreCase(reportId)) {
                violations.add("MESSAGE_UNVERIFIED_REFERENCE");
                return;
            }
        }
        text = UUID_PATTERN.matcher(text).replaceAll(" ");
        Set<Long> allowed = allowedNumbers(data);
        Matcher digits = DIGITS.matcher(text);
        while (digits.find()) {
            String run = digits.group();
            if (run.length() > 9 || !allowed.contains(Long.parseLong(run))) {
                violations.add("MESSAGE_UNVERIFIED_NUMBER");
                return;
            }
        }
    }

    static Set<Long> allowedNumbers(JsonNode data) {
        Set<Long> allowed = new HashSet<>();
        if (data == null || !data.isObject()) {
            return allowed;
        }
        for (var e : data.properties()) {
            JsonNode v = e.getValue();
            if (v.isIntegralNumber()) {
                allowed.add(v.asLong());
            } else if (v.isString() && ("startDate".equals(e.getKey()) || "endDate".equals(e.getKey())
                    || "period".equals(e.getKey()))) {
                for (String part : v.asString().split("-")) {
                    if (part.chars().allMatch(Character::isDigit) && !part.isEmpty()) {
                        allowed.add(Long.parseLong(part));
                    }
                }
            }
        }
        return allowed;
    }
}
