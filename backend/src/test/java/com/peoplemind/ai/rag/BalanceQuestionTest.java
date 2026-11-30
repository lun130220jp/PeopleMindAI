package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BalanceQuestionTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "查我還有多少年假|2026", "今年年假|2026", "明年年假|2027", "去年年假|2025",
            "next year balance|2027", "last year balance|2025", "2028 年假|2028", "２０２７ 年假|2027",
            "前年年假|2024", "後年年假|2028"
    })
    void resolvesYearWithoutModelInventedValues(String message, int year) {
        assertThat(BalanceQuestion.parse(message, 2026, null).year()).isEqualTo(year);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"2025 或 2026 年假", "今年還是明年", "2019 年假", "2101 年假"})
    void ambiguousOrUnsupportedYearNeedsClarification(String message) {
        assertThat(BalanceQuestion.parse(message, 2026, null).year()).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "如果用三日呢|3", "如果再放 2 日呢|2", "if I take 12 days|12", "如果請二十天呢|20"
    })
    void hypotheticalFollowUpUsesTrustedYearAndDeterministicDays(String message, int days) {
        var question = BalanceQuestion.parse(message, 2026, 2027);
        assertThat(question.year()).isEqualTo(2027);
        assertThat(question.days()).isEqualTo(days);
        assertThat(question.needsContext()).isFalse();
        assertThat(BalanceQuestion.parse(message, 2026, null).needsContext()).isTrue();
    }

    @Test
    void explicitYearWinsOverFollowUpAndUnsupportedDurationsAreNotInvented() {
        assertThat(BalanceQuestion.parse("如果用三日年假，2025 仲有幾多？", 2026, 2027).year()).isEqualTo(2025);
        assertThat(BalanceQuestion.parse("如果放半日呢", 2026, 2027).days()).isNull();
        assertThat(BalanceQuestion.parse("如果放999日呢", 2026, 2027).days()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"如果用三日病假呢？", "if I take 3 days of sick leave?", "查我無薪假餘額", "今年產假餘額"})
    void otherLeaveTypesNeverBecomeAnnualLeaveDeductions(String message) {
        assertThat(BalanceQuestion.parse(message, 2026, 2027).unsupportedLeaveType()).isTrue();
    }
}
