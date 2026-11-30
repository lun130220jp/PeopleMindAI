package com.peoplemind.ai.data;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * the seeded database reproduces the expected report metrics that the report engine and the H06
 * evaluation will be checked against. Metrics are recomputed here with independent SQL.
 */
class DemoSeedMetricsIT extends AbstractIntegrationTest {

    static final String APEX = "a4bad9cb-5465-5512-8406-0a09541ccc0a";

    @Autowired
    JdbcClient jdbc;

    int count(String sql, Map<String, Object> params) {
        return jdbc.sql(sql).params(params).query(Integer.class).single();
    }

    @Test
    void seedMatchesExpectedReportMetrics() throws Exception {
        JsonNode expected = Api.JSON.readTree(Files.readString(
                Path.of("..", "evaluations", "expected-report-metrics.json")));
        JsonNode periods = expected.path("periods");
        for (String period : periods.propertyNames()) {
            YearMonth ym = YearMonth.parse(period);
            LocalDate first = ym.atDay(1);
            LocalDate last = ym.atEndOfMonth();
            Map<String, Object> p = Map.of("t", java.util.UUID.fromString(APEX), "first", first, "last", last);
            JsonNode e = periods.path(period);
            assertThat(count("""
                    SELECT count(*) FROM employees WHERE tenant_id = :t AND hire_date <= :last
                       AND (termination_date IS NULL OR termination_date > :last)""", p))
                    .as(period + " headcount").isEqualTo(e.path("headcount").asInt());
            assertThat(count("SELECT count(*) FROM employees WHERE tenant_id = :t AND hire_date BETWEEN :first AND :last", p))
                    .as(period + " newJoiners").isEqualTo(e.path("newJoiners").asInt());
            assertThat(count("""
                    SELECT count(*) FROM employees WHERE tenant_id = :t AND termination_date BETWEEN :first AND :last""", p))
                    .as(period + " departures").isEqualTo(e.path("departures").asInt());
            Map<String, Integer> byDept = new TreeMap<>();
            jdbc.sql("""
                    SELECT d.code, count(*) AS days
                      FROM leave_requests r
                      JOIN employees e ON e.tenant_id = r.tenant_id AND e.id = r.employee_id
                      JOIN departments d ON d.tenant_id = e.tenant_id AND d.id = e.department_id
                      CROSS JOIN LATERAL generate_series(greatest(r.start_date, :first), least(r.end_date, :last),
                                                         interval '1 day') AS g(day)
                     WHERE r.tenant_id = :t AND r.status = 'APPROVED' AND r.leave_type = 'ANNUAL'
                       AND r.start_date <= :last AND r.end_date >= :first
                       AND extract(isodow FROM g.day) < 6
                       AND NOT EXISTS (SELECT 1 FROM business_holidays h WHERE h.tenant_id = r.tenant_id
                                          AND h.holiday_date = g.day::date)
                     GROUP BY d.code""").params(p)
                    .query((rs, n) -> byDept.put(rs.getString("code"), rs.getInt("days"))).list();
            Map<String, Integer> expectedByDept = new TreeMap<>();
            e.path("leaveDays").properties().forEach(en -> expectedByDept.put(en.getKey(), en.getValue().asInt()));
            assertThat(byDept).as(period + " leaveDays").isEqualTo(expectedByDept);
            assertThat(byDept.values().stream().mapToInt(Integer::intValue).sum())
                    .isEqualTo(e.path("totalLeaveDays").asInt());
        }
    }

    @Test
    void seedSizeAndTenantSplit() {
        Map<String, Object> p = Map.of("t", java.util.UUID.fromString(APEX));
        // manifest counts: 242 employees / 200 active across both tenants; Apex has 138 / 120
        assertThat(count("SELECT count(*) FROM employees", Map.of())).isEqualTo(242);
        assertThat(count("SELECT count(*) FROM employees WHERE status = 'ACTIVE'", Map.of())).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM employees WHERE tenant_id = :t AND status = 'ACTIVE'", p)).isEqualTo(120);
        assertThat(count("SELECT count(*) FROM leave_requests WHERE created_by IS NULL", Map.of())).isEqualTo(600);
        assertThat(count("SELECT count(*) FROM leave_balances", Map.of())).isEqualTo(228);
        assertThat(count("SELECT count(*) FROM business_holidays", Map.of())).isEqualTo(32);
        assertThat(count("SELECT count(*) FROM users", Map.of())).isGreaterThanOrEqualTo(10);
        assertThat(count("SELECT count(*) FROM tenants", Map.of())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM roles", Map.of())).isEqualTo(12);
        // every seeded PENDING request whose manager has an account has exactly one pending approval
        assertThat(count("""
                SELECT count(*) FROM leave_requests r WHERE r.status = 'PENDING_APPROVAL'
                   AND NOT EXISTS (SELECT 1 FROM approval_requests a WHERE a.tenant_id = r.tenant_id
                                      AND a.resource_id = r.id AND a.status = 'PENDING')
                   AND EXISTS (SELECT 1 FROM employees m WHERE m.tenant_id = r.tenant_id AND m.id = r.manager_id
                                  AND m.user_id IS NOT NULL)""", Map.of())).isZero();
    }
}
