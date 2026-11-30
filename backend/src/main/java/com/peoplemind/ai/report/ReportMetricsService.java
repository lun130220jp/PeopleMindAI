package com.peoplemind.ai.report;

import com.peoplemind.ai.report.ReportMetrics.DepartmentMetrics;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deterministic Analysis Service: the HR monthly metrics by plain SQL. Both months are read in
 * one REPEATABLE READ read-only transaction, so every number of a report comes from the same database snapshot
 * ("所有報告統計必須以一致的 Database Snapshot 生成"). Every statement filters by tenant_id.
 *
 * <ul>
 *   <li>Headcount: hired on or before the last day of the month and not terminated on or before it
 *       (HR Reporting Definitions: termination date empty or later than the last day).</li>
 *   <li>New joiners / departures: hire / termination date inside the month.</li>
 *   <li>Leave usage: working days (Monday-Friday, excluding the tenant's business holidays) of APPROVED annual
 *       leave that fall inside the month, attributed to the employee's department.</li>
 * </ul>
 */
@Service
public class ReportMetricsService {

    private final JdbcClient jdbc;
    private final TransactionTemplate snapshotTx;

    public ReportMetricsService(JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.snapshotTx = new TransactionTemplate(txManager);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTx.setReadOnly(true);
        // a nested call must not silently join an outer READ COMMITTED transaction
        this.snapshotTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Metrics of {@code period} compared with the previous month; {@code departmentId} null = whole tenant. */
    public MetricSet compute(UUID tenantId, YearMonth period, UUID departmentId) {
        return snapshotTx.execute(s -> computeInSnapshot(tenantId, period, departmentId));
    }

    private MetricSet computeInSnapshot(UUID tenantId, YearMonth period, UUID departmentId) {
        YearMonth previous = period.minusMonths(1);
        Map<UUID, PeriodMetrics> cur = month(tenantId, period, departmentId);
        Map<UUID, PeriodMetrics> prev = month(tenantId, previous, departmentId);
        List<DepartmentMetrics> breakdown = new ArrayList<>();
        PeriodMetrics totalCur = PeriodMetrics.of(0, 0, 0, 0);
        PeriodMetrics totalPrev = PeriodMetrics.of(0, 0, 0, 0);
        for (Department d : departments(tenantId, departmentId)) {
            PeriodMetrics c = cur.getOrDefault(d.id(), PeriodMetrics.of(0, 0, 0, 0));
            PeriodMetrics p = prev.getOrDefault(d.id(), PeriodMetrics.of(0, 0, 0, 0));
            breakdown.add(new DepartmentMetrics(d.id(), d.code(), d.name(), c, p));
            totalCur = totalCur.plus(c);
            totalPrev = totalPrev.plus(p);
        }
        if (departmentId != null && breakdown.isEmpty()) {
            throw new IllegalArgumentException("department not in tenant");
        }
        return new MetricSet(period.toString(), previous.toString(), departmentId == null ? "TENANT" : "DEPARTMENT",
                departmentId, totalCur, totalPrev, ReportMetrics.growth(totalCur.headcount(), totalPrev.headcount()),
                breakdown);
    }

    private record Department(UUID id, String code, String name) {
    }

    private List<Department> departments(UUID tenantId, UUID departmentId) {
        return jdbc.sql("""
                SELECT id, code, name FROM departments
                 WHERE tenant_id = :t AND (CAST(:d AS uuid) IS NULL OR id = :d)
                 ORDER BY code
                """).param("t", tenantId).param("d", departmentId)
                .query((rs, n) -> new Department(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .list();
    }

    private Map<UUID, PeriodMetrics> month(UUID tenantId, YearMonth month, UUID departmentId) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        record Staff(int headcount, int joiners, int departures) {
        }
        Map<UUID, Staff> staff = new HashMap<>();
        jdbc.sql("""
                SELECT e.department_id,
                       count(*) FILTER (WHERE e.hire_date <= :l
                                          AND (e.termination_date IS NULL OR e.termination_date > :l)) AS headcount,
                       count(*) FILTER (WHERE e.hire_date BETWEEN :f AND :l) AS joiners,
                       count(*) FILTER (WHERE e.termination_date BETWEEN :f AND :l) AS departures
                  FROM employees e
                 WHERE e.tenant_id = :t AND (CAST(:d AS uuid) IS NULL OR e.department_id = :d)
                 GROUP BY e.department_id
                """).param("t", tenantId).param("d", departmentId).param("f", first).param("l", last)
                .query((rs, n) -> staff.put(rs.getObject(1, UUID.class),
                        new Staff(rs.getInt(2), rs.getInt(3), rs.getInt(4))))
                .list();
        Map<UUID, Integer> leave = new HashMap<>();
        jdbc.sql("""
                SELECT e.department_id, count(*) AS days
                  FROM leave_requests lr
                  JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 CROSS JOIN LATERAL generate_series(GREATEST(lr.start_date, CAST(:f AS date)),
                                                    LEAST(lr.end_date, CAST(:l AS date)), interval '1 day') AS g(day)
                 WHERE lr.tenant_id = :t AND lr.status = 'APPROVED' AND lr.leave_type = 'ANNUAL'
                   AND lr.start_date <= :l AND lr.end_date >= :f
                   AND (CAST(:d AS uuid) IS NULL OR e.department_id = :d)
                   AND extract(isodow FROM g.day) < 6
                   AND NOT EXISTS (SELECT 1 FROM business_holidays h
                                    WHERE h.tenant_id = lr.tenant_id AND h.holiday_date = CAST(g.day AS date))
                 GROUP BY e.department_id
                """).param("t", tenantId).param("d", departmentId).param("f", first).param("l", last)
                .query((rs, n) -> leave.put(rs.getObject(1, UUID.class), rs.getInt(2)))
                .list();
        Map<UUID, PeriodMetrics> out = new HashMap<>();
        java.util.Set<UUID> ids = new java.util.HashSet<>(staff.keySet());
        ids.addAll(leave.keySet());
        for (UUID id : ids) {
            Staff s = staff.getOrDefault(id, new Staff(0, 0, 0));
            out.put(id, PeriodMetrics.of(s.headcount(), s.joiners(), s.departures(), leave.getOrDefault(id, 0)));
        }
        return out;
    }
}
