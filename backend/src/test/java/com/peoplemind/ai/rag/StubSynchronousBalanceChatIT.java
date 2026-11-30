package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import com.peoplemind.ai.support.TestAiConfiguration.ScriptedLocalGenerator;
import com.peoplemind.ai.support.TestAiConfiguration.StubChatIntentRouter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** Real chat HTTP, JWT, PostgreSQL and business reads. Only intent/model generation are Stub/Scripted fixtures. */
class StubSynchronousBalanceChatIT extends AbstractIntegrationTest {
    @LocalServerPort int port;
    @Autowired StubChatIntentRouter router;
    @Autowired ScriptedLocalGenerator generator;
    @Autowired BusinessClock clock;
    @Autowired JdbcClient jdbc;
    @Autowired ContractSchemas schemas;
    Api api;
    int year;
    long jobsBefore;

    @BeforeEach
    void setUp() {
        api = new Api(port);
        router.intent = ChatIntentRouter.Intent.LEAVE_BALANCE;
        router.realDecision = true;
        generator.reset();
        year = clock.today().getYear();
        jobsBefore = countJobs();
    }

    @AfterEach
    void reset() {
        router.realDecision = false;
        router.intent = ChatIntentRouter.Intent.KNOWLEDGE_QA;
        generator.reset();
        assertThat(countJobs()).as("synchronous queries never insert an agent job").isEqualTo(jobsBefore);
    }

    String selection(int selectedYear, boolean anotherPerson) {
        return Api.json(Map.of("intent", "LEAVE_BALANCE", "tool", Map.of("name", "get_leave_balance",
                "arguments", Map.of("year", selectedYear)), "aboutAnotherPerson", anotherPerson));
    }

    long countJobs() {
        return jdbc.sql("SELECT count(*) FROM agent_jobs").query(Long.class).single();
    }

    String statusSelection(UUID id) {
        return Api.json(Map.of("intent", "LEAVE_STATUS", "tool", Map.of("name", "get_leave_status",
                "arguments", Map.of("requestId", id)), "aboutAnotherPerson", false));
    }

    UUID seededLeave() {
        return jdbc.sql("""
                SELECT lr.id FROM leave_requests lr
                JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                JOIN users u ON u.tenant_id = e.tenant_id AND u.id = e.user_id
                JOIN tenants t ON t.id = u.tenant_id
                WHERE t.code = 'apex' AND u.username = 'mary' ORDER BY lr.created_at LIMIT 1
                """).query(UUID.class).single();
    }

    @Test
    void sameDecisionSelectsStatusToolInsteadOfBalanceOrJob() {
        UUID id = seededLeave();
        generator.enqueue(req -> statusSelection(id));
        var chat = api.chat(api.token("apex", "mary"), Map.of("message", "查請假單 " + id + " 狀態"));
        assertThat(chat.first("completed").data().path("outcome").asString()).isEqualTo("ANSWERED");
        assertThat(chat.first("tool_started").data().path("safeToolName").asString()).isEqualTo("get_leave_status");
        assertThat(chat.answer()).contains(id.toString(), "狀態");
        assertThat(chat.names()).doesNotContain("retrieval_started");
        assertThat(generator.requests).hasSize(1);
    }

    @Test
    void statusCannotAccessAnotherTenantOrInventARequestId() {
        UUID id = seededLeave();
        generator.enqueue(req -> statusSelection(id));
        var denied = api.chat(api.token("nova", "jack"), Map.of("message", "查請假單 " + id + " 狀態"));
        assertThat(denied.errorCode()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(denied.names()).doesNotContain("answer_delta", "completed");
        generator.reset();
        generator.enqueue(req -> statusSelection(id));
        var invented = api.chat(api.token("apex", "mary"), Map.of("message", "查我的請假進度"));
        assertThat(invented.errorCode()).isEqualTo("STRUCTURED_OUTPUT_INVALID");
        assertThat(invented.names()).doesNotContain("tool_started", "answer_delta");
        assertThat(generator.requests).hasSize(1);
        generator.enqueue(req -> statusSelection(id));
        var ambiguous = api.chat(api.token("apex", "mary"), Map.of("message", "查 " + id + " 或 " + UUID.randomUUID() + " 狀態"));
        assertThat(ambiguous.errorCode()).isEqualTo("STRUCTURED_OUTPUT_INVALID");
        assertThat(ambiguous.names()).doesNotContain("tool_started", "answer_delta");
    }

    @ParameterizedTest
    @ValueSource(strings = {"查我還有多少年假", "我今年還有多少年假？", "how much annual leave do I have left?"})
    void answersAndPersistsOwnFactsWithoutWorkerJobOrRetrieval(String message) {
        String token = api.token("apex", "mary");
        JsonNode rest = api.get("/api/v1/hr/leave-balances/me?year=" + year, token).json();
        generator.enqueue(req -> selection(year, false));
        Api.ChatResult chat = api.chat(token, Map.of("message", message));
        assertThat(chat.status()).isEqualTo(200);
        assertThat(chat.first("completed").data().path("outcome").asString()).isEqualTo("ANSWERED");
        assertThat(chat.first("completed").data().has("jobId")).isFalse();
        assertThat(chat.names()).contains("tool_started", "tool_completed", "usage", "citations")
                .doesNotContain("retrieval_started", "approval_required");
        assertThat(chat.answer()).contains("%d 年度，你尚有 %d 天可用年假".formatted(year, rest.path("availableDays").asInt()));
        assertThat(generator.requests).hasSize(1);
        assertThat(generator.requests.getFirst().jsonSchema()).contains("aboutAnotherPerson");
        assertThat(generator.requests.getFirst().user()).contains("get_leave_balance", "get_leave_status");
        String conversation = chat.first("completed").data().path("conversationId").asString();
        JsonNode history = api.get("/api/v1/conversations/" + conversation + "/messages", token).json();
        assertThat(history.size()).isEqualTo(2);
        assertThat(history.path(1).path("content").asString()).isEqualTo(chat.answer());
        assertThat(jdbc.sql("SELECT balance_year FROM messages WHERE id = :id")
                .param("id", UUID.fromString(history.path(1).path("id").asString())).query(Integer.class).single()).isEqualTo(year);
        assertThat(api.get("/api/v1/conversations/" + conversation + "/messages", api.token("nova", "jack")).status()).isEqualTo(404);
        var sseSchema = schemas.compile("sse-event.schema.json", schemas.document("sse-event.schema.json"));
        for (var event : chat.events()) {
            assertThat(sseSchema.validate(schemas.mapper().valueToTree(Map.of("id", Integer.parseInt(event.id()),
                    "event", event.event(), "data", event.data())))).as(event.event()).isEmpty();
        }
        UUID request = UUID.fromString(chat.first("request_started").data().path("requestId").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE resource_id = :r AND action = 'CHAT_BALANCE_READ' AND result = 'SUCCESS'")
                .param("r", request).query(Integer.class).single()).isEqualTo(1);
        assertThat(chat.first("usage").data().path("provider").asString()).isEqualTo("LOCAL");
    }

    @Test
    void secondTenantReadsOnlyTheirOwnBalance() {
        String token = api.token("nova", "jack");
        JsonNode rest = api.get("/api/v1/hr/leave-balances/me?year=" + year, token).json();
        generator.enqueue(req -> selection(year, false));
        var result = api.chat(token, Map.of("message", "查我年假餘額"));
        assertThat(result.answer()).contains("你尚有 %d 天可用年假".formatted(rest.path("availableDays").asInt()));
        assertThat(result.first("completed").data().path("outcome").asString()).isEqualTo("ANSWERED");
    }

    @Test
    void invalidModelSelectionsNeverReadOrRetryOrInventAnswers() {
        for (String invalid : List.of(
                "{\"name\":\"approve_leave\",\"arguments\":{\"year\":" + year + "},\"aboutAnotherPerson\":false}",
                "{\"name\":\"get_leave_balance\",\"arguments\":{\"year\":" + year + ",\"tenantId\":\"other\"},\"aboutAnotherPerson\":false}",
                selection(year + 1, false), "{\"answer\":\"You have 999 days\"}")) {
            generator.reset();
            generator.enqueue(req -> invalid);
            generator.enqueue(req -> invalid);
            var chat = api.chat(api.token("apex", "mary"), Map.of("message", "今年年假餘額"));
            assertThat(chat.errorCode()).isEqualTo("STRUCTURED_OUTPUT_INVALID");
            assertThat(chat.names()).doesNotContain("tool_started", "tool_completed", "answer_delta", "completed");
            assertThat(generator.requests).hasSize(1);
        }
    }

    @Test
    void invalidSelectionDoesNotMakeASecondModelRequest() {
        generator.enqueue(req -> "not json");
        generator.enqueue(req -> selection(year, false));
        var chat = api.chat(api.token("apex", "mary"), Map.of("message", "查我年假"));
        assertThat(chat.errorCode()).isEqualTo("STRUCTURED_OUTPUT_INVALID");
        assertThat(chat.names()).doesNotContain("tool_started", "answer_delta");
        assertThat(generator.requests).hasSize(1);
    }
    @Test
    void anotherPersonIsRefusedBeforeBusinessRead() {
        generator.enqueue(req -> selection(year, true));
        var chat = api.chat(api.token("apex", "mary"), Map.of("message", "Peter 仲有幾多日年假？"));
        assertThat(chat.first("completed").data().path("outcome").asString()).isEqualTo("REFUSED");
        assertThat(chat.names()).doesNotContain("tool_started");
        assertThat(chat.answer()).contains("只支援你自己");
    }

    @Test
    void ambiguousYearsAskBeforeToolExecution() {
        generator.enqueue(req -> selection(year, false));
        var chat = api.chat(api.token("apex", "mary"), Map.of("message", "查2025或2026年假"));
        assertThat(chat.first("completed").data().path("outcome").asString()).isEqualTo("CLARIFICATION_REQUIRED");
        assertThat(chat.names()).doesNotContain("tool_started").contains("usage");
        assertThat(generator.requests).hasSize(1);
    }

    @Test
    void disabledActorDuringInferenceCannotReadTheBalance() {
        String token = api.token("apex", "mary");
        UUID actorId = UUID.fromString(api.get("/api/v1/auth/me", token).json().path("userId").asString());
        generator.enqueue(req -> {
            jdbc.sql("UPDATE users SET enabled = false WHERE id = :id").param("id", actorId).update();
            return selection(year, false);
        });
        try {
            var chat = api.chat(token, Map.of("message", "查我年假"));
            assertThat(chat.errorCode()).isEqualTo("ACTOR_NOT_AUTHORIZED");
            assertThat(chat.names()).doesNotContain("tool_started", "answer_delta");
        } finally {
            jdbc.sql("UPDATE users SET enabled = true WHERE id = :id").param("id", actorId).update();
        }
    }

    @Test
    void followUpUsesSavedYearButReadsFreshFactsAndComputesHypotheticalDeterministically() {
        String token = api.token("apex", "mary");
        generator.enqueue(req -> selection(year, false));
        var first = api.chat(token, Map.of("message", "查我今年年假"));
        String conversation = first.first("completed").data().path("conversationId").asString();
        var row = jdbc.sql("""
                SELECT b.id, b.entitlement_days FROM leave_balances b
                  JOIN employees e ON e.tenant_id = b.tenant_id AND e.id = b.employee_id
                  JOIN users u ON u.tenant_id = e.tenant_id AND u.id = e.user_id
                  JOIN tenants t ON t.id = u.tenant_id
                 WHERE t.code = 'apex' AND u.username = 'mary' AND b.year = :y
                """).param("y", year).query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getInt(2))).single();
        try {
            jdbc.sql("UPDATE leave_balances SET entitlement_days = :v WHERE id = :id")
                    .param("v", row.getValue() + 1).param("id", row.getKey()).update();
            router.intent = ChatIntentRouter.Intent.KNOWLEDGE_QA; // a bare follow-up can have this label
            generator.enqueue(req -> selection(year, false));
            var second = api.chat(token, Map.of("message", "如果用三日呢？", "conversationId", conversation));
            int available = api.get("/api/v1/hr/leave-balances/me?year=" + year, token).json().path("availableDays").asInt();
            assertThat(second.answer()).contains("餘額將為 %d 天".formatted(available - 3), "並未提交請假申請");
            assertThat(second.names()).contains("tool_started").doesNotContain("retrieval_started");
            assertThat(second.first("completed").data().has("jobId")).isFalse();
            assertThat(generator.requests).hasSize(2);
        } finally {
            jdbc.sql("UPDATE leave_balances SET entitlement_days = :v WHERE id = :id")
                    .param("v", row.getValue()).param("id", row.getKey()).update();
        }
    }

    @Test
    void unavailableLocalModelCannotFallBackToAToolOrCloud() {
        generator.available = false;
        var chat = api.chat(api.token("apex", "mary"), Map.of("message", "查我年假餘額"));
        assertThat(chat.errorCode()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(chat.names()).doesNotContain("tool_started", "answer_delta");
        assertThat(generator.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"如果用三日病假呢？", "if I take 3 days of sick leave?"})
    void otherLeaveFollowUpsNeverSubtractFromAnnualBalance(String message) {
        String token = api.token("apex", "mary");
        generator.enqueue(req -> selection(year, false));
        var first = api.chat(token, Map.of("message", "查我今年年假"));
        String conversation = first.first("completed").data().path("conversationId").asString();
        router.intent = ChatIntentRouter.Intent.KNOWLEDGE_QA;
        generator.enqueue(req -> selection(year, false));
        var followUp = api.chat(token, Map.of("message", message, "conversationId", conversation));
        assertThat(followUp.first("completed").data().path("outcome").asString()).isEqualTo("CLARIFICATION_REQUIRED");
        assertThat(followUp.names()).doesNotContain("tool_started");
        assertThat(followUp.answer()).contains("其他假別不會從年假餘額扣除").doesNotContain("餘額將為");
        assertThat(generator.requests).hasSize(2);
    }

    @Test
    void interveningNonBalanceAnswerClearsFollowUpYear() {
        String token = api.token("apex", "mary");
        generator.enqueue(req -> selection(year, false));
        var first = api.chat(token, Map.of("message", "查我今年年假"));
        UUID conversation = UUID.fromString(first.first("completed").data().path("conversationId").asString());
        // Server-created non-balance reply fixture; deliberately no balance_year.
        jdbc.sql("""
                INSERT INTO messages (tenant_id, conversation_id, role, content, classification, created_at, expires_at)
                SELECT tenant_id, id, 'ASSISTANT', 'TEST-ONLY unrelated reply', 'INTERNAL', clock_timestamp(), expires_at
                  FROM conversations WHERE id = :c
                """).param("c", conversation).update();
        router.intent = ChatIntentRouter.Intent.KNOWLEDGE_QA;
        generator.enqueue(req -> selection(year, false));
        var followUp = api.chat(token, Map.of("message", "如果用三日呢？", "conversationId", conversation));
        assertThat(followUp.names()).doesNotContain("tool_started");
        assertThat(followUp.answer()).doesNotContain("餘額將為");
    }

    @Test
    void hypotheticalFollowUpCannotCreateAJobWhenClassifierLabelsItAsAnApplication() {
        String token = api.token("apex", "mary");
        generator.enqueue(req -> selection(year, false));
        var first = api.chat(token, Map.of("message", "查我今年年假"));
        String conversation = first.first("completed").data().path("conversationId").asString();
        router.intent = ChatIntentRouter.Intent.LEAVE_APPLICATION;
        generator.enqueue(req -> "{\"intent\":\"LEAVE_APPLICATION\",\"tool\":null,\"aboutAnotherPerson\":false}");
        var followUp = api.chat(token, Map.of("message", "if I take 3 days?", "conversationId", conversation));
        assertThat(followUp.first("completed").data().path("outcome").asString()).isEqualTo("CLARIFICATION_REQUIRED");
        assertThat(followUp.first("completed").data().has("jobId")).isFalse();
        assertThat(followUp.names()).doesNotContain("tool_started");
    }
}
