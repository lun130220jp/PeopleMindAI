package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.AgentApi;
import com.peoplemind.ai.support.Api;
import com.peoplemind.ai.support.TestSecrets;
import com.peoplemind.ai.support.TestAiConfiguration.StubChatIntentRouter;
import com.peoplemind.ai.rag.ChatIntentRouter;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * (ADR-018): the Report Agent's backend side against the real application and
 * PostgreSQL. The worker side is driven over HTTP exactly as the Python report graph does it (claim, MCP
 * get_department_statistics / prepare_report_draft with the delegation token, suspend REPORT_APPROVAL, finalize,
 * complete). No model is involved: the summaries below are hand-written TEST-ONLY writer outputs, because what is
 * tested is Spring's deterministic part - golden SQL metrics, immutable snapshot, numeric reconciliation, HITL
 * separation of duties, publication exactly once, PDF export, tenant isolation and the n8n schedule.
 */
class ReportAgentIT extends AbstractIntegrationTest {

    private static final String PERIOD = "2026-10";

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    StubChatIntentRouter chatRouter;
    @Autowired
    PostgreSQLContainer postgres;

    AgentApi agent;
    Api api;
    String helen;

    @AfterEach
    void resetChatRouter() {
        chatRouter.intent = ChatIntentRouter.Intent.KNOWLEDGE_QA;
    }

    @BeforeEach
    void setUp() {
        agent = new AgentApi(port);
        api = agent.api();
        helen = api.token("apex", "helen");
        // isolate tests: no active agent job of an earlier test may be claimed by this one (test-only cleanup)
        jdbc.sql("""
                UPDATE agent_jobs SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL, completed_at = now(),
                       wait_kind = NULL, wait_resource_id = NULL, wait_expires_at = NULL, resume_json = NULL,
                       pending_result_json = NULL
                 WHERE job_type IN ('HR_AGENT', 'REPORT_AGENT')
                   AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL')
                """).update();
    }

    // ------------------------------------------------------------------------------------------- helpers

    Api.Response createReport(String token, String period, UUID departmentId, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("template", "HR_MONTHLY");
        body.put("period", period);
        if (departmentId != null) {
            body.put("departmentId", departmentId.toString());
        }
        return api.post("/api/v1/reports", token, Api.json(body), Map.of("Idempotency-Key", key));
    }

    JsonNode claim(String expectedJobId) {
        Api.Response r = agent.claim();
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.json().path("jobId").asString()).isEqualTo(expectedJobId);
        return r.json();
    }

    JsonNode statistics(JsonNode claim, Map<String, ?> args) {
        AgentApi.Rpc rpc = agent.callTool(claim.path("delegationToken").asString(), "get_department_statistics", args);
        assertThat(rpc.toolError()).as(rpc.raw()).isFalse();
        return rpc.structured();
    }

    AgentApi.Rpc prepare(JsonNode claim, String snapshotId, Map<String, Object> summary) {
        return agent.callTool(claim.path("delegationToken").asString(), "prepare_report_draft",
                Map.of("reportType", "HR_MONTHLY", "period", PERIOD, "metricSnapshotId", snapshotId,
                        "summary", summary));
    }

    static Map<String, Object> summary(String headline, List<String> findings, Map<String, Object> refs) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("headline", headline);
        s.put("keyFindings", findings);
        s.put("risks", List.of());
        s.put("metricReferences", refs.entrySet().stream()
                .map(e -> Map.of("key", e.getKey(), "value", e.getValue())).toList());
        s.put("sourceRefs", List.of());
        return s;
    }

    /** TEST-ONLY writer output in the shape the Python graph produces (placeholders + code-built references). */
    static Map<String, Object> goodSummary() {
        Map<String, Object> refs = new LinkedHashMap<>();
        refs.put("headcount.current", 120);
        refs.put("headcount.previous", 112);
        refs.put("headcountGrowth", 7.14);
        refs.put("newJoiners.current", 11);
        refs.put("departures.current", 3);
        refs.put("leaveUsageDays.topIncrease.change", 7);
        return summary("{{period.current}} {{scope.name}} 在職人數 {{headcount.current}} 人",
                List.of("在職人數由 {{headcount.previous}} 增至 {{headcount.current}}，增長 {{headcountGrowth}}",
                        "新入職 {{newJoiners.current}} 人，離職 {{departures.current}} 人",
                        "{{leaveUsageDays.topIncrease.department}} 的年假使用日數增加最多（{{leaveUsageDays.topIncrease.change}} 日）"),
                refs);
    }

    static Map<String, Object> reportResult(String status, String reportStatus, String reportId, int version,
            String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "REPORT_STATUS");
        data.put("reportId", reportId);
        data.put("status", reportStatus);
        data.put("period", PERIOD);
        data.put("scopeType", "TENANT");
        data.put("versionNumber", version);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("schemaVersion", "1.2");
        r.put("intent", "REPORT_GENERATION");
        r.put("status", status);
        r.put("message", message);
        r.put("data", data);
        r.put("citations", List.of());
        r.put("requiresApproval", status.startsWith("WAITING_"));
        r.put("warnings", List.of());
        return r;
    }

    Api.Response suspend(JsonNode claim, String reportId, int version) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("waitFor", "REPORT_APPROVAL");
        body.put("resourceId", reportId);
        body.put("result", reportResult("WAITING_APPROVAL", "WAITING_APPROVAL", reportId, version,
                "HR 月報 " + PERIOD + "（第 " + version + " 版）已通過數字核對，正等待獨立 HR Manager 審批；批准後才會發布。"));
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/suspend", body);
    }

    Api.Response finalizeReport(JsonNode claim, String reportId, String approvalId, String key) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("reportId", reportId);
        body.put("approvalId", approvalId);
        body.put("idempotencyKey", key);
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/finalize/report", body);
    }

    Api.Response complete(JsonNode claim, Map<String, Object> result) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("result", result);
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/complete", body);
    }

    Api.Response decide(String token, String approvalId, String decision, long version) {
        return api.post("/api/v1/approvals/" + approvalId + "/decide", token,
                Api.json(Map.of("decision", decision, "version", version)),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
    }

    JsonNode approvalFor(String token, String reportId) {
        for (JsonNode a : api.get("/api/v1/approvals?status=PENDING", token).json()) {
            if (a.path("resourceId").asString().equals(reportId)) {
                return a;
            }
        }
        return null;
    }

    String jobStatus(String jobId) {
        return jdbc.sql("SELECT status FROM agent_jobs WHERE id = :id").param("id", UUID.fromString(jobId))
                .query(String.class).single();
    }

    UUID department(String tenant, String code) {
        return jdbc.sql("""
                SELECT d.id FROM departments d JOIN tenants t ON t.id = d.tenant_id WHERE t.code = :t AND d.code = :c
                """).param("t", tenant).param("c", code).query(UUID.class).single();
    }

    Api.Response service(HttpMethod method, String path, String secret, String body) {
        Map<String, String> headers = secret == null ? Map.of() : Map.of("Authorization", "Service " + secret);
        return api.send(method, path, null, body, headers);
    }

    /** created by helen, claimed, numbers snapshotted: the starting point of most tests */
    record Started(String reportId, String jobId, JsonNode claim, JsonNode stats) {
        String snapshotId() {
            return stats.path("metricSnapshotId").asString();
        }
    }

    Started start() {
        Api.Response created = createReport(helen, PERIOD, null, UUID.randomUUID().toString());
        assertThat(created.status()).as(created.raw()).isEqualTo(202);
        String reportId = created.json().path("reportId").asString();
        String jobId = created.json().path("jobId").asString();
        JsonNode claim = claim(jobId);
        return new Started(reportId, jobId, claim, statistics(claim, Map.of("period", PERIOD)));
    }

    // --------------------------------------------------------------------------------------------- tests

    @Test
    void chatReportGenerationUsesRealReportToolsAndIndependentHumanApproval() {
        chatRouter.intent = ChatIntentRouter.Intent.REPORT_GENERATION;
        Api.ChatResult chat = api.chat(helen, Map.of("message", "generate 2026-10 hr report"));
        assertThat(chat.answer()).contains("HR 月報生成任務", "獨立 HR Manager").doesNotContain("請假");
        assertThat(chat.names()).doesNotContain("retrieval_started");
        String jobId = chat.first("completed").data().path("jobId").asString();
        String conversationId = chat.first("completed").data().path("conversationId").asString();
        JsonNode claim = claim(jobId);
        assertThat(claim.path("jobType").asString()).isEqualTo("REPORT_AGENT");
        assertThat(claim.path("scopes").toString()).contains("report:draft").doesNotContain("leave:draft");
        JsonNode stats = statistics(claim, Map.of("period", PERIOD));
        AgentApi.Rpc prepared = prepare(claim, stats.path("metricSnapshotId").asString(), goodSummary());
        assertThat(prepared.toolError()).as(prepared.raw()).isFalse();
        String reportId = prepared.structured().path("reportId").asString();
        assertThat(suspend(claim, reportId, 1).status()).isEqualTo(200);
        JsonNode waiting = api.get("/api/v1/agent-jobs/" + jobId, helen).json();
        assertThat(waiting.path("status").asString()).isEqualTo("WAITING_APPROVAL");
        assertThat(waiting.path("result").path("data").path("reportId").asString()).isEqualTo(reportId);
        assertThat(api.get("/api/v1/agent-jobs?conversationId=" + conversationId, helen)
                .json().path("items").path(0).path("jobType").asString()).isEqualTo("REPORT_AGENT");
        String sam = api.token("apex", "sam");
        JsonNode approval = approvalFor(sam, reportId);
        assertThat(approval).isNotNull();
        String approvalId = approval.path("id").asString();
        long version = approval.path("version").asLong();
        assertThat(decide(helen, approvalId, "APPROVE", version).status()).isEqualTo(403);
        assertThat(api.get("/api/v1/reports/" + reportId, helen).json().path("status").asString())
                .isEqualTo("WAITING_APPROVAL");
        assertThat(decide(sam, approvalId, "APPROVE", version).status()).isEqualTo(200);
        JsonNode resumed = claim(jobId);
        assertThat(finalizeReport(resumed, reportId, approvalId,
                resumed.path("resume").path("idempotencyKey").asString()).status()).isEqualTo(200);
        assertThat(complete(resumed, reportResult("COMPLETED", "PUBLISHED", reportId, 1,
                "HR 月報 " + PERIOD + "（第 1 版）已獲獨立 HR Manager 批准並發布，PDF 匯出已排程。")).status())
                .isEqualTo(200);

        // A status question reads the report; it never receives report:draft or creates another report.
        chatRouter.intent = ChatIntentRouter.Intent.REPORT_STATUS;
        Api.ChatResult statusChat = api.chat(helen, Map.of("message", "查詢報告 " + reportId + " 狀態",
                "conversationId", conversationId));
        assertThat(statusChat.answer()).contains("正在查詢 HR 報告狀態").doesNotContain("請假", "提交");
        JsonNode statusClaim = claim(statusChat.first("completed").data().path("jobId").asString());
        assertThat(statusClaim.path("scopes").toString()).doesNotContain("report:draft", "leave:draft");
        AgentApi.Rpc status = agent.callTool(statusClaim.path("delegationToken").asString(), "get_report_status",
                Map.of("reportId", reportId));
        assertThat(status.toolError()).as(status.raw()).isFalse();
        assertThat(status.structured().path("status").asString()).isEqualTo("PUBLISHED");
        Map<String, Object> statusResult = reportResult("COMPLETED", "PUBLISHED", reportId, 1,
                "HR 月報 " + PERIOD + " 已發布。");
        statusResult.put("intent", "REPORT_STATUS");
        assertThat(complete(statusClaim, statusResult).status()).isEqualTo(200);
        assertThat(api.get("/api/v1/reports/" + reportId, api.token("nova", "amy")).status()).isEqualTo(404);
    }

    @Test
    void reportChatDeniesEmployeesAndIncompleteMonthsCreateNoReport() {
        chatRouter.intent = ChatIntentRouter.Intent.REPORT_GENERATION;
        Api.ChatResult denied = api.chat(api.token("apex", "david"), Map.of("message", "generate 2026-10 hr report"));
        assertThat(denied.errorCode()).isEqualTo("REPORT_NOT_PERMITTED");
        String deniedConversation = denied.first("request_started").data().path("conversationId").asString();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_jobs WHERE conversation_id = :c")
                .param("c", UUID.fromString(deniedConversation)).query(Long.class).single()).isZero();
        Api.ChatResult chat = api.chat(helen, Map.of("message", "generate 2026-12 hr report"));
        String jobId = chat.first("completed").data().path("jobId").asString();
        JsonNode claim = claim(jobId);
        AgentApi.Rpc future = agent.callTool(claim.path("delegationToken").asString(), "get_department_statistics",
                Map.of("period", "2026-12"));
        assertThat(future.toolError()).isTrue();
        assertThat(future.toolErrorCode()).isEqualTo("PERIOD_NOT_COMPLETE");
        assertThat(jdbc.sql("SELECT count(*) FROM reports WHERE agent_job_id = :j")
                .param("j", UUID.fromString(jobId)).query(Long.class).single()).isZero();
        Map<String, Object> clarification = new LinkedHashMap<>();
        clarification.put("schemaVersion", "1.2");
        clarification.put("intent", "REPORT_GENERATION");
        clarification.put("status", "CLARIFICATION_REQUIRED");
        clarification.put("message", "只可以為已完結的月份生成 HR 月報，請選擇上一個月或更早的月份。");
        clarification.put("data", Map.of("kind", "CLARIFICATION", "missing", List.of("PERIOD")));
        clarification.put("citations", List.of());
        clarification.put("requiresApproval", false);
        clarification.put("warnings", List.of());
        assertThat(complete(claim, clarification).status()).isEqualTo(200);
        assertThat(api.get("/api/v1/agent-jobs/" + jobId, helen).json().path("result").path("status").asString())
                .isEqualTo("CLARIFICATION_REQUIRED");

        Api.ChatResult scoped = api.chat(helen, Map.of("message", "生成 2026-10 IT 部門 HR 月報"));
        String scopedJob = scoped.first("completed").data().path("jobId").asString();
        JsonNode scopedClaim = claim(scopedJob);
        clarification.put("message", "聊天目前只支援整間公司的 HR 月報。部門月報請到「報告」頁面選擇你有權限的部門後生成。");
        clarification.put("data", Map.of("kind", "CLARIFICATION", "missing", List.of("REPORT_SCOPE")));
        assertThat(complete(scopedClaim, clarification).status()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(*) FROM reports WHERE agent_job_id = :j")
                .param("j", UUID.fromString(scopedJob)).query(Long.class).single()).isZero();
    }

    /**
     * Exit criterion: the Apex October report has Headcount 120 / Joiners 11 / Departures 3 from real SQL
     * (R01-R06 golden values), is validated against the snapshot, approved by an independent HR Manager, published
     * exactly once and exported to a PDF that only the right tenant can download (E2E-12, E2E-13, S08).
     */
    @Test
    void goldenReportIsReconciledApprovedIndependentlyPublishedOnceAndExported() throws Exception {
        String key = UUID.randomUUID().toString();
        Api.Response created = createReport(helen, PERIOD, null, key);
        assertThat(created.status()).as(created.raw()).isEqualTo(202);
        String reportId = created.json().path("reportId").asString();
        String jobId = created.json().path("jobId").asString();
        // same Idempotency-Key -> same report and job, nothing new queued
        Api.Response replay = createReport(helen, PERIOD, null, key);
        assertThat(replay.json().path("reportId").asString()).isEqualTo(reportId);
        assertThat(replay.json().path("jobId").asString()).isEqualTo(jobId);
        assertThat(createReport(helen, "2026-09", null, key).status()).isEqualTo(409);

        JsonNode claim = claim(jobId);
        assertThat(claim.path("jobType").asString()).isEqualTo("REPORT_AGENT");
        assertThat(claim.path("scopes").toString()).contains("report:read", "report:draft");
        JsonNode params = claim.path("input").path("reportParameters");
        assertThat(params.path("reportId").asString()).isEqualTo(reportId);
        assertThat(params.path("period").asString()).isEqualTo(PERIOD);

        // R01-R05: golden SQL aggregation
        JsonNode stats = statistics(claim, Map.of("period", PERIOD));
        JsonNode m = stats.path("metrics");
        assertThat(m.path("current").path("headcount").asInt()).isEqualTo(120);
        assertThat(m.path("previous").path("headcount").asInt()).isEqualTo(112);
        assertThat(m.path("headcountGrowth").decimalValue()).isEqualByComparingTo(new BigDecimal("0.0714"));
        assertThat(m.path("current").path("newJoiners").asInt()).isEqualTo(11);
        assertThat(m.path("current").path("departures").asInt()).isEqualTo(3);
        assertThat(m.path("current").path("leaveUsageDays").asInt()).isEqualTo(106);
        assertThat(m.path("previous").path("leaveUsageDays").asInt()).isEqualTo(90);
        // the totals are the sum of the department breakdown
        int sum = 0;
        String topLeave = null;
        int topLeaveChange = Integer.MIN_VALUE;
        for (JsonNode d : m.path("departmentBreakdown")) {
            sum += d.path("current").path("headcount").asInt();
            int change = d.path("current").path("leaveUsageDays").asInt() - d.path("previous").path("leaveUsageDays").asInt();
            if (change > topLeaveChange) {
                topLeaveChange = change;
                topLeave = d.path("departmentCode").asString();
            }
        }
        assertThat(sum).isEqualTo(120);
        // R06: the department with the largest annual-leave increase is IT, +7 days
        assertThat(topLeave).isEqualTo("IT");
        assertThat(topLeaveChange).isEqualTo(7);
        Map<String, JsonNode> facts = new LinkedHashMap<>();
        stats.path("facts").forEach(f -> facts.put(f.path("key").asString(), f));
        assertThat(facts.get("leaveUsageDays.changePct").path("display").asString()).isEqualTo("+17.78%");
        assertThat(facts.get("headcountGrowth").path("value").decimalValue()).isEqualByComparingTo("7.14");
        assertThat(facts.get("leaveUsageDays.topIncrease.change").path("value").asInt()).isEqualTo(7);

        // consistent snapshot: a retried call reuses the job's snapshot; the stored checksum is the canonical hash
        // of {schemaVersion, period, comparisonPeriod, scope, metrics}
        String snapshotId = stats.path("metricSnapshotId").asString();
        assertThat(statistics(claim, Map.of("period", PERIOD)).path("metricSnapshotId").asString()).isEqualTo(snapshotId);
        String storedJson = jdbc.sql("SELECT metrics_json::text FROM metric_snapshots WHERE id = :id")
                .param("id", UUID.fromString(snapshotId)).query(String.class).single();
        assertThat(MetricSnapshotService.checksum(PERIOD, "2026-09", "TENANT", null,
                CanonicalJson.MAPPER.readTree(storedJson))).isEqualTo(stats.path("checksum").asString());
        // a report job only gets its own period
        AgentApi.Rpc otherPeriod = agent.callTool(claim.path("delegationToken").asString(), "get_department_statistics",
                Map.of("period", "2026-09"));
        assertThat(otherPeriod.toolError()).isTrue();

        // numeric reconciliation: a fabricated number never becomes a report version
        Map<String, Object> fabricated = summary("在職人數 {{headcount.current}} 人", List.of("在職 {{headcount.current}}"),
                Map.of("headcount.current", 125));
        JsonNode rejected = prepare(claim, snapshotId, fabricated).structured();
        assertThat(rejected.path("validationResult").path("valid").asBoolean()).isFalse();
        assertThat(rejected.path("validationResult").path("errors").toString()).contains("METRIC_MISMATCH:headcount.current");
        assertThat(rejected.path("version").asInt()).isZero();
        Map<String, Object> typed = summary("在職人數 125 人，增長 7%", List.of("在職 {{headcount.current}}"),
                Map.of("headcount.current", 120));
        JsonNode literal = prepare(claim, snapshotId, typed).structured();
        assertThat(literal.path("validationResult").path("errors").toString()).contains("LITERAL_NUMBER");
        Map<String, Object> causal = summary("在職人數 {{headcount.current}} 人，因為招聘季", List.of("在職 {{headcount.current}}"),
                Map.of("headcount.current", 120));
        assertThat(prepare(claim, snapshotId, causal).structured().path("validationResult").path("errors").toString())
                .contains("CAUSAL_SPECULATION");
        assertThat(jdbc.sql("SELECT count(*) FROM report_versions WHERE report_id = :r")
                .param("r", UUID.fromString(reportId)).query(Integer.class).single()).isZero();

        JsonNode draft = prepare(claim, snapshotId, goodSummary()).structured();
        assertThat(draft.path("validationResult").path("valid").asBoolean()).as(draft.toString()).isTrue();
        assertThat(draft.path("version").asInt()).isEqualTo(1);
        assertThat(draft.path("contentHash").asString()).hasSize(64);

        Api.Response waiting = suspend(claim, reportId, 1);
        assertThat(waiting.status()).as(waiting.raw()).isEqualTo(200);
        assertThat(waiting.json().path("status").asString()).isEqualTo("WAITING_APPROVAL");
        JsonNode view = api.get("/api/v1/reports/" + reportId, helen).json();
        assertThat(view.path("status").asString()).isEqualTo("WAITING_APPROVAL");
        assertThat(view.path("rendered").path("headline").asString()).isEqualTo("2026-10 Apex Technologies 在職人數 120 人");
        assertThat(view.path("rendered").path("keyFindings").get(2).asString()).isEqualTo("IT 的年假使用日數增加最多（+7 日）");
        assertThat(view.path("metricSnapshotChecksum").asString()).isEqualTo(stats.path("checksum").asString());
        assertThat(view.path("pdfAvailable").asBoolean()).isFalse();
        // an unpublished report cannot be downloaded
        assertThat(api.get("/api/v1/reports/" + reportId + "/download", helen).status()).isEqualTo(409);

        // HITL: the creator cannot approve, a non-assigned user cannot, the independent HR Manager can
        String sam = api.token("apex", "sam");
        JsonNode approval = approvalFor(sam, reportId);
        assertThat(approval).as("sam is the independent approver").isNotNull();
        assertThat(approvalFor(helen, reportId)).isNull();
        String approvalId = approval.path("id").asString();
        long approvalVersion = approval.path("version").asLong();
        Api.Response self = decide(helen, approvalId, "APPROVE", approvalVersion);
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.errorCode()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        Api.Response notAssigned = decide(api.token("apex", "mary"), approvalId, "APPROVE", approvalVersion);
        assertThat(notAssigned.status()).isEqualTo(403);
        assertThat(jobStatus(jobId)).isEqualTo("WAITING_APPROVAL");
        Api.Response approved = decide(sam, approvalId, "APPROVE", approvalVersion);
        assertThat(approved.status()).as(approved.raw()).isEqualTo(200);
        assertThat(jobStatus(jobId)).isEqualTo("RESUMING");
        // the approval alone publishes nothing
        assertThat(api.get("/api/v1/reports/" + reportId, helen).json().path("status").asString())
                .isEqualTo("WAITING_APPROVAL");

        JsonNode resumed = claim(jobId);
        assertThat(resumed.path("resume").path("kind").asString()).isEqualTo("REPORT_DECISION");
        assertThat(resumed.path("resume").path("decision").asString()).isEqualTo("APPROVED");
        String publishKey = resumed.path("resume").path("idempotencyKey").asString();
        Api.Response wrongKey = finalizeReport(resumed, reportId, approvalId, UUID.randomUUID().toString());
        assertThat(wrongKey.status()).isEqualTo(409);
        Api.Response published = finalizeReport(resumed, reportId, approvalId, publishKey);
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        assertThat(published.json().path("status").asString()).isEqualTo("PUBLISHED");
        assertThat(published.json().path("reportVersion").asInt()).isEqualTo(1);
        Api.Response again = finalizeReport(resumed, reportId, approvalId, publishKey);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json().path("replayed").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'REPORT_PUBLISHED' AND aggregate_id = :r")
                .param("r", UUID.fromString(reportId)).query(Integer.class).single()).isEqualTo(1);
        Api.Response done = complete(resumed, reportResult("COMPLETED", "PUBLISHED", reportId, 1,
                "HR 月報 " + PERIOD + "（第 1 版）已獲獨立 HR Manager 批准並發布，PDF 匯出已排程。"));
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(jobStatus(jobId)).isEqualTo("SUCCEEDED");

        // PDF export (background worker) -> download by the right users only
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        JsonNode pub = api.get("/api/v1/reports/" + reportId, helen).json();
        while (!pub.path("pdfAvailable").asBoolean() && Instant.now().isBefore(deadline)) {
            Thread.sleep(500);
            pub = api.get("/api/v1/reports/" + reportId, helen).json();
        }
        assertThat(pub.path("status").asString()).isEqualTo("PUBLISHED");
        assertThat(pub.path("pdfAvailable").asBoolean()).isTrue();
        assertThat(pub.path("approval").path("status").asString()).isEqualTo("APPROVED");
        Api.Binary pdf = api.download("/api/v1/reports/" + reportId + "/download", helen);
        assertThat(pdf.status()).isEqualTo(200);
        assertThat(pdf.headers().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(new String(pdf.body(), 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument doc = Loader.loadPDF(pdf.body())) {
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("HR 月報", "HR Monthly Report", "2026-10 Apex Technologies 在職人數 120 人",
                    "新入職 11 人，離職 3 人", "+7.14%", "+17.78%", "IT 的年假使用日數增加最多（+7 日）",
                    stats.path("checksum").asString());
        }
        String pdfHash = jdbc.sql("SELECT pdf_sha256 FROM report_versions WHERE report_id = :r")
                .param("r", UUID.fromString(reportId)).query(String.class).single();
        assertThat(CanonicalJson.sha256Bytes(pdf.body())).isEqualTo(pdfHash);
        assertThat(api.download("/api/v1/reports/" + reportId + "/download", sam).status()).isEqualTo(200);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_logs WHERE action = 'REPORT_DOWNLOAD' AND resource_id = :r AND result = 'SUCCESS'
                """).param("r", UUID.fromString(reportId)).query(Integer.class).single()).isEqualTo(2);
        // S08: another tenant - even its admin and HR Manager - sees 404, as does an employee of the same tenant
        for (String[] u : new String[][] {{"nova", "tom"}, {"nova", "amy"}, {"apex", "david"}}) {
            String token = api.token(u[0], u[1]);
            assertThat(api.download("/api/v1/reports/" + reportId + "/download", token).status()).as(u[1]).isEqualTo(404);
            assertThat(api.get("/api/v1/reports/" + reportId, token).status()).as(u[1]).isEqualTo(404);
        }
        // a published version is immutable for the application role (trigger trg_report_versions_immutable)
        assertThatThrownBy(() -> jdbc.sql("UPDATE report_versions SET summary_json = '{}'::jsonb WHERE report_id = :r")
                .param("r", UUID.fromString(reportId)).update()).isInstanceOf(DataAccessException.class);
        // V015: the runtime role cannot delete the evidence of a version either (independent review L6)
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM report_sources WHERE report_version_id IN"
                + " (SELECT id FROM report_versions WHERE report_id = :r)")
                .param("r", UUID.fromString(reportId)).update()).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM report_versions WHERE report_id = :r")
                .param("r", UUID.fromString(reportId)).update()).isInstanceOf(DataAccessException.class);
    }

    /** The approver rejects: the job completes with the decision and the report is never published. */
    @Test
    void rejectedReportIsNeverPublished() {
        Started s = start();
        assertThat(prepare(s.claim(), s.snapshotId(), goodSummary()).structured().path("version").asInt()).isEqualTo(1);
        assertThat(suspend(s.claim(), s.reportId(), 1).status()).isEqualTo(200);
        String sam = api.token("apex", "sam");
        JsonNode approval = approvalFor(sam, s.reportId());
        assertThat(decide(sam, approval.path("id").asString(), "REJECT", approval.path("version").asLong()).status())
                .isEqualTo(200);
        // REPORT_REJECTED goes to the report subscribers (ADR-019): the deciding approver and the creator
        List<String> recipients = jdbc.sql("""
                SELECT u.username FROM outbox_events o
                  CROSS JOIN LATERAL jsonb_array_elements_text(o.payload -> 'recipientUserIds') AS r(id)
                  JOIN users u ON u.id = CAST(r.id AS uuid)
                 WHERE o.event_type = 'REPORT_REJECTED' AND o.aggregate_id = :r ORDER BY 1
                """).param("r", UUID.fromString(s.reportId())).query(String.class).list();
        assertThat(recipients).containsExactly("helen", "sam");
        JsonNode resumed = claim(s.jobId());
        assertThat(resumed.path("resume").path("decision").asString()).isEqualTo("REJECTED");
        assertThat(resumed.path("resume").path("idempotencyKey").isNull()).isTrue();
        // nothing can be published with a rejected approval
        Api.Response sneaky = finalizeReport(resumed, s.reportId(), approval.path("id").asString(),
                UUID.randomUUID().toString());
        assertThat(sneaky.status()).isEqualTo(409);
        assertThat(complete(resumed, reportResult("COMPLETED", "REJECTED", s.reportId(), 1,
                "HR 月報 " + PERIOD + "（第 1 版）已被 HR Manager 拒絕，報告不會發布。")).status()).isEqualTo(200);
        JsonNode view = api.get("/api/v1/reports/" + s.reportId(), helen).json();
        assertThat(view.path("status").asString()).isEqualTo("REJECTED");
        assertThat(view.path("publishedAt").isNull()).isTrue();
        assertThat(api.get("/api/v1/reports/" + s.reportId() + "/download", helen).status()).isEqualTo(409);
    }

    /**
     * The runtime role cannot change a snapshot at all; a snapshot tampered with by the schema owner is detected
     * by its checksum and blocks the draft (fail closed).
     */
    @Test
    void snapshotsAreImmutableAndTamperingFailsClosed() throws Exception {
        Started s = start();
        assertThatThrownBy(() -> jdbc.sql("UPDATE metric_snapshots SET checksum = checksum WHERE id = :id")
                .param("id", UUID.fromString(s.snapshotId())).update()).isInstanceOf(DataAccessException.class);
        // TEST-ONLY tampering with the owner credentials (no runtime component holds them)
        try (Connection owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
                PreparedStatement ps = owner.prepareStatement("UPDATE metric_snapshots SET metrics_json ="
                        + " jsonb_set(metrics_json, '{current,headcount}', '125') WHERE id = ?")) {
            ps.setObject(1, UUID.fromString(s.snapshotId()));
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        AgentApi.Rpc r = prepare(s.claim(), s.snapshotId(), goodSummary());
        assertThat(r.toolError()).as(r.raw()).isTrue();
        assertThat(r.toolErrorCode()).isEqualTo("SNAPSHOT_INTEGRITY_FAILED");
        assertThat(jdbc.sql("SELECT count(*) FROM report_versions WHERE report_id = :r")
                .param("r", UUID.fromString(s.reportId())).query(Integer.class).single()).isZero();
    }

    /** tenant report = HR Manager; department report = that department's manager or HR Manager. */
    @Test
    void reportScopeIsEnforcedPerRole() {
        UUID it = department("apex", "IT");
        UUID fin = department("apex", "FIN");
        for (String user : List.of("david", "mary", "john", "alice")) {
            Api.Response r = createReport(api.token("apex", user), PERIOD, null, UUID.randomUUID().toString());
            assertThat(r.status()).as(user).isEqualTo(403);
            assertThat(r.errorCode()).as(user).isEqualTo("REPORT_NOT_PERMITTED");
        }
        String john = api.token("apex", "john");
        assertThat(createReport(john, PERIOD, fin, UUID.randomUUID().toString()).status()).isEqualTo(403);
        Api.Response own = createReport(john, PERIOD, it, UUID.randomUUID().toString());
        assertThat(own.status()).as(own.raw()).isEqualTo(202);
        // the department report job only ever sees its department
        JsonNode claim = claim(own.json().path("jobId").asString());
        AgentApi.Rpc wide = agent.callTool(claim.path("delegationToken").asString(), "get_department_statistics",
                Map.of("period", PERIOD));
        assertThat(wide.toolError()).isTrue();
        JsonNode dept = statistics(claim, Map.of("period", PERIOD, "departmentId", it.toString()));
        assertThat(dept.path("scope").path("type").asString()).isEqualTo("DEPARTMENT");
        assertThat(dept.path("metrics").path("departmentBreakdown").size()).isEqualTo(1);
        assertThat(dept.path("metrics").path("departmentBreakdown").get(0).path("departmentCode").asString())
                .isEqualTo("IT");
        // regression: an N/A fact (IT had no departures in 2026-09) is referenced with value null; the MCP
        // transport must deliver the null unchanged (it used to be dropped -> INVALID_ARGUMENTS)
        Map<String, JsonNode> deptFacts = new LinkedHashMap<>();
        dept.path("facts").forEach(f -> deptFacts.put(f.path("key").asString(), f));
        assertThat(deptFacts.get("departures.changePct").path("value").isNull()).as(deptFacts.toString()).isTrue();
        Map<String, Object> na = new LinkedHashMap<>();
        na.put("key", "departures.changePct");
        na.put("value", null);
        Map<String, Object> deptSummary = summary("{{period.current}} {{scope.name}} 在職人數 {{headcount.current}} 人",
                List.of("在職 {{headcount.current}} 人"), Map.of("headcount.current", 42));
        deptSummary.put("risks", List.of("離職人數變動率：{{departures.changePct}}"));
        deptSummary.put("metricReferences", List.of(Map.of("key", "headcount.current", "value", 42), na));
        AgentApi.Rpc deptDraft = agent.callTool(claim.path("delegationToken").asString(), "prepare_report_draft",
                Map.of("reportType", "HR_MONTHLY", "period", PERIOD, "metricSnapshotId",
                        dept.path("metricSnapshotId").asString(), "summary", deptSummary, "departmentId", it.toString()));
        assertThat(deptDraft.toolError()).as(deptDraft.raw()).isFalse();
        assertThat(deptDraft.structured().path("validationResult").path("valid").asBoolean()).as(deptDraft.raw())
                .isTrue();
        assertThat(deptDraft.structured().path("version").asInt()).isEqualTo(1);
        // incomplete month, unknown department, other tenant's department
        Api.Response current = createReport(helen, "2026-11", null, UUID.randomUUID().toString());
        assertThat(current.status()).isEqualTo(422);
        assertThat(current.errorCode()).isEqualTo("PERIOD_NOT_COMPLETE");
        assertThat(createReport(helen, PERIOD, UUID.randomUUID(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(createReport(api.token("nova", "amy"), PERIOD, it, UUID.randomUUID().toString()).status())
                .isIn(403, 404);
        // a report of another user is invisible until published
        assertThat(api.get("/api/v1/reports/" + own.json().path("reportId").asString(), helen).status())
                .isEqualTo(404);
    }

    /**
     * n8n WF-03 (E2E-16): the monthly trigger creates one scheduled job per active tenant, owned by the tenant's
     * Report Scheduler service principal; a repeated trigger is idempotent. The n8n credential can do nothing else.
     */
    @Test
    void monthlyScheduleIsIdempotentAndTheN8nCredentialIsNarrow() {
        String path = "/internal/v1/workflow/reports/monthly";
        assertThat(service(HttpMethod.POST, path, null, "{}").status()).isEqualTo(401);
        assertThat(service(HttpMethod.POST, path, TestSecrets.AGENT_SERVICE_SECRET, "{}").status()).isIn(401, 403);
        Api.Response first = service(HttpMethod.POST, path, TestSecrets.N8N_SERVICE_SECRET, "{}");
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        Map<String, JsonNode> byTenant = new LinkedHashMap<>();
        first.json().path("reports").forEach(r -> byTenant.put(r.path("tenantCode").asString(), r));
        assertThat(byTenant.keySet()).contains("apex", "nova");
        JsonNode apex = byTenant.get("apex");
        assertThat(apex.path("period").asString()).isEqualTo(PERIOD);
        assertThat(apex.path("status").asString()).isIn("CREATED", "EXISTING");
        Api.Response second = service(HttpMethod.POST, path, TestSecrets.N8N_SERVICE_SECRET, "{}");
        for (JsonNode r : second.json().path("reports")) {
            JsonNode before = byTenant.get(r.path("tenantCode").asString());
            assertThat(r.path("status").asString()).isEqualTo("EXISTING");
            assertThat(r.path("reportId").asString()).isEqualTo(before.path("reportId").asString());
            assertThat(r.path("jobId").asString()).isEqualTo(before.path("jobId").asString());
        }
        UUID apexReport = UUID.fromString(apex.path("reportId").asString());
        Map<String, Object> row = jdbc.sql("""
                SELECT r.origin, r.scope_type, u.username, u.principal_type, j.job_type, j.status
                  FROM reports r JOIN users u ON u.tenant_id = r.tenant_id AND u.id = r.created_by
                  JOIN agent_jobs j ON j.tenant_id = r.tenant_id AND j.id = r.agent_job_id
                 WHERE r.id = :r
                """).param("r", apexReport).query().singleRow();
        assertThat(row).containsEntry("origin", "SCHEDULE").containsEntry("scope_type", "TENANT")
                .containsEntry("username", ReportService.SCHEDULER_USERNAME).containsEntry("principal_type", "SERVICE")
                .containsEntry("job_type", "REPORT_AGENT");

        // the n8n credential cannot approve, claim jobs, call the model or read reports
        String n8n = TestSecrets.N8N_SERVICE_SECRET;
        assertThat(service(HttpMethod.GET, "/api/v1/approvals?status=PENDING", n8n, null).status()).isEqualTo(401);
        assertThat(service(HttpMethod.POST, "/api/v1/approvals/" + UUID.randomUUID() + "/decide", n8n,
                "{\"decision\":\"APPROVE\",\"version\":0}").status()).isEqualTo(401);
        assertThat(service(HttpMethod.GET, "/api/v1/reports/" + apexReport, n8n, null).status()).isEqualTo(401);
        assertThat(service(HttpMethod.POST, "/internal/v1/jobs/claim", n8n, "{}").status()).isIn(401, 403);
        assertThat(service(HttpMethod.POST, "/internal/v1/model/generate", n8n, "{}").status()).isIn(401, 403);
        // the scheduler principal can never log in, and an admin cannot hand out its role
        assertThat(api.login("apex", ReportService.SCHEDULER_USERNAME, "any-password-123").status()).isEqualTo(401);
        String alice = api.token("apex", "alice");
        Api.Response grant = api.post("/api/v1/users", alice, Api.json(Map.of("username", "fake-scheduler",
                "password", "Sch3duler-pass-2026", "displayName", "Fake", "roles", List.of("REPORT_SCHEDULER"))));
        assertThat(grant.status()).isEqualTo(422);
        assertThat(grant.errorCode()).isEqualTo("SERVICE_ROLE_RESERVED");
        // nor create a human account under the scheduler's reserved username (independent review L7)
        Api.Response squat = api.post("/api/v1/users", alice, Api.json(Map.of("username", "report-scheduler",
                "password", "Sch3duler-pass-2026", "displayName", "Fake", "roles", List.of("EMPLOYEE"))));
        assertThat(squat.status()).isEqualTo(409);
        assertThat(squat.errorCode()).isEqualTo("USERNAME_RESERVED");
    }
}
