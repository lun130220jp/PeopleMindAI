package com.peoplemind.ai.report;

import com.peoplemind.ai.report.ReportMetrics.DepartmentMetrics;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The facts a Report Writer may cite (ADR-018). The writer never types a number: it writes placeholders such as
 * {@code {{headcount.current}}} and Spring renders them from the verified metric snapshot. Numeric facts also carry
 * the exact value the writer must state in summary.metricReferences (numeric reconciliation).
 *
 * <p>Keys: {@code <metric>.current|previous|change|changePct} for the scope totals, {@code headcountGrowth},
 * {@code dept.<CODE>.name}, {@code dept.<CODE>.<metric>.current|previous|change|changePct},
 * {@code <metric>.topIncrease.department|change} and {@code <metric>.topDecrease.department|change} (only when one
 * department has the strictly largest change), {@code period.current|previous} and {@code scope.name}.
 */
public final class ReportFacts {

    /** A renderable fact; {@code value} is null for text facts (names, periods) and for N/A growth. */
    public record Fact(String rendered, BigDecimal value, boolean numeric) {
    }

    private final Map<String, Fact> facts;

    private ReportFacts(Map<String, Fact> facts) {
        this.facts = Collections.unmodifiableMap(facts);
    }

    public Map<String, Fact> all() {
        return facts;
    }

    public Fact get(String key) {
        return facts.get(key);
    }

    public static ReportFacts of(MetricSet m, String scopeName) {
        Map<String, Fact> f = new LinkedHashMap<>();
        f.put("period.current", text(m.period()));
        f.put("period.previous", text(m.comparisonPeriod()));
        f.put("scope.name", text(scopeName));
        put(f, "", m.current(), m.previous());
        Fact growth = pct(m.current().headcount(), m.previous().headcount());
        f.put("headcountGrowth", growth);
        for (DepartmentMetrics d : m.departmentBreakdown()) {
            String prefix = "dept." + d.departmentCode() + ".";
            f.put(prefix + "name", text(d.departmentName()));
            put(f, prefix, d.current(), d.previous());
        }
        if (m.departmentBreakdown().size() > 1) {
            for (String metric : ReportMetrics.METRICS) {
                extreme(f, m, metric, true);
                extreme(f, m, metric, false);
            }
        }
        return new ReportFacts(f);
    }

    private static void put(Map<String, Fact> f, String prefix, PeriodMetrics cur, PeriodMetrics prev) {
        for (String metric : ReportMetrics.METRICS) {
            int c = cur.value(metric);
            int p = prev.value(metric);
            f.put(prefix + metric + ".current", integer(c, false));
            f.put(prefix + metric + ".previous", integer(p, false));
            f.put(prefix + metric + ".change", integer(c - p, true));
            f.put(prefix + metric + ".changePct", pct(c, p));
        }
    }

    private static void extreme(Map<String, Fact> f, MetricSet m, String metric, boolean increase) {
        DepartmentMetrics best = null;
        int bestChange = 0;
        boolean unique = false;
        for (DepartmentMetrics d : m.departmentBreakdown()) {
            int change = d.current().value(metric) - d.previous().value(metric);
            int signed = increase ? change : -change;
            if (signed <= 0) {
                continue;
            }
            if (best == null || signed > bestChange) {
                best = d;
                bestChange = signed;
                unique = true;
            } else if (signed == bestChange) {
                unique = false;
            }
        }
        if (best == null || !unique) {
            return; // no strict winner: the writer cannot claim one
        }
        String key = metric + (increase ? ".topIncrease." : ".topDecrease.");
        f.put(key + "department", text(best.departmentName()));
        f.put(key + "change", integer(increase ? bestChange : -bestChange, true));
    }

    private static Fact text(String s) {
        return new Fact(s, null, false);
    }

    private static Fact integer(int v, boolean signed) {
        String r = signed && v > 0 ? "+" + v : Integer.toString(v);
        return new Fact(r, BigDecimal.valueOf(v), true);
    }

    /** Percentage change with 2 decimals (HALF_UP), signed; N/A when the previous value is 0. */
    static Fact pct(int current, int previous) {
        BigDecimal ratio = ReportMetrics.growth(current, previous);
        if (ratio == null) {
            return new Fact("N/A", null, true);
        }
        BigDecimal pct = BigDecimal.valueOf((long) current - previous).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(previous), 2, RoundingMode.HALF_UP);
        String r = (pct.signum() > 0 ? "+" : "") + pct.toPlainString() + "%";
        return new Fact(r, pct, true);
    }
}
