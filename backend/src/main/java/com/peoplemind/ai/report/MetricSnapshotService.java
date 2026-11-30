package com.peoplemind.ai.report;

import com.peoplemind.ai.report.ReportMetrics.DepartmentMetrics;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Immutable metric snapshots. A snapshot stores the computed metrics
 * with a SHA-256 checksum over the canonical JSON of {schemaVersion, period, comparisonPeriod, scope, metrics};
 * the runtime role cannot UPDATE or DELETE snapshots (V014) and every read re-verifies the checksum, so a report
 * can only ever be based on the numbers SQL produced.
 */
@Service
public class MetricSnapshotService {

    static final int SCHEMA_VERSION = 1;

    private final JdbcClient jdbc;

    public MetricSnapshotService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Snapshot(UUID id, UUID tenantId, UUID agentJobId, String checksum, MetricSet metrics,
            JsonNode metricsJson) {
    }

    /** Persists a snapshot computed for an agent job (or null for a non-agent caller). */
    public Snapshot create(UUID tenantId, UUID actorId, UUID agentJobId, MetricSet m) {
        JsonNode metricsJson = CanonicalJson.MAPPER.valueToTree(metricsDocument(m));
        String checksum = checksum(m.period(), m.comparisonPeriod(), m.scopeType(), m.departmentId(), metricsJson);
        UUID id = jdbc.sql("""
                INSERT INTO metric_snapshots (tenant_id, period, comparison_period, scope_type, scope_id, metrics_json,
                                              checksum, generated_by, agent_job_id)
                VALUES (:t, :p, :cp, :st, :sid, CAST(:m AS jsonb), :c, :u, :j) RETURNING id
                """).param("t", tenantId).param("p", m.period()).param("cp", m.comparisonPeriod())
                .param("st", m.scopeType()).param("sid", m.departmentId())
                .param("m", CanonicalJson.write(metricsJson)).param("c", checksum).param("u", actorId)
                .param("j", agentJobId).query(UUID.class).single();
        return new Snapshot(id, tenantId, agentJobId, checksum, m, metricsJson);
    }

    /**
     * Loads a snapshot of this tenant and re-verifies its checksum; a tampered or unknown snapshot is empty
     * (callers fail closed).
     */
    public Optional<Snapshot> load(UUID tenantId, UUID snapshotId) {
        record Row(String period, String comparison, String scopeType, UUID scopeId, String metrics, String checksum,
                UUID jobId) {
        }
        Optional<Row> row = jdbc.sql("""
                SELECT period, comparison_period, scope_type, scope_id, metrics_json::text, checksum, agent_job_id
                  FROM metric_snapshots WHERE tenant_id = :t AND id = :id
                """).param("t", tenantId).param("id", snapshotId)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getObject(7, UUID.class)))
                .optional();
        if (row.isEmpty() || row.get().comparison() == null) {
            return Optional.empty();
        }
        Row r = row.get();
        JsonNode metricsJson = CanonicalJson.MAPPER.readTree(r.metrics());
        if (!checksum(r.period(), r.comparison(), r.scopeType(), r.scopeId(), metricsJson).equals(r.checksum())) {
            throw new IllegalStateException("metric snapshot checksum mismatch");
        }
        return Optional.of(new Snapshot(snapshotId, tenantId, r.jobId(), r.checksum(),
                parse(r.period(), r.comparison(), r.scopeType(), r.scopeId(), metricsJson), metricsJson));
    }

    static String checksum(String period, String comparison, String scopeType, UUID scopeId, JsonNode metrics) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", scopeType);
        scope.put("departmentId", scopeId == null ? null : scopeId.toString());
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schemaVersion", SCHEMA_VERSION);
        doc.put("period", period);
        doc.put("comparisonPeriod", comparison);
        doc.put("scope", scope);
        doc.put("metrics", metrics);
        return CanonicalJson.sha256(CanonicalJson.write(CanonicalJson.MAPPER.valueToTree(doc)));
    }

    /** The contract "metrics" object (report.schema.json#/$defs/metrics). */
    static Map<String, Object> metricsDocument(MetricSet m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("current", period(m.current()));
        out.put("previous", period(m.previous()));
        out.put("headcountGrowth", m.headcountGrowth());
        List<Map<String, Object>> depts = new ArrayList<>();
        for (DepartmentMetrics d : m.departmentBreakdown()) {
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("departmentId", d.departmentId().toString());
            dm.put("departmentCode", d.departmentCode());
            dm.put("departmentName", d.departmentName());
            dm.put("current", period(d.current()));
            dm.put("previous", period(d.previous()));
            depts.add(dm);
        }
        out.put("departmentBreakdown", depts);
        return out;
    }

    private static Map<String, Object> period(PeriodMetrics p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("headcount", p.headcount());
        m.put("newJoiners", p.newJoiners());
        m.put("departures", p.departures());
        m.put("netChange", p.netChange());
        m.put("leaveUsageDays", p.leaveUsageDays());
        return m;
    }

    static MetricSet parse(String period, String comparison, String scopeType, UUID scopeId, JsonNode m) {
        List<DepartmentMetrics> depts = new ArrayList<>();
        for (JsonNode d : m.path("departmentBreakdown")) {
            depts.add(new DepartmentMetrics(UUID.fromString(d.path("departmentId").asString()),
                    d.path("departmentCode").asString(), d.path("departmentName").asString(),
                    periodOf(d.path("current")), periodOf(d.path("previous"))));
        }
        JsonNode g = m.path("headcountGrowth");
        BigDecimal growth = g.isNumber() ? g.decimalValue() : null;
        return new MetricSet(period, comparison, scopeType, scopeId, periodOf(m.path("current")),
                periodOf(m.path("previous")), growth, depts);
    }

    private static PeriodMetrics periodOf(JsonNode n) {
        return new PeriodMetrics(n.path("headcount").asInt(), n.path("newJoiners").asInt(),
                n.path("departures").asInt(), n.path("netChange").asInt(), n.path("leaveUsageDays").asInt());
    }
}
