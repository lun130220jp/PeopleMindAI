package com.peoplemind.ai.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** UI support APIs: audit summary, model policy editor, own agent job list and report scopes. */
class AdminOperationsIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port);
    }

    UUID tenant(String code) {
        return jdbc.sql("SELECT id FROM tenants WHERE code = :c").param("c", code).query(UUID.class).single();
    }

    @Test
    void auditLogsAreAdminOnlyAndTenantScoped() {
        // make sure both tenants have at least one audit record (logins are audited)
        api.token("nova", "tom");
        String alice = api.token("apex", "alice");
        assertThat(api.get("/api/v1/audit-logs", api.token("apex", "helen")).status()).isEqualTo(403);
        assertThat(api.get("/api/v1/audit-logs/summary", api.token("apex", "david")).status()).isEqualTo(403);

        var page = api.get("/api/v1/audit-logs?size=100", alice);
        assertThat(page.status()).isEqualTo(200);
        assertThat(page.json().path("totalElements").asLong()).isPositive();
        List<String> ids = page.json().path("items").valueStream().map(i -> i.path("id").asString()).toList();
        UUID apex = tenant("apex");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE id IN (:ids) AND tenant_id IS DISTINCT FROM :t")
                .param("ids", ids.stream().map(UUID::fromString).toList()).param("t", apex)
                .query(Long.class).single()).isZero();
        // allow-listed columns only: never the details JSON
        JsonNode first = page.json().path("items").get(0);
        assertThat(first.has("details")).isFalse();
        assertThat(first.has("action")).isTrue();

        var filtered = api.get("/api/v1/audit-logs?result=SUCCESS&action=AUTH_LOGIN&size=5", alice);
        assertThat(filtered.status()).isEqualTo(200);
        filtered.json().path("items").forEach(i -> {
            assertThat(i.path("action").asString()).isEqualTo("AUTH_LOGIN");
            assertThat(i.path("result").asString()).isEqualTo("SUCCESS");
        });
        assertThat(api.get("/api/v1/audit-logs?result=MAYBE", alice).status()).isEqualTo(400);
        assertThat(api.get("/api/v1/audit-logs?action=drop%20table", alice).status()).isEqualTo(400);

        var summary = api.get("/api/v1/audit-logs/summary?days=7", alice);
        assertThat(summary.status()).isEqualTo(200);
        assertThat(summary.json().path("days").asInt()).isEqualTo(7);
        assertThat(summary.json().path("total").asLong()).isPositive();
        assertThat(summary.json().path("byResult").has("DENIED")).isTrue();
        assertThat(summary.json().path("topActions").isArray()).isTrue();
    }

    @Test
    void modelPolicyKeepsNonPublicDataLocal() {
        String alice = api.token("apex", "alice");
        assertThat(api.get("/api/v1/model-policies", api.token("apex", "sam")).status()).isEqualTo(403);
        var policies = api.get("/api/v1/model-policies", alice);
        assertThat(policies.status()).isEqualTo(200);
        assertThat(policies.json().size()).isEqualTo(4);
        Map<String, JsonNode> byClass = new java.util.HashMap<>();
        policies.json().forEach(p -> byClass.put(p.path("classification").asString(), p));
        assertThat(byClass.keySet()).containsExactlyInAnyOrder("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
        for (String c : List.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED")) {
            assertThat(byClass.get(c).path("allowedProvider").asString()).isEqualTo("LOCAL");
        }

        // CONFIDENTIAL -> cloud is refused (and audited as DENIED)
        long confidentialVersion = byClass.get("CONFIDENTIAL").path("version").asLong();
        var denied = api.put("/api/v1/model-policies", alice, Api.json(List.of(Map.of("classification", "CONFIDENTIAL",
                "allowedProvider", "LOCAL_OR_CLOUD", "fallbackPolicy", "DENY", "version", confidentialVersion))));
        assertThat(denied.status()).isEqualTo(422);
        assertThat(denied.errorCode()).isEqualTo("LOCAL_ONLY_CLASSIFICATION");
        assertThat(jdbc.sql("""
                SELECT allowed_provider FROM model_policies WHERE tenant_id = :t AND classification = 'CONFIDENTIAL'
                """).param("t", tenant("apex")).query(String.class).optional()).hasValueSatisfying(
                        p -> assertThat(p).isEqualTo("LOCAL"));
        assertThat(api.put("/api/v1/model-policies", alice, Api.json(List.of(Map.of("classification", "PUBLIC",
                "allowedProvider", "SOMEWHERE", "fallbackPolicy", "DENY", "version", 0)))).status()).isEqualTo(400);
        assertThat(api.put("/api/v1/model-policies", alice, "[]").status()).isEqualTo(400);

        // PUBLIC may be changed, with optimistic locking; restored afterwards
        long novaBefore = novaPublicVersion();
        JsonNode pub = byClass.get("PUBLIC");
        String provider = pub.path("allowedProvider").asString();
        String fallback = pub.path("fallbackPolicy").asString();
        long version = pub.path("version").asLong();
        String flipped = "LOCAL".equals(provider) ? "LOCAL_OR_CLOUD" : "LOCAL";
        var changed = api.put("/api/v1/model-policies", alice, Api.json(List.of(Map.of("classification", "PUBLIC",
                "allowedProvider", flipped, "fallbackPolicy", "DENY", "version", version))));
        assertThat(changed.status()).isEqualTo(200);
        JsonNode after = changed.json().valueStream().filter(p -> "PUBLIC".equals(p.path("classification").asString()))
                .findFirst().orElseThrow();
        assertThat(after.path("allowedProvider").asString()).isEqualTo(flipped);
        long newVersion = after.path("version").asLong();
        assertThat(newVersion).isNotEqualTo(version);
        var stale = api.put("/api/v1/model-policies", alice, Api.json(List.of(Map.of("classification", "PUBLIC",
                "allowedProvider", provider, "fallbackPolicy", fallback, "version", version))));
        assertThat(stale.status()).isEqualTo(409);
        // the other tenant is untouched
        assertThat(novaPublicVersion()).isEqualTo(novaBefore);
        var restored = api.put("/api/v1/model-policies", alice, Api.json(List.of(Map.of("classification", "PUBLIC",
                "allowedProvider", provider, "fallbackPolicy", fallback, "version", newVersion))));
        assertThat(restored.status()).isEqualTo(200);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_logs WHERE action = 'MODEL_POLICY_UPDATE' AND tenant_id = :t
                   AND result = 'DENIED'
                """).param("t", tenant("apex")).query(Long.class).single()).isPositive();
    }

    long novaPublicVersion() {
        return api.get("/api/v1/model-policies", api.token("nova", "tom")).json().valueStream()
                .filter(p -> "PUBLIC".equals(p.path("classification").asString())).findFirst().orElseThrow()
                .path("version").asLong();
    }

    @Test
    void agentJobListShowsOnlyOwnJobs() {
        UUID apex = tenant("apex");
        UUID peter = jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND username = 'peter'").param("t", apex)
                .query(UUID.class).single();
        UUID david = jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND username = 'david'").param("t", apex)
                .query(UUID.class).single();
        UUID mine = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        for (Object[] j : List.of(new Object[] {mine, peter}, new Object[] {theirs, david})) {
            jdbc.sql("""
                    INSERT INTO agent_jobs (id, tenant_id, actor_id, job_type, status, input_json, trace_id)
                    VALUES (:id, :t, :a, 'HR_AGENT', 'FAILED', '{"intent":"LEAVE_BALANCE"}'::jsonb,
                            '0123456789abcdef0123456789abcdef')
                    """).param("id", j[0]).param("t", apex).param("a", j[1]).update();
        }
        String token = api.token("apex", "peter");
        var all = api.get("/api/v1/agent-jobs?size=100", token);
        assertThat(all.status()).isEqualTo(200);
        String ids = all.json().path("items").toString();
        assertThat(ids).contains(mine.toString()).doesNotContain(theirs.toString());
        JsonNode job = all.json().path("items").valueStream()
                .filter(i -> mine.toString().equals(i.path("id").asString())).findFirst().orElseThrow();
        assertThat(job.path("traceId").asString()).isEqualTo("0123456789abcdef0123456789abcdef");
        assertThat(job.path("intent").asString()).isEqualTo("LEAVE_BALANCE");
        var failedOnly = api.get("/api/v1/agent-jobs?status=FAILED&status=CANCELLED&size=100", token);
        failedOnly.json().path("items").forEach(i ->
                assertThat(i.path("status").asString()).isIn("FAILED", "CANCELLED"));
        var running = api.get("/api/v1/agent-jobs?status=RUNNING&size=100", token);
        assertThat(running.json().path("items").toString()).doesNotContain(mine.toString());
        assertThat(api.get("/api/v1/agent-jobs?status=BOGUS", token).status()).isEqualTo(400);
        assertThat(api.get("/api/v1/agent-jobs?size=100", api.token("nova", "jack")).json().path("items").toString())
                .doesNotContain(mine.toString());
    }

    @Test
    void reportScopesFollowTheGenerateRule() {
        long apexDepartments = jdbc.sql("SELECT count(*) FROM departments WHERE tenant_id = :t")
                .param("t", tenant("apex")).query(Long.class).single();
        var helen = api.get("/api/v1/reports/scopes", api.token("apex", "helen")).json();
        assertThat(helen.path("tenant").asBoolean()).isTrue();
        assertThat(helen.path("departments").size()).isEqualTo((int) apexDepartments);
        var john = api.get("/api/v1/reports/scopes", api.token("apex", "john")).json();
        assertThat(john.path("tenant").asBoolean()).isFalse();
        assertThat(john.path("departments").valueStream().map(d -> d.path("code").asString()).toList())
                .containsExactly("IT");
        var david = api.get("/api/v1/reports/scopes", api.token("apex", "david"));
        assertThat(david.status()).isEqualTo(200);
        assertThat(david.json().path("tenant").asBoolean()).isFalse();
        assertThat(david.json().path("departments").size()).isZero();
        List<String> novaIds = jdbc.sql("SELECT id::text FROM departments WHERE tenant_id = :t")
                .param("t", tenant("nova")).query(String.class).list();
        var amy = api.get("/api/v1/reports/scopes", api.token("nova", "amy")).json();
        assertThat(amy.path("departments").valueStream().map(d -> d.path("id").asString()).toList())
                .containsExactlyInAnyOrderElementsOf(novaIds);
        assertThat(api.get("/api/v1/reports/scopes", null).status()).isEqualTo(401);
    }

    @Test
    void aiUsageIsAdminOnlyTenantScopedAndBoundedByBusinessDates() {
        UUID apex = tenant("apex");
        UUID nova = tenant("nova");
        String model = "it-usage-" + UUID.randomUUID().toString().substring(0, 8);
        // ten business days ago, 12:00 in the application time zone (Asia/Hong_Kong)
        java.time.LocalDate day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Hong_Kong")).minusDays(10);
        java.time.OffsetDateTime noon = day.atTime(12, 0).atZone(java.time.ZoneId.of("Asia/Hong_Kong"))
                .toOffsetDateTime();
        try {
            for (int i = 1; i <= 20; i++) {
                insertInvocation(apex, model, 10 * i, 5, 100L * i, i <= 2 ? "ESTIMATED" : "NOT_MEASURED",
                        i <= 2 ? "0.250000" : "9.000000", noon);
            }
            // the other tenant's row on the same day, and an apex row the day after, must not be counted
            insertInvocation(nova, model, 1000, 1000, 99_999, "ESTIMATED", "100.000000", noon);
            insertInvocation(apex, model, 1000, 1000, 99_999, "ESTIMATED", "100.000000", noon.plusDays(1));

            assertThat(api.get("/api/v1/ai-usage", api.token("apex", "helen")).status()).isEqualTo(403);
            assertThat(api.get("/api/v1/ai-usage", null).status()).isEqualTo(401);
            String alice = api.token("apex", "alice");
            var usage = api.get("/api/v1/ai-usage?from=" + day + "&to=" + day, alice);
            assertThat(usage.status()).isEqualTo(200);
            JsonNode mine = usage.json().path("byModel").valueStream()
                    .filter(m -> model.equals(m.path("modelId").asString())).findFirst().orElseThrow();
            assertThat(mine.path("requests").asLong()).isEqualTo(20);
            assertThat(mine.path("inputTokens").asLong()).isEqualTo(2100);
            assertThat(mine.path("outputTokens").asLong()).isEqualTo(100);
            // percentile_disc(0.95) over 100..2000 ms is the 19th value
            assertThat(mine.path("p95DurationMs").asLong()).isEqualTo(1900);

            // totals equal the tenant's own rows of that business day; only ACTUAL / ESTIMATED costs are summed
            java.time.OffsetDateTime lower = day.atStartOfDay(java.time.ZoneId.of("Asia/Hong_Kong")).toOffsetDateTime();
            long expectedRequests = jdbc.sql("""
                    SELECT count(*) FROM ai_invocations WHERE tenant_id = :t AND created_at >= :l
                       AND created_at < :u
                    """).param("t", apex).param("l", lower).param("u", lower.plusDays(1)).query(Long.class).single();
            double expectedCost = jdbc.sql("""
                    SELECT coalesce(sum(estimated_cost), 0) FROM ai_invocations WHERE tenant_id = :t AND created_at >= :l
                       AND created_at < :u AND cost_status IN ('ACTUAL', 'ESTIMATED')
                    """).param("t", apex).param("l", lower).param("u", lower.plusDays(1))
                    .query(java.math.BigDecimal.class).single().doubleValue();
            assertThat(usage.json().path("totalRequests").asLong()).isEqualTo(expectedRequests);
            assertThat(usage.json().path("estimatedCostUsd").asDouble()).isEqualTo(expectedCost);
            assertThat(expectedCost).isLessThan(100.0);

            // the other tenant sees its own row only
            var novaUsage = api.get("/api/v1/ai-usage?from=" + day + "&to=" + day, api.token("nova", "tom"));
            assertThat(novaUsage.status()).isEqualTo(200);
            JsonNode novaModel = novaUsage.json().path("byModel").valueStream()
                    .filter(m -> model.equals(m.path("modelId").asString())).findFirst().orElseThrow();
            assertThat(novaModel.path("requests").asLong()).isEqualTo(1);

            // default window and validation
            assertThat(api.get("/api/v1/ai-usage", alice).status()).isEqualTo(200);
            var reversed = api.get("/api/v1/ai-usage?from=" + day + "&to=" + day.minusDays(1), alice);
            assertThat(reversed.status()).isEqualTo(400);
            assertThat(reversed.errorCode()).isEqualTo("VALIDATION_FAILED");
            assertThat(api.get("/api/v1/ai-usage?from=2020-01-01&to=2026-01-01", alice).status()).isEqualTo(400);
            assertThat(api.get("/api/v1/ai-usage?from=yesterday", alice).status()).isEqualTo(400);
        } finally {
            // TEST-ONLY clean-up: the rows of this test only (unique model id), so count-based ITs stay stable
            jdbc.sql("DELETE FROM ai_invocations WHERE model_id = :m").param("m", model).update();
        }
    }

    @Test
    void aiUsageDefaultWindowEndsOnTheRealDateNotTheDemoBusinessDate() {
        // the test profile sets DEMO_CLOCK_DATE; ai_invocations.created_at is a technical (real) timestamp
        String model = "it-now-" + UUID.randomUUID().toString().substring(0, 8);
        java.time.OffsetDateTime now = jdbc.sql("SELECT now()").query(java.time.OffsetDateTime.class).single();
        try {
            insertInvocation(tenant("apex"), model, 7, 3, 50, "NOT_MEASURED", "0.000000", now);
            var usage = api.get("/api/v1/ai-usage", api.token("apex", "alice"));
            assertThat(usage.status()).isEqualTo(200);
            assertThat(usage.json().path("byModel").valueStream().map(m -> m.path("modelId").asString()))
                    .contains(model);
        } finally {
            jdbc.sql("DELETE FROM ai_invocations WHERE model_id = :m").param("m", model).update();
        }
    }

    private void insertInvocation(UUID tenant, String model, int in, int out, long durationMs, String costStatus,
            String cost, java.time.OffsetDateTime at) {
        jdbc.sql("""
                INSERT INTO ai_invocations (tenant_id, operation, provider, model_id, input_tokens, output_tokens,
                                            duration_ms, estimated_cost, cost_status, status, created_at)
                VALUES (:t, 'CHAT', 'LOCAL', :m, :in, :out, :d, CAST(:c AS numeric), :cs, 'SUCCESS', :at)
                """).param("t", tenant).param("m", model).param("in", in).param("out", out).param("d", durationMs)
                .param("c", cost).param("cs", costStatus).param("at", at).update();
    }

    @Test
    void evaluationRunsAreAdminOnlyAndExposeNumericMetricsOnly() {
        UUID run = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO evaluation_runs (id, dataset_version, dataset_split, model_id, retrieval_strategy, status,
                                             started_at, completed_at, metrics_json)
                VALUES (:id, 'sha256:it-run', 'TEST', 'qwen3:4b', 'hybrid_rerank', 'COMPLETED', now() + interval '1 day',
                        now() + interval '1 day', '{"recall_at_5":0.9,"cases":42,"note":"text is dropped"}'::jsonb)
                """).param("id", run).update();
        try {
            assertThat(api.get("/api/v1/evaluation-runs", api.token("apex", "helen")).status()).isEqualTo(403);
            assertThat(api.get("/api/v1/evaluation-runs", null).status()).isEqualTo(401);
            var runs = api.get("/api/v1/evaluation-runs", api.token("apex", "alice"));
            assertThat(runs.status()).isEqualTo(200);
            assertThat(runs.json().size()).isLessThanOrEqualTo(OperationsService.MAX_RUNS);
            JsonNode first = runs.json().get(0);
            assertThat(first.path("id").asString()).isEqualTo(run.toString());
            assertThat(first.path("retrievalStrategy").asString()).isEqualTo("hybrid_rerank");
            assertThat(first.path("datasetVersion").asString()).isEqualTo("sha256:it-run");
            assertThat(first.path("datasetSplit").asString()).isEqualTo("TEST");
            assertThat(first.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(first.path("metrics").path("recall_at_5").asDouble()).isEqualTo(0.9);
            assertThat(first.path("metrics").path("cases").asDouble()).isEqualTo(42.0);
            assertThat(first.path("metrics").has("note")).isFalse();
        } finally {
            jdbc.sql("DELETE FROM evaluation_runs WHERE id = :id").param("id", run).update();
        }
    }
}
