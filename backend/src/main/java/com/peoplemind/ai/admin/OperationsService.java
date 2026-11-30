package com.peoplemind.ai.admin;

import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read models for the Operations endpoints {@code GET /ai-usage} and {@code GET /evaluation-runs}
 * (audit finding AUD-D1).
 *
 * <ul>
 * <li>AI usage aggregates the caller's own tenant rows of {@code ai_invocations} (usage metadata only - the table
 * never stores prompts or answers). Dates are business dates in the application time zone; the window is
 * inclusive and at most 366 days.</li>
 * <li>Evaluation runs are platform-level benchmark history written by {@code evaluations/runners/run_history.py}
 * They hold aggregate numeric metrics only - no case text, answers or tenant data.</li>
 * </ul>
 */
@Service
public class OperationsService {

    static final int DEFAULT_WINDOW_DAYS = 30;
    static final int MAX_WINDOW_DAYS = 366;
    static final int MAX_RUNS = 50;

    public record ModelUsage(String modelId, long requests, long inputTokens, long outputTokens, long p95DurationMs) {
    }

    public record AiUsage(long totalRequests, long inputTokens, long outputTokens, double estimatedCostUsd,
            List<ModelUsage> byModel) {
    }

    public record EvaluationRunView(UUID id, String datasetVersion, String datasetSplit, String status, String modelId,
            String retrievalStrategy, OffsetDateTime startedAt, OffsetDateTime completedAt,
            Map<String, Double> metrics) {
    }

    private final JdbcClient jdbc;
    private final BusinessClock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public OperationsService(JdbcClient jdbc, BusinessClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public AiUsage aiUsage(CurrentUser admin, String from, String to) {
        // ai_invocations.created_at is a technical timestamp, so the default window ends on the real date in the
        // application time zone - never on the simulated demo business date (DEMO_CLOCK_DATE)
        LocalDate end = parseDate(to, "to", LocalDate.ofInstant(clock.instant(), clock.zone()));
        LocalDate start = parseDate(from, "from", end.minusDays(DEFAULT_WINDOW_DAYS - 1L));
        if (start.isAfter(end)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "from must not be after to");
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_WINDOW_DAYS) {
            throw ApiException.badRequest("VALIDATION_FAILED", "the window is limited to " + MAX_WINDOW_DAYS + " days");
        }
        OffsetDateTime lower = start.atStartOfDay(clock.zone()).toOffsetDateTime();
        OffsetDateTime upper = end.plusDays(1).atStartOfDay(clock.zone()).toOffsetDateTime();
        List<ModelUsage> byModel = jdbc.sql("""
                SELECT model_id, count(*) AS requests,
                       coalesce(sum(input_tokens), 0) AS input_tokens,
                       coalesce(sum(output_tokens), 0) AS output_tokens,
                       percentile_disc(0.95) WITHIN GROUP (ORDER BY duration_ms) AS p95
                  FROM ai_invocations
                 WHERE tenant_id = :t AND created_at >= :lower AND created_at < :upper
                 GROUP BY model_id ORDER BY requests DESC, model_id
                """).param("t", admin.tenantId()).param("lower", lower).param("upper", upper)
                .query((rs, n) -> new ModelUsage(rs.getString("model_id"), rs.getLong("requests"),
                        rs.getLong("input_tokens"), rs.getLong("output_tokens"), rs.getLong("p95")))
                .list();
        // only ACTUAL / ESTIMATED costs are summed; a local model is NOT_MEASURED (no price) and adds nothing
        double cost = jdbc.sql("""
                SELECT coalesce(sum(estimated_cost), 0) FROM ai_invocations
                 WHERE tenant_id = :t AND created_at >= :lower AND created_at < :upper
                   AND cost_status IN ('ACTUAL', 'ESTIMATED')
                """).param("t", admin.tenantId()).param("lower", lower).param("upper", upper)
                .query(java.math.BigDecimal.class).single().doubleValue();
        long requests = byModel.stream().mapToLong(ModelUsage::requests).sum();
        long in = byModel.stream().mapToLong(ModelUsage::inputTokens).sum();
        long out = byModel.stream().mapToLong(ModelUsage::outputTokens).sum();
        return new AiUsage(requests, in, out, cost, byModel);
    }

    @Transactional(readOnly = true)
    public List<EvaluationRunView> evaluationRuns() {
        return jdbc.sql("""
                SELECT id, dataset_version, dataset_split, status, model_id, retrieval_strategy, started_at, completed_at,
                       metrics_json::text AS m
                  FROM evaluation_runs ORDER BY started_at DESC, id DESC LIMIT :n
                """).param("n", MAX_RUNS)
                .query((rs, n) -> new EvaluationRunView(rs.getObject("id", UUID.class), rs.getString("dataset_version"),
                        rs.getString("dataset_split"), rs.getString("status"), rs.getString("model_id"), rs.getString("retrieval_strategy"),
                        rs.getObject("started_at", OffsetDateTime.class),
                        rs.getObject("completed_at", OffsetDateTime.class), numericMetrics(rs.getString("m"))))
                .list();
    }

    /** Keeps numeric top-level members only, so the response always matches the contract (number values). */
    Map<String, Double> numericMetrics(String raw) {
        Map<String, Double> out = new LinkedHashMap<>();
        try {
            JsonNode node = json.readTree(raw == null ? "{}" : raw);
            node.properties().forEach(e -> {
                if (e.getValue().isNumber()) {
                    out.put(e.getKey(), e.getValue().doubleValue());
                }
            });
        } catch (JacksonException e) {
            // a malformed row is shown without metrics instead of failing the whole history
        }
        return out;
    }

    private static LocalDate parseDate(String raw, String name, LocalDate fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", name + " must be an ISO date (yyyy-MM-dd)");
        }
    }
}
