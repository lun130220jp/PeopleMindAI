package com.peoplemind.ai.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Message grounding rules of the agent result verifier (pure part; the fact checks run in AgentJobIT). */
class AgentResultVerifierTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final JsonNode BALANCE = JSON.readTree("""
            {"kind":"LEAVE_BALANCE","year":2026,"entitlementDays":15,"approvedDays":3,"reservedDays":0,"availableDays":12}
            """);
    static final JsonNode STATUS = JSON.readTree("""
            {"kind":"LEAVE_STATUS","requestId":"6a35fb20-872d-55eb-8e3f-4504b456a763","status":"APPROVED",
             "startDate":"2026-05-20","endDate":"2026-05-22","requestedDays":3}
            """);

    static AgentJobRepository.JobRow job(JobType type) {
        return new AgentJobRepository.JobRow(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(),
                java.util.UUID.randomUUID(), null, type, JobStatus.RUNNING, "{}", null, null, null, 1, 3, 1,
                java.util.UUID.randomUUID(), null, null, null, null, null, null, null, null, null);
    }

    static final String DRAFT_ID = "0b9d3c52-5ad1-4b8e-9f63-1f0c2a7a9e11";
    static final JsonNode WAITING_CONFIRMATION = JSON.readTree("""
            {"schemaVersion":"1.1","intent":"LEAVE_APPLICATION","status":"WAITING_USER_CONFIRMATION",
             "message":"已準備 2026-11-30 至 2026-12-02 的年假草稿，共 3 個工作天，申請後尚餘 9 日。請按「確認」提交。",
             "data":{"kind":"LEAVE_DRAFT","draftId":"0b9d3c52-5ad1-4b8e-9f63-1f0c2a7a9e11","draftVersion":0,
                     "leaveType":"ANNUAL","startDate":"2026-11-30","endDate":"2026-12-02","workingDays":3,
                     "availableDaysBefore":12,"availableDaysAfter":9},
             "citations":[],"requiresApproval":true,"warnings":[]}
            """);

    static List<String> check(String message, JsonNode data) {
        List<String> v = new ArrayList<>();
        AgentResultVerifier.verifyMessage(message, data, v);
        return v;
    }

    @Test
    void numbersFromTheDataAreAllowed() {
        assertThat(check("你 2026 年的年假：可用 12 日（總額 15 日，已批 3 日，已預留 0 日）。", BALANCE)).isEmpty();
        assertThat(check("申請 6a35fb20-872d-55eb-8e3f-4504b456a763（2026-05-20 至 2026-05-22，3 日）已批准。", STATUS))
                .isEmpty();
    }

    @Test
    void anInventedNumberIsRejected() {
        assertThat(check("你尚餘 13 日年假。", BALANCE)).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
        // full-width digits are normalized first
        assertThat(check("你尚餘 １３ 日年假。", BALANCE)).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
        assertThat(check("請稍後再試。", null)).isEmpty();
        assertThat(check("請在 7 日內回覆。", JSON.nullNode())).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
        assertThat(check("9999999999", BALANCE)).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
    }

    @Test
    void aForeignRequestIdInTheMessageIsRejected() {
        assertThat(check("申請 00000000-0000-4000-8000-000000000001 已批准。", STATUS))
                .containsExactly("MESSAGE_UNVERIFIED_REFERENCE");
        assertThat(check("申請 6a35fb20-872d-55eb-8e3f-4504b456a763 已批准。", BALANCE))
                .containsExactly("MESSAGE_UNVERIFIED_REFERENCE");
    }

    @Test
    void verifyRejectsApprovalCitationsAndInconsistentStatus() {
        AgentResultVerifier verifier = new AgentResultVerifier(null, null, null, null);
        JsonNode redirected = JSON.readTree("""
                {"schemaVersion":"1.0","intent":"LEAVE_BALANCE","status":"REDIRECTED","message":"請使用知識問答。",
                 "data":null,"citations":[],"requiresApproval":false,"warnings":["USE_KNOWLEDGE_CHAT"]}
                """);
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, redirected)).containsExactly("STATUS_DATA_MISMATCH");
        JsonNode approval = JSON.readTree("""
                {"schemaVersion":"1.0","intent":"UNSUPPORTED","status":"UNSUPPORTED","message":"未支援。",
                 "data":null,"citations":[],"requiresApproval":true,"warnings":[]}
                """);
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, approval)).containsExactly("APPROVAL_NOT_ALLOWED");
        JsonNode clarify = JSON.readTree("""
                {"schemaVersion":"1.0","intent":"CLARIFICATION_REQUIRED","status":"CLARIFICATION_REQUIRED",
                 "message":"請問你想查詢哪一年？","data":{"kind":"CLARIFICATION","missing":["YEAR"]},
                 "citations":[],"requiresApproval":false,"warnings":[]}
                """);
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, clarify)).isEmpty();
        JsonNode reportCompleted = JSON.readTree("""
                {"schemaVersion":"1.0","intent":"REPORT_STATUS","status":"COMPLETED","message":"完成。",
                 "data":null,"citations":[],"requiresApproval":false,"warnings":[]}
                """);
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, reportCompleted)).contains("STATUS_DATA_MISMATCH");
    }

    @Test
    void aWaitingResultIsOnlyAcceptedThroughSuspendForItsOwnResource() {
        AgentResultVerifier verifier = new AgentResultVerifier(null, null, null, null);
        // /complete can never store a pause: the model cannot skip the HITL step
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, WAITING_CONFIRMATION))
                .containsExactly("STATUS_DATA_MISMATCH");
        assertThat(verifier.verifyPending(job(JobType.HR_AGENT), null, WAITING_CONFIRMATION, "USER_CONFIRMATION",
                java.util.UUID.fromString(DRAFT_ID))).isEmpty();
        // wrong wait kind or another draft id
        assertThat(verifier.verifyPending(job(JobType.HR_AGENT), null, WAITING_CONFIRMATION, "MANAGER_APPROVAL",
                java.util.UUID.fromString(DRAFT_ID))).containsExactly("STATUS_DATA_MISMATCH");
        assertThat(verifier.verifyPending(job(JobType.HR_AGENT), null, WAITING_CONFIRMATION, "USER_CONFIRMATION",
                java.util.UUID.randomUUID())).containsExactly("STATUS_DATA_MISMATCH");
        // a report job cannot propose a leave draft
        assertThat(verifier.verifyPending(job(JobType.REPORT_AGENT), null, WAITING_CONFIRMATION, "USER_CONFIRMATION",
                java.util.UUID.fromString(DRAFT_ID))).containsExactly("STATUS_DATA_MISMATCH");
        // a pause must flag requiresApproval
        JsonNode noFlag = WAITING_CONFIRMATION.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) noFlag).put("requiresApproval", false);
        assertThat(verifier.verifyPending(job(JobType.HR_AGENT), null, noFlag, "USER_CONFIRMATION",
                java.util.UUID.fromString(DRAFT_ID))).containsExactly("APPROVAL_NOT_ALLOWED");
        // an invented number in the draft message is rejected
        JsonNode invented = WAITING_CONFIRMATION.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) invented).put("message", "共 4 個工作天。");
        assertThat(verifier.verifyPending(job(JobType.HR_AGENT), null, invented, "USER_CONFIRMATION",
                java.util.UUID.fromString(DRAFT_ID))).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
    }

    @Test
    void validationFailedBelongsToALeaveApplicationOnly() {
        AgentResultVerifier verifier = new AgentResultVerifier(null, null, null, null);
        JsonNode wrongIntent = JSON.readTree("""
                {"schemaVersion":"1.1","intent":"LEAVE_BALANCE","status":"VALIDATION_FAILED","message":"不符合規則。",
                 "data":{"kind":"LEAVE_VALIDATION","startDate":null,"endDate":null,"workingDays":null,
                         "requestedWorkingDays":15,"maxWorkingDaysPerRequest":10,"availableDays":null,
                         "violations":["EXCEEDS_MAX_PER_REQUEST"]},
                 "citations":[],"requiresApproval":false,"warnings":[]}
                """);
        assertThat(verifier.verify(job(JobType.HR_AGENT), null, wrongIntent)).containsExactly("STATUS_DATA_MISMATCH");
    }

    @Test
    void nullableValidationNumbersAreIgnoredByTheMessageCheck() {
        JsonNode data = JSON.readTree("""
                {"kind":"LEAVE_VALIDATION","startDate":null,"endDate":null,"workingDays":null,
                 "requestedWorkingDays":15,"maxWorkingDaysPerRequest":10,"availableDays":null,
                 "violations":["EXCEEDS_MAX_PER_REQUEST"]}
                """);
        assertThat(check("每次最多 10 個工作天，你要求 15 個工作天。", data)).isEmpty();
        assertThat(check("每次最多 12 個工作天。", data)).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
    }

    static List<String> whatIf(String json, int available) {
        List<String> v = new ArrayList<>();
        AgentResultVerifier.verifyWhatIf(available, JSON.readTree(json), v);
        return v;
    }

    @Test
    void whatIfRemainderIsRecomputedFromTheLiveBalance() {
        assertThat(whatIf("{}", 12)).isEmpty();
        assertThat(whatIf("{\"whatIfDays\":3,\"whatIfRemainingDays\":9}", 12)).isEmpty();
        assertThat(whatIf("{\"whatIfDays\":20,\"whatIfRemainingDays\":-8}", 12)).isEmpty();
        assertThat(whatIf("{\"whatIfDays\":3,\"whatIfRemainingDays\":10}", 12)).containsExactly("FACT_MISMATCH");
        assertThat(whatIf("{\"whatIfDays\":3}", 12)).containsExactly("FACT_MISMATCH");
        assertThat(whatIf("{\"whatIfRemainingDays\":9}", 12)).containsExactly("FACT_MISMATCH");
        assertThat(whatIf("{\"whatIfDays\":0,\"whatIfRemainingDays\":12}", 12)).containsExactly("FACT_MISMATCH");
        assertThat(whatIf("{\"whatIfDays\":\"3\",\"whatIfRemainingDays\":9}", 12)).containsExactly("FACT_MISMATCH");
        // the remainder is a data field, so the message may show it
        JsonNode data = JSON.readTree("""
                {"kind":"LEAVE_BALANCE","year":2026,"entitlementDays":15,"approvedDays":3,"reservedDays":0,
                 "availableDays":12,"whatIfDays":3,"whatIfRemainingDays":9}
                """);
        assertThat(check("如果再用 3 日，你 2026 年的年假會尚餘 9 日（目前尚餘 12 日）。", data)).isEmpty();
        assertThat(check("如果再用 3 日，你會尚餘 9 日。", BALANCE)).containsExactly("MESSAGE_UNVERIFIED_NUMBER");
    }
}
