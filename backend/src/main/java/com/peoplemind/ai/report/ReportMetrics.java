package com.peoplemind.ai.report;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;

/**
 * The deterministic HR monthly metrics, computed by SQL from one consistent database
 * snapshot. Nothing in here is ever produced or changed by a model.
 */
public final class ReportMetrics {

    private ReportMetrics() {
    }

    /** The five integer metrics of one period (tenant or department). */
    public record PeriodMetrics(int headcount, int newJoiners, int departures, int netChange, int leaveUsageDays) {

        public static PeriodMetrics of(int headcount, int newJoiners, int departures, int leaveUsageDays) {
            return new PeriodMetrics(headcount, newJoiners, departures, newJoiners - departures, leaveUsageDays);
        }

        PeriodMetrics plus(PeriodMetrics o) {
            return new PeriodMetrics(headcount + o.headcount, newJoiners + o.newJoiners, departures + o.departures,
                    netChange + o.netChange, leaveUsageDays + o.leaveUsageDays);
        }

        int value(String metric) {
            return switch (metric) {
                case "headcount" -> headcount;
                case "newJoiners" -> newJoiners;
                case "departures" -> departures;
                case "netChange" -> netChange;
                case "leaveUsageDays" -> leaveUsageDays;
                default -> throw new IllegalArgumentException("unknown metric");
            };
        }
    }

    public record DepartmentMetrics(UUID departmentId, String departmentCode, String departmentName,
            PeriodMetrics current, PeriodMetrics previous) {
    }

    /**
     * Metrics of a report scope for a period and its comparison period (the previous month). For a DEPARTMENT
     * scope the breakdown holds that one department and the totals equal it.
     */
    public record MetricSet(String period, String comparisonPeriod, String scopeType, UUID departmentId,
            PeriodMetrics current, PeriodMetrics previous, BigDecimal headcountGrowth,
            List<DepartmentMetrics> departmentBreakdown) {

        public MetricSet {
            departmentBreakdown = List.copyOf(departmentBreakdown);
        }
    }

    public static final List<String> METRICS = List.of("headcount", "newJoiners", "departures", "netChange",
            "leaveUsageDays");

    /**
     * Relative change (current - previous) / previous as a ratio with 4 decimals (HALF_UP), or null when the
     * previous value is 0 - displayed as N/A, never a division by zero.
     */
    public static BigDecimal growth(int current, int previous) {
        if (previous == 0) {
            return null;
        }
        return BigDecimal.valueOf((long) current - previous).divide(BigDecimal.valueOf(previous), 4,
                RoundingMode.HALF_UP);
    }
}
