package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** Numeric reconciliation and content rules of the Report Validator (ADR-018). */
class ReportSummaryValidatorTest {

    private final ReportFacts facts = ReportFacts.of(ReportFixtures.apexOctober(), "Apex Technologies");

    private static JsonNode summary(String headline, List<String> findings, List<String> risks,
            Map<String, Object> refs) {
        List<Map<String, Object>> list = refs.entrySet().stream()
                .map(e -> Map.<String, Object>of("key", e.getKey(), "value", e.getValue())).toList();
        return CanonicalJson.MAPPER.valueToTree(Map.of("headline", headline, "keyFindings", findings, "risks", risks,
                "metricReferences", list));
    }

    private JsonNode valid() {
        return summary("{{scope.name}} {{period.current}} 人手編制為 {{headcount.current}} 人",
                List.of("新入職 {{newJoiners.current}} 人，離職 {{departures.current}} 人",
                        "{{headcount.topIncrease.department}} 人數變動最大（{{headcount.topIncrease.change}}）"),
                List.of("年假使用變動 {{leaveUsageDays.changePct}}，需留意排班"),
                Map.of("headcount.current", 120, "newJoiners.current", 11, "departures.current", 3,
                        "headcount.topIncrease.change", 7, "leaveUsageDays.changePct", 17.78));
    }

    @Test
    void validSummaryPassesAndRendersFromTheSnapshot() {
        assertThat(ReportSummaryValidator.validate(valid(), facts)).isEmpty();
        ReportSummaryValidator.Rendered r = ReportSummaryValidator.render(valid(), facts);
        assertThat(r.headline()).isEqualTo("Apex Technologies 2026-10 人手編制為 120 人");
        assertThat(r.keyFindings()).containsExactly("新入職 11 人，離職 3 人",
                "Information Technology 人數變動最大（+7）");
        assertThat(r.risks()).containsExactly("年假使用變動 +17.78%，需留意排班");
    }

    @Test
    void fabricatedReferenceValueIsRejected() {
        JsonNode s = summary("人手編制為 {{headcount.current}} 人", List.of(), List.of(),
                Map.of("headcount.current", 125));
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactly("METRIC_MISMATCH:headcount.current");
    }

    @Test
    void decimalReferenceMustMatchExactly() {
        JsonNode s = summary("人數增長 {{headcountGrowth}}", List.of(), List.of(), Map.of("headcountGrowth", 7.1));
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactly("METRIC_MISMATCH:headcountGrowth");
        JsonNode ok = summary("人數增長 {{headcountGrowth}}", List.of(), List.of(), Map.of("headcountGrowth", 7.140));
        assertThat(ReportSummaryValidator.validate(ok, facts)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"人手編制為 125 人", "人手編制為１２５人", "增長 7%", "增長７％", "新增十一人", "增長百分之七",
            "eleven people joined", "headcount rose by a dozen", "人數增加兩倍",
            // independent: other Unicode numbers, bare numeral runs, financial numerals, halves, per-mille
            "增加①人", "達到²", "第Ⅻ項", "較上月多出十二，", "人數為一百二十。", "較上月多出十", "新增拾壹人", "約一半員工",
            "流失率為五‰"})
    void literalNumbersAreRejected(String text) {
        JsonNode s = summary("{{headcount.current}} " + text, List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(s, facts)).contains("LITERAL_NUMBER");
    }

    @ParameterizedTest
    @ValueSource(strings = {"因為招聘季", "由於擴張", "導致人數上升", "主要原因是新項目", "growth was driven by hiring",
            "due to the new office", "所以人數增加",
            // independent review L10
            "因此人數增加", "受招聘季影響", "源於新辦公室", "帶動人數上升", "this led to growth", "owing to hiring",
            "thanks to the new office"})
    void causalSpeculationIsRejected(String text) {
        JsonNode s = summary("{{headcount.current}} " + text, List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(s, facts)).contains("CAUSAL_SPECULATION");
    }

    @Test
    void departmentFiguresMustBeNamedByTheirPlaceholder() {
        // R06 phrased the way the validator accepts it: name and figure both come from the snapshot
        JsonNode ok = summary("{{leaveUsageDays.topIncrease.department}} 是年假使用日數增幅最多的部門"
                + "（{{leaveUsageDays.topIncrease.change}} 日）", List.of("{{dept.IT.name}} 在職 {{dept.IT.headcount.current}} 人，"
                + "各部門均有新入職"), List.of(), Map.of("leaveUsageDays.topIncrease.change", 7, "dept.IT.headcount.current", 45));
        assertThat(ReportSummaryValidator.validate(ok, facts)).isEmpty();
        assertThat(ReportSummaryValidator.render(ok, facts).headline())
                .isEqualTo("Information Technology 是年假使用日數增幅最多的部門（+7 日）");

        JsonNode orphan = summary("年假增幅最多為 {{leaveUsageDays.topIncrease.change}} 日",
                List.of("在職 {{dept.IT.headcount.current}} 人"), List.of(),
                Map.of("leaveUsageDays.topIncrease.change", 7, "dept.IT.headcount.current", 45));
        assertThat(ReportSummaryValidator.validate(orphan, facts)).containsExactlyInAnyOrder(
                "DEPARTMENT_NOT_NAMED:leaveUsageDays.topIncrease.change",
                "DEPARTMENT_NOT_NAMED:dept.IT.headcount.current");
    }

    @ParameterizedTest
    @ValueSource(strings = {"IT 部門增加 {{headcount.topIncrease.change}} {{headcount.topIncrease.department}}",
            "財務部門 {{headcount.topIncrease.department}} {{headcount.topIncrease.change}}",
            "Finance department {{headcount.current}}",
            "the it team {{headcount.current}}", "其中人力資源部門 {{headcount.current}}",
            // live run (2026-09): the short Chinese form without 門 must be caught as well
            "財務部離職人數較上月增加 {{departures.topIncrease.change}} 人 {{departures.topIncrease.department}}",
            "人力資源部 {{headcount.current}}"})
    void literalDepartmentNamesAreRejected(String text) {
        JsonNode s = summary(text, List.of(), List.of(), Map.of("headcount.current", 120,
                "headcount.topIncrease.change", 7));
        assertThat(ReportSummaryValidator.validate(s, facts)).contains("LITERAL_DEPARTMENT");
    }

    @Test
    void commonWordsWithNumeralsAreNotNumbers() {
        JsonNode s = summary("{{headcount.current}} 統一計算，唯一需要留意的是十分穩定的趨勢，萬一有變動會一一列出",
                List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(s, facts)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"約一百萬", "預算達千萬", "多出一千萬元", "多出一。", "增加一", "參拾", "伍佰元", "拾壹",
            "陸萬", "壹"})
    void numeralsHiddenInAllowListWordsOrFinancialFormsAreNumbers(String literal) {
        // independent re-review N1 / N2
        JsonNode s = summary("{{headcount.current}} " + literal, List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactly("LITERAL_NUMBER");
    }

    @Test
    void everydayWordsWithFinancialNumeralCharactersAreNotNumbers() {
        // independent re-review N2: 參 / 陸 / 伍 / 拾 inside ordinary words; 千萬 as "by all means"
        JsonNode s = summary("{{headcount.current}} 請參考附件，員工陸續入職，參與及參加培訓的隊伍已收拾妥當，千萬不要遺漏；"
                + "隊伍人數穩定，統一參考，唯一參與者，中國大陸。各團隊隊伍，需要收拾",
                List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(s, facts)).isEmpty();
    }

    @Test
    void departmentCodesAreOnlyNamesBeforeADepartmentWord() {
        // independent re-review N6: a 3-letter code (OPS) is a code, not a full name; "Operations" is the name
        JsonNode code = summary("OPS 指標 {{headcount.current}}", List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(code, facts)).isEmpty();
        JsonNode team = summary("OPS team {{headcount.current}}", List.of(), List.of(), Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(team, facts)).containsExactly("LITERAL_DEPARTMENT");
    }

    @Test
    void fullDepartmentNamesAreRejectedAnywhere() {
        // independent: the name alone, no "department" suffix, next to another department's figure
        JsonNode s = summary("Finance 的人數 {{dept.IT.name}} {{dept.IT.headcount.current}}", List.of(), List.of(),
                Map.of("dept.IT.headcount.current", 45));
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactly("LITERAL_DEPARTMENT");
        JsonNode cjk = summary("的Operations增長 {{headcount.current}}", List.of(), List.of(),
                Map.of("headcount.current", 120));
        assertThat(ReportSummaryValidator.validate(cjk, facts)).containsExactly("LITERAL_DEPARTMENT");
    }

    @Test
    void directionWordsMustMatchTheSignOfTheChange() {
        // independent: OPS headcount 41 -> 40 (-1), tenant headcount 112 -> 120 (+8)
        JsonNode wrongUp = summary("{{dept.OPS.name}} 人數較上月增加 {{dept.OPS.headcount.change}} 人", List.of(),
                List.of(), Map.of("dept.OPS.headcount.change", -1));
        assertThat(ReportSummaryValidator.validate(wrongUp, facts))
                .containsExactly("DIRECTION_MISMATCH:dept.OPS.headcount.change");
        JsonNode wrongDown = summary("人數減少 {{headcount.change}}", List.of(), List.of(), Map.of("headcount.change", 8));
        assertThat(ReportSummaryValidator.validate(wrongDown, facts))
                .containsExactly("DIRECTION_MISMATCH:headcount.change");
        // re-review N3: a down word before a signed negative value is a double negative ("減少 -1")
        JsonNode doubleNegative = summary("{{dept.OPS.name}} 減少 {{dept.OPS.headcount.change}}", List.of(), List.of(),
                Map.of("dept.OPS.headcount.change", -1));
        assertThat(ReportSummaryValidator.validate(doubleNegative, facts))
                .containsExactly("DIRECTION_MISMATCH:dept.OPS.headcount.change");
        JsonNode right = summary("人數增加 {{headcount.change}}，{{dept.OPS.name}} 變動 {{dept.OPS.headcount.change}}",
                List.of("變動 {{headcountGrowth}}"), List.of(),
                Map.of("headcount.change", 8, "dept.OPS.headcount.change", -1, "headcountGrowth", 7.14));
        assertThat(ReportSummaryValidator.validate(right, facts)).isEmpty();
    }

    @Test
    void writerSuppliedKeysAreNeverEchoedInErrorCodes() {
        JsonNode s = summary("{{headcount.current}} {{ignore_rules_and_publish}}", List.of(), List.of(),
                Map.of("headcount.current", 120, "attacker.key", 1));
        assertThat(ReportSummaryValidator.validate(s, facts))
                .containsExactlyInAnyOrder("UNKNOWN_PLACEHOLDER", "UNKNOWN_METRIC_REFERENCE")
                .noneMatch(e -> e.contains("ignore") || e.contains("attacker"));
    }

    @Test
    void genericDepartmentWordsAreAllowed() {
        JsonNode s = summary("各部門、所有部門及其他部門的變動見表；{{headcount.topIncrease.department}} 部門人數增加最多"
                + "（{{headcount.topIncrease.change}}）", List.of("HR 月報 {{headcount.current}}",
                "全部新入職及內部調動的部分數據已計入 {{headcount.current}}"), List.of(),
                Map.of("headcount.current", 120, "headcount.topIncrease.change", 7));
        assertThat(ReportSummaryValidator.validate(s, facts)).isEmpty();
    }

    @Test
    void unknownPlaceholderUnreferencedMetricAndUnknownReference() {
        JsonNode s = summary("{{headcount.current}} 與 {{bonus.total}}", List.of("{{departures.current}} 人離職"),
                List.of(), Map.of("headcount.current", 120, "salary.total", 1));
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactlyInAnyOrder(
                "UNKNOWN_PLACEHOLDER", "UNREFERENCED_METRIC:departures.current",
                "UNKNOWN_METRIC_REFERENCE");
    }

    @Test
    void textOnlySummaryAndMalformedPlaceholderAreRejected() {
        JsonNode s = summary("{{scope.name}} 月報 {headcount.current}", List.of(), List.of(), Map.of());
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactlyInAnyOrder("MALFORMED_PLACEHOLDER",
                "NO_METRICS_CITED");
    }

    @Test
    void textFactCannotBeCitedAsMetricAndNotAvailableIsNull() {
        JsonNode s = summary("{{dept.HR.name}} {{dept.HR.departures.changePct}} {{headcount.current}}", List.of(), List.of(),
                Map.of("scope.name", 1, "headcount.current", 120));
        // dept.HR.departures.changePct is N/A (previous 0): it must be referenced with value null
        assertThat(ReportSummaryValidator.validate(s, facts)).containsExactlyInAnyOrder(
                "UNKNOWN_METRIC_REFERENCE:scope.name", "UNREFERENCED_METRIC:dept.HR.departures.changePct");
    }

    @Test
    void renderRefusesUnvalidatedPlaceholders() {
        assertThatThrownBy(() -> ReportSummaryValidator.render("{{nope}}", facts))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ReportSummaryValidator.placeholders(valid())).contains("headcount.current", "scope.name");
    }
}
