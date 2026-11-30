package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ReportMetricsTest {

    @Test
    void growthIsRatioWithFourDecimalsHalfUp() {
        // R03: (120 - 112) / 112 = 0.071428... -> 0.0714 (7.14 %)
        assertThat(ReportMetrics.growth(120, 112)).isEqualByComparingTo(new BigDecimal("0.0714"));
        assertThat(ReportMetrics.growth(106, 90)).isEqualByComparingTo(new BigDecimal("0.1778"));
        assertThat(ReportMetrics.growth(90, 106)).isEqualByComparingTo(new BigDecimal("-0.1509"));
        assertThat(ReportMetrics.growth(5, 5)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void growthFromZeroIsNotAvailableInsteadOfDivisionByZero() {
        assertThat(ReportMetrics.growth(3, 0)).isNull();
        assertThat(ReportMetrics.growth(0, 0)).isNull();
    }

    @Test
    void netChangeIsJoinersMinusDepartures() {
        PeriodMetrics m = PeriodMetrics.of(120, 11, 3, 106);
        assertThat(m.netChange()).isEqualTo(8);
        assertThat(m.value("netChange")).isEqualTo(8);
        assertThat(m.plus(PeriodMetrics.of(1, 0, 2, 4))).isEqualTo(new PeriodMetrics(121, 11, 5, 6, 110));
    }
}
