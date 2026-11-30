package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReportFactsTest {

    private final ReportFacts facts = ReportFacts.of(ReportFixtures.apexOctober(), "Apex Technologies");

    @Test
    void tenantTotalsAndChangesComeFromTheMetricSet() {
        assertThat(facts.get("headcount.current").rendered()).isEqualTo("120");
        assertThat(facts.get("headcount.previous").value()).isEqualByComparingTo("112");
        assertThat(facts.get("headcount.change").rendered()).isEqualTo("+8");
        assertThat(facts.get("headcountGrowth").rendered()).isEqualTo("+7.14%");
        assertThat(facts.get("headcountGrowth").value()).isEqualByComparingTo("7.14");
        assertThat(facts.get("newJoiners.current").rendered()).isEqualTo("11");
        assertThat(facts.get("departures.current").rendered()).isEqualTo("3");
        assertThat(facts.get("leaveUsageDays.changePct").rendered()).isEqualTo("+17.78%"); // R05 90 -> 106
        assertThat(facts.get("period.current").rendered()).isEqualTo("2026-10");
        assertThat(facts.get("scope.name").numeric()).isFalse();
    }

    @Test
    void departmentFactsAndUniqueTopIncrease() {
        assertThat(facts.get("dept.IT.name").rendered()).isEqualTo("Information Technology");
        assertThat(facts.get("dept.IT.headcount.change").rendered()).isEqualTo("+7"); // R06
        assertThat(facts.get("headcount.topIncrease.department").rendered()).isEqualTo("Information Technology");
        assertThat(facts.get("headcount.topIncrease.change").value()).isEqualByComparingTo("7");
        assertThat(facts.get("headcount.topDecrease.department").rendered()).isEqualTo("Operations");
        assertThat(facts.get("headcount.topDecrease.change").rendered()).isEqualTo("-1");
    }

    @Test
    void negativeChangeIsUnsignedMinusAndZeroPreviousIsNotAvailable() {
        assertThat(facts.get("dept.OPS.headcount.change").rendered()).isEqualTo("-1");
        assertThat(facts.get("dept.HR.departures.changePct").rendered()).isEqualTo("N/A");
        assertThat(facts.get("dept.HR.departures.changePct").value()).isNull();
        assertThat(facts.get("dept.HR.departures.changePct").numeric()).isTrue();
    }

    @Test
    void tiedExtremesAreNotOffered() {
        MetricSet tie = new MetricSet("2026-10", "2026-09", "TENANT", null, PeriodMetrics.of(4, 2, 0, 0),
                PeriodMetrics.of(2, 0, 0, 0), BigDecimal.ONE, List.of(
                        ReportFixtures.dept("A", "Alpha", PeriodMetrics.of(2, 1, 0, 0), PeriodMetrics.of(1, 0, 0, 0)),
                        ReportFixtures.dept("B", "Beta", PeriodMetrics.of(2, 1, 0, 0), PeriodMetrics.of(1, 0, 0, 0))));
        ReportFacts f = ReportFacts.of(tie, "Tie Ltd");
        assertThat(f.get("headcount.topIncrease.department")).isNull();
        assertThat(f.get("headcount.topDecrease.department")).isNull(); // nobody decreased
    }

    @Test
    void departmentScopeHasNoTopFacts() {
        MetricSet one = new MetricSet("2026-10", "2026-09", "DEPARTMENT", null, PeriodMetrics.of(45, 8, 1, 42),
                PeriodMetrics.of(38, 1, 0, 35), ReportMetrics.growth(45, 38), List.of(ReportFixtures.dept("IT",
                        "Information Technology", PeriodMetrics.of(45, 8, 1, 42), PeriodMetrics.of(38, 1, 0, 35))));
        ReportFacts f = ReportFacts.of(one, "Information Technology");
        assertThat(f.all().keySet()).noneMatch(k -> k.contains("topIncrease") || k.contains("topDecrease"));
        assertThat(f.get("headcount.current").rendered()).isEqualTo("45");
    }
}
