package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/** PDF export renders Chinese and English with the embedded font and only snapshot numbers. */
class ReportPdfRendererTest {

    @Test
    void rendersBilingualTextAndSnapshotNumbers() throws Exception {
        ReportFacts facts = ReportFacts.of(ReportFixtures.apexOctober(), "Apex Technologies");
        ReportSummaryValidator.Rendered rendered = new ReportSummaryValidator.Rendered(
                ReportSummaryValidator.render("{{scope.name}} 人手編制為 {{headcount.current}} 人", facts),
                List.of(ReportSummaryValidator.render("新入職 {{newJoiners.current}} 人，離職 {{departures.current}} 人",
                        facts)),
                List.of(ReportSummaryValidator.render("年假使用變動 {{leaveUsageDays.changePct}}", facts)));
        String checksum = "a".repeat(64);
        byte[] pdf = new ReportPdfRenderer().render(new ReportPdfRenderer.Input("Apex Technologies",
                "Apex Technologies", "2026-10", 1, ReportFixtures.apexOctober(), rendered,
                List.of("HR Reporting Definitions"), "Sam Lee",
                OffsetDateTime.of(2026, 11, 2, 1, 30, 0, 0, ZoneOffset.UTC), checksum, "b".repeat(64),
                ZoneId.of("Asia/Hong_Kong")));

        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("HR 月報", "HR Monthly Report", "在職人數 Headcount", "新入職 New joiners",
                    "Apex Technologies 人手編制為 120 人", "新入職 11 人，離職 3 人", "+17.78%", "+7.14%",
                    "Information Technology", "42 (+7)", "年假日數 Leave days", "HR Reporting Definitions", "Sam Lee", "2026-11-02 09:30 HKT",
                    checksum);
            assertThat(doc.getDocumentInformation().getTitle()).isEqualTo("HR Monthly Report 2026-10");
            // the font is embedded as a subset, so the file does not depend on fonts installed on the reader
            assertThat(doc.getPage(0).getResources().getFontNames()).isNotEmpty();
            assertThat(pdf.length).isLessThan(400_000);
        }
    }
}
