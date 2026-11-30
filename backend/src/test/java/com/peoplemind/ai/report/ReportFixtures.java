package com.peoplemind.ai.report;

import com.peoplemind.ai.report.ReportMetrics.DepartmentMetrics;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.util.List;
import java.util.UUID;

/** Hand-built metric sets for unit tests (values follow the Apex golden set: 112 -> 120, 11 joiners, 3 leavers). */
final class ReportFixtures {

    private ReportFixtures() {
    }

    static DepartmentMetrics dept(String code, String name, PeriodMetrics cur, PeriodMetrics prev) {
        return new DepartmentMetrics(UUID.nameUUIDFromBytes(code.getBytes()), code, name, cur, prev);
    }

    static MetricSet apexOctober() {
        List<DepartmentMetrics> depts = List.of(
                dept("FIN", "Finance", PeriodMetrics.of(20, 1, 0, 20), PeriodMetrics.of(19, 0, 1, 18)),
                dept("HR", "Human Resources", PeriodMetrics.of(15, 1, 0, 14), PeriodMetrics.of(14, 0, 0, 12)),
                dept("IT", "Information Technology", PeriodMetrics.of(45, 8, 1, 42), PeriodMetrics.of(38, 1, 0, 35)),
                dept("OPS", "Operations", PeriodMetrics.of(40, 1, 2, 30), PeriodMetrics.of(41, 1, 1, 25)));
        PeriodMetrics cur = PeriodMetrics.of(120, 11, 3, 106);
        PeriodMetrics prev = PeriodMetrics.of(112, 2, 2, 90);
        return new MetricSet("2026-10", "2026-09", "TENANT", null, cur, prev, ReportMetrics.growth(120, 112), depts);
    }
}
