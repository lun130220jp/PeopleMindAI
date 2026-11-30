package com.peoplemind.ai.report;

import com.peoplemind.ai.report.ReportMetrics.DepartmentMetrics;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportMetrics.PeriodMetrics;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

/**
 * Renders a published report version to PDF. Every
 * number comes from the immutable metric snapshot; the narrative is the validated summary with its placeholders
 * substituted from the same snapshot. Noto Sans TC (OFL, resources/fonts) is embedded as a subset so Chinese and
 * English render the same everywhere. Deterministic apart from the PDF producer timestamps.
 */
@Component
public class ReportPdfRenderer {

    static final String FONT_RESOURCE = "/fonts/NotoSansTC-Regular.ttf";
    private static final float MARGIN = 50;
    private static final PDRectangle PAGE = PDRectangle.A4;
    private static final Color INK = new Color(0x1F, 0x29, 0x37);
    private static final Color MUTED = new Color(0x5B, 0x65, 0x73);
    private static final Color RULE = new Color(0xD5, 0xD9, 0xDF);
    private static final Color CURRENT = new Color(0x1D, 0x4E, 0x89);
    private static final Color PREVIOUS = new Color(0x9F, 0xB7, 0xD4);

    private volatile byte[] fontBytes;

    /** Everything the PDF shows; assembled by the export worker from the published version. */
    public record Input(String tenantName, String scopeName, String period, int versionNumber, MetricSet metrics,
            ReportSummaryValidator.Rendered rendered, List<String> sourceTitles, String approverName,
            OffsetDateTime publishedAt, String snapshotChecksum, String contentHash, ZoneId zone) {
    }

    public byte[] render(Input in) {
        try (PDDocument doc = new PDDocument()) {
            PDType0Font font;
            try (InputStream fontStream = new java.io.ByteArrayInputStream(font())) {
                font = PDType0Font.load(doc, fontStream, true);
            }
            PDDocumentInformation info = doc.getDocumentInformation();
            info.setTitle("HR Monthly Report " + in.period());
            info.setSubject("PeopleMind AI HR_MONTHLY " + in.period() + " v" + in.versionNumber());
            info.setProducer("PeopleMind AI");
            Writer w = new Writer(doc, font);
            w.text("HR 月報 · HR Monthly Report", 20, INK);
            // a tenant-wide report's scope is the tenant itself: name it once
            String scope = in.scopeName() == null || in.scopeName().equals(in.tenantName()) ? ""
                    : safe(in.scopeName()) + " · ";
            w.text(in.period() + " · " + scope + safe(in.tenantName()), 12, MUTED);
            w.text("第 %d 版 Version %d · 發布 Published %s · 批准 Approved by %s".formatted(in.versionNumber(),
                    in.versionNumber(), in.publishedAt() == null ? "-"
                            : in.publishedAt().atZoneSameInstant(in.zone())
                                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z")),
                    safe(in.approverName())), 9, MUTED);
            w.gap(10);
            w.heading("主要指標 Key metrics");
            kpiTable(w, in.metrics());
            w.gap(8);
            if (in.metrics().departmentBreakdown().size() > 1) {
                w.heading("部門人數 Headcount by department");
                chart(w, in.metrics());
                departmentTable(w, in.metrics());
                w.gap(8);
            }
            w.heading("摘要 Summary");
            w.paragraph(in.rendered().headline(), 11, INK);
            if (!in.rendered().keyFindings().isEmpty()) {
                w.gap(4);
                w.text("主要發現 Key findings", 10, MUTED);
                for (String f : in.rendered().keyFindings()) {
                    w.paragraph("• " + f, 10, INK);
                }
            }
            if (!in.rendered().risks().isEmpty()) {
                w.gap(4);
                w.text("風險 Risks", 10, MUTED);
                for (String r : in.rendered().risks()) {
                    w.paragraph("• " + r, 10, INK);
                }
            }
            w.gap(8);
            w.heading("資料來源 Sources");
            w.paragraph("• SQL 匯總指標快照 SQL metric snapshot (sha256 " + in.snapshotChecksum() + ")", 9, INK);
            for (String s : in.sourceTitles()) {
                w.paragraph("• " + s, 9, INK);
            }
            w.gap(8);
            w.paragraph("所有數字由 SQL 計算並凍結於不可修改的指標快照；AI 只撰寫敘述，並已與快照逐一核對。"
                    + " All figures are computed by SQL and frozen in an immutable metric snapshot; the AI only wrote"
                    + " the narrative, which was reconciled against the snapshot. Content hash " + in.contentHash(),
                    8, MUTED);
            w.close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void kpiTable(Writer w, MetricSet m) throws IOException {
        float[] cols = {190, 75, 75, 75, 80};
        w.row(cols, new String[] {"指標 Metric", m.period(), m.comparisonPeriod(), "變動 Change", "變動率 Change %"},
                9, MUTED, true);
        PeriodMetrics c = m.current();
        PeriodMetrics p = m.previous();
        kpi(w, cols, "在職人數 Headcount", c.headcount(), p.headcount());
        kpi(w, cols, "新入職 New joiners", c.newJoiners(), p.newJoiners());
        kpi(w, cols, "離職 Departures", c.departures(), p.departures());
        kpi(w, cols, "淨變動 Net change", c.netChange(), p.netChange());
        kpi(w, cols, "請假日數 Leave days", c.leaveUsageDays(), p.leaveUsageDays());
        w.row(cols, new String[] {"人數增長率 Headcount growth", percent(m.headcountGrowth()), "", "", ""}, 10, INK,
                false);
    }

    private static void kpi(Writer w, float[] cols, String label, int cur, int prev) throws IOException {
        w.row(cols, new String[] {label, Integer.toString(cur), Integer.toString(prev), signed(cur - prev),
                percent(ReportMetrics.growth(cur, prev))}, 10, INK, false);
    }

    private static void departmentTable(Writer w, MetricSet m) throws IOException {
        float[] cols = {135, 55, 70, 60, 65, 110};
        w.row(cols, new String[] {"部門 Department", "人數 HC", "變動 Change", "新入職 Joiners", "離職 Leavers",
                "年假日數 Leave days"}, 8, MUTED, true);
        for (DepartmentMetrics d : m.departmentBreakdown()) {
            int leave = d.current().leaveUsageDays();
            w.row(cols, new String[] {safe(d.departmentName()), Integer.toString(d.current().headcount()),
                    signed(d.current().headcount() - d.previous().headcount()),
                    Integer.toString(d.current().newJoiners()), Integer.toString(d.current().departures()),
                    leave + " (" + signed(leave - d.previous().leaveUsageDays()) + ")"}, 10, INK, false);
        }
    }

    /** Grouped bar chart (current vs previous headcount per department), drawn with vector rectangles. */
    private static void chart(Writer w, MetricSet m) throws IOException {
        List<DepartmentMetrics> ds = m.departmentBreakdown();
        float height = 120;
        w.ensure(height + 34);
        float left = MARGIN + 10;
        float width = PAGE.getWidth() - 2 * MARGIN - 20;
        float base = w.y - height;
        int max = 1;
        for (DepartmentMetrics d : ds) {
            max = Math.max(max, Math.max(d.current().headcount(), d.previous().headcount()));
        }
        PDPageContentStream cs = w.cs;
        cs.setStrokingColor(RULE);
        cs.moveTo(left, base);
        cs.lineTo(left + width, base);
        cs.stroke();
        float group = width / ds.size();
        float bar = Math.min(22, group / 3);
        for (int i = 0; i < ds.size(); i++) {
            DepartmentMetrics d = ds.get(i);
            float x = left + i * group + (group - 2 * bar - 4) / 2;
            float hc = height * d.current().headcount() / max;
            float hp = height * d.previous().headcount() / max;
            cs.setNonStrokingColor(PREVIOUS);
            cs.addRect(x, base, bar, hp);
            cs.fill();
            cs.setNonStrokingColor(CURRENT);
            cs.addRect(x + bar + 4, base, bar, hc);
            cs.fill();
            w.at(x, base + hp + 3, Integer.toString(d.previous().headcount()), 7, MUTED);
            w.at(x + bar + 4, base + hc + 3, Integer.toString(d.current().headcount()), 7, INK);
            w.at(x, base - 11, safe(d.departmentCode()), 8, MUTED);
        }
        float ly = base - 24;
        cs.setNonStrokingColor(PREVIOUS);
        cs.addRect(left, ly, 8, 8);
        cs.fill();
        w.at(left + 12, ly, m.comparisonPeriod(), 8, MUTED);
        cs.setNonStrokingColor(CURRENT);
        cs.addRect(left + 80, ly, 8, 8);
        cs.fill();
        w.at(left + 92, ly, m.period(), 8, MUTED);
        w.y = ly - 14;
    }

    static String signed(int v) {
        return v > 0 ? "+" + v : Integer.toString(v);
    }

    static String percent(BigDecimal ratio) {
        if (ratio == null) {
            return "N/A";
        }
        BigDecimal pct = ratio.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
        return (pct.signum() > 0 ? "+" : "") + pct.toPlainString() + "%";
    }

    private static String safe(String s) {
        return s == null ? "-" : s;
    }

    private byte[] font() throws IOException {
        byte[] b = fontBytes;
        if (b == null) {
            try (InputStream in = ReportPdfRenderer.class.getResourceAsStream(FONT_RESOURCE)) {
                if (in == null) {
                    throw new IOException("report font missing");
                }
                b = in.readAllBytes();
            }
            fontBytes = b;
        }
        return b;
    }

    /** Minimal flowing layout: lines, wrapped paragraphs, table rows and automatic page breaks. */
    private static final class Writer {
        private final PDDocument doc;
        private final PDType0Font font;
        private final Map<Integer, Boolean> glyphs = new HashMap<>();
        PDPageContentStream cs;
        float y;

        Writer(PDDocument doc, PDType0Font font) throws IOException {
            this.doc = doc;
            this.font = font;
            newPage();
        }

        void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            PDPage page = new PDPage(PAGE);
            doc.addPage(page);
            cs = new PDPageContentStream(doc, page);
            y = PAGE.getHeight() - MARGIN;
        }

        void close() throws IOException {
            cs.close();
        }

        void ensure(float needed) throws IOException {
            if (y - needed < MARGIN) {
                newPage();
            }
        }

        void gap(float g) {
            y -= g;
        }

        void heading(String s) throws IOException {
            ensure(30);
            y -= 4;
            text(s, 13, INK);
            cs.setStrokingColor(RULE);
            cs.moveTo(MARGIN, y + 2);
            cs.lineTo(PAGE.getWidth() - MARGIN, y + 2);
            cs.stroke();
            y -= 6;
        }

        void text(String s, float size, Color color) throws IOException {
            ensure(size + 6);
            y -= size + 4;
            at(MARGIN, y, s, size, color);
        }

        void at(float x, float yy, String s, float size, Color color) throws IOException {
            cs.beginText();
            cs.setFont(font, size);
            cs.setNonStrokingColor(color);
            cs.newLineAtOffset(x, yy);
            cs.showText(printable(s));
            cs.endText();
        }

        void paragraph(String s, float size, Color color) throws IOException {
            for (String line : wrap(printable(s), size, PAGE.getWidth() - 2 * MARGIN)) {
                text(line, size, color);
            }
        }

        void row(float[] cols, String[] cells, float size, Color color, boolean header) throws IOException {
            ensure(size + 10);
            y -= size + 6;
            float x = MARGIN;
            for (int i = 0; i < cols.length; i++) {
                String cell = printable(cells[i]);
                List<String> fit = wrap(cell, size, cols[i] - 6);
                at(x, y, fit.isEmpty() ? "" : fit.get(0), size, color);
                x += cols[i];
            }
            if (header) {
                cs.setStrokingColor(RULE);
                cs.moveTo(MARGIN, y - 3);
                cs.lineTo(MARGIN + sum(cols), y - 3);
                cs.stroke();
            }
        }

        private static float sum(float[] a) {
            float s = 0;
            for (float v : a) {
                s += v;
            }
            return s;
        }

        /** Greedy wrap; breaks at spaces for Latin text and between any two CJK characters. */
        List<String> wrap(String s, float size, float maxWidth) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder line = new StringBuilder();
            int lastSpace = -1;
            int i = 0;
            while (i < s.length()) {
                int cp = s.codePointAt(i);
                String ch = new String(Character.toChars(cp));
                line.append(ch);
                if (cp == ' ') {
                    lastSpace = line.length() - 1;
                }
                if (width(line.toString(), size) > maxWidth && line.length() > 1) {
                    String rest;
                    if (lastSpace > 0 && !isCjk(cp)) {
                        rest = line.substring(lastSpace + 1);
                        line.setLength(lastSpace);
                    } else {
                        rest = ch;
                        line.setLength(line.length() - ch.length());
                    }
                    lines.add(line.toString().stripTrailing());
                    line = new StringBuilder(rest);
                    lastSpace = -1;
                }
                i += Character.charCount(cp);
            }
            if (!line.isEmpty()) {
                lines.add(line.toString());
            }
            return lines;
        }

        private float width(String s, float size) throws IOException {
            return font.getStringWidth(s) / 1000 * size;
        }

        private static boolean isCjk(int cp) {
            Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
            return sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA
                    || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HANGUL
                    || Character.UnicodeBlock.of(cp) == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                    || Character.UnicodeBlock.of(cp) == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
        }

        /** Characters the font cannot draw (emoji, control characters) become '?' instead of failing the export. */
        String printable(String s) {
            StringBuilder sb = new StringBuilder(s.length());
            s.codePoints().forEach(cp -> {
                if (Character.isISOControl(cp)) {
                    sb.append(' ');
                } else if (glyphs.computeIfAbsent(cp, this::drawable)) {
                    sb.appendCodePoint(cp);
                } else {
                    sb.append('?');
                }
            });
            return sb.toString();
        }

        private boolean drawable(int cp) {
            try {
                font.encode(new String(Character.toChars(cp)));
                return true;
            } catch (IllegalArgumentException | IOException e) {
                return false;
            }
        }
    }
}
