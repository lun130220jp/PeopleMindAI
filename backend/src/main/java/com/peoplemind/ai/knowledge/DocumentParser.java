package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.config.StorageProperties;
import com.peoplemind.ai.knowledge.ParsedDocument.Block;
import com.peoplemind.ai.knowledge.ParsedDocument.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.exception.TikaException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.microsoft.ooxml.OOXMLParser;
import org.springframework.stereotype.Component;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Text extraction: PDFBox for PDF (page numbers kept), Apache Tika's OOXML parser for DOCX (heading
 * styles become the section path), a UTF-8 reader for Markdown and TXT. Embedded objects are never parsed and
 * no parser follows external references. A PDF without a text layer is reported as {@code OCR_REQUIRED}.
 */
@Component
public class DocumentParser {

    /** "1. Purpose", "2.3 Scope" - numbered heading lines in PDF / TXT. */
    static final Pattern NUMBERED_HEADING = Pattern.compile("^(\\d{1,2}(?:\\.\\d{1,2}){0,3})\\.?\\s+(\\S.{0,100})$");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern BULLET = Pattern.compile("^(?:[-*+\\u2022\\u25CF]|\\d{1,3}[.)])\\s+(.+)$");
    private static final Pattern PAGE_FOOTER = Pattern.compile("(?i)^.{0,160}\\bpage\\s+\\d+\\s+(?:of|/)\\s+\\d+$");
    private static final Pattern MD_INLINE = Pattern.compile("\\*\\*|__|`");
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)\\s]+)\\)");
    private static final int MIN_TEXT_LAYER_CHARS = 20;

    private final StorageProperties limits;

    public DocumentParser(StorageProperties limits) {
        this.limits = limits;
    }

    public ParsedDocument parse(DocType type, byte[] content) {
        ParsedDocument doc = switch (type) {
            case PDF -> parsePdf(content);
            case DOCX -> parseDocx(content);
            case MARKDOWN -> parseMarkdown(UploadValidator.decodeUtf8Strict(content));
            case TEXT -> parseText(UploadValidator.decodeUtf8Strict(content));
        };
        if (doc.charCount() > limits.maxExtractedChars()) {
            throw DocumentRejectedException.invalid("TEXT_LIMIT_EXCEEDED",
                    "The extracted text exceeds " + limits.maxExtractedChars() + " characters");
        }
        if (doc.blocks().isEmpty()) {
            throw DocumentRejectedException.invalid("NO_TEXT_CONTENT", "The document contains no extractable text");
        }
        return doc;
    }

    // ------------------------------------------------------------------ PDF

    ParsedDocument parsePdf(byte[] content) {
        try (PDDocument pdf = Loader.loadPDF(content)) {
            if (pdf.isEncrypted()) {
                throw DocumentRejectedException.invalid("ENCRYPTED_FILE", "Encrypted PDF files are not accepted");
            }
            int pages = pdf.getNumberOfPages();
            if (pages > limits.maxPdfPages()) {
                throw DocumentRejectedException.invalid("PAGE_LIMIT_EXCEEDED", "The PDF has too many pages");
            }
            List<List<String>> pageLines = new ArrayList<>();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            long textChars = 0;
            for (int p = 1; p <= pages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = TextNormalizer.normalize(stripper.getText(pdf));
                textChars += text.codePoints().filter(c -> !Character.isWhitespace(c)).count();
                if (textChars > limits.maxExtractedChars()) {
                    throw DocumentRejectedException.invalid("TEXT_LIMIT_EXCEEDED", "The extracted text is too long");
                }
                pageLines.add(text.isEmpty() ? List.of() : List.of(text.split("\n")));
            }
            if (textChars < MIN_TEXT_LAYER_CHARS) {
                throw DocumentRejectedException.invalid("OCR_REQUIRED",
                        "The PDF has no text layer; scanned documents need OCR, which is not supported");
            }
            Set<String> repeated = repeatedLines(pageLines);
            Builder b = new Builder();
            for (int p = 0; p < pageLines.size(); p++) {
                b.page = p + 1;
                boolean first = p == 0;
                for (String line : pageLines.get(p)) {
                    if (line.isBlank() || repeated.contains(digitless(line)) || PAGE_FOOTER.matcher(line).matches()) {
                        continue;
                    }
                    if (first && b.title == null) {
                        b.heading(1, line);   // the first line of a PDF is its title
                        continue;
                    }
                    Matcher h = NUMBERED_HEADING.matcher(line);
                    Matcher li = BULLET.matcher(line);
                    if (h.matches() && looksLikeHeading(h.group(2))) {
                        b.heading(2 + h.group(1).split("\\.").length - 1, line);
                    } else if (li.matches() && !h.matches()) {
                        b.listItem(li.group(1));
                    } else {
                        b.continueText(line);
                    }
                }
                b.flush();
            }
            return b.build(pages);
        } catch (IOException e) {
            throw DocumentRejectedException.invalid("UNREADABLE_FILE", "The PDF could not be read");
        }
    }

    /** Header / footer lines that repeat (ignoring digits) on most pages of a multi-page PDF. */
    private static Set<String> repeatedLines(List<List<String>> pages) {
        Set<String> result = new HashSet<>();
        if (pages.size() < 2) {
            return result;
        }
        Map<String, Integer> counts = new HashMap<>();
        for (List<String> lines : pages) {
            Set<String> seen = new HashSet<>();
            for (String l : lines) {
                if (!l.isBlank() && seen.add(digitless(l))) {
                    counts.merge(digitless(l), 1, Integer::sum);
                }
            }
        }
        int threshold = (int) Math.ceil(pages.size() * 0.6);
        counts.forEach((k, v) -> {
            if (v >= threshold) {
                result.add(k);
            }
        });
        return result;
    }

    private static String digitless(String line) {
        return line.replaceAll("\\d+", "#");
    }

    /** A heading is short and does not end like a sentence. */
    static boolean looksLikeHeading(String text) {
        String t = text.strip();
        return t.length() <= 100 && !t.endsWith(".") && !t.endsWith("。") && !t.endsWith(",") && !t.endsWith("，")
                && !t.endsWith(";") && !t.endsWith("；") && !t.endsWith(":");
    }

    // ------------------------------------------------------------------ DOCX

    ParsedDocument parseDocx(byte[] content) {
        DocxHandler handler = new DocxHandler(limits.maxExtractedChars());
        ParseContext context = new ParseContext();
        context.set(EmbeddedDocumentExtractor.class, new NoEmbedded());
        try (TikaInputStream in = TikaInputStream.get(content)) {
            new OOXMLParser().parse(in, handler, new Metadata(), context);
        } catch (TextLimit e) {
            throw DocumentRejectedException.invalid("TEXT_LIMIT_EXCEEDED", "The extracted text is too long");
        } catch (IOException | SAXException | TikaException e) {
            if (e.getCause() instanceof TextLimit || e instanceof SAXException && e.getMessage() != null
                    && e.getMessage().contains(TextLimit.MESSAGE)) {
                throw DocumentRejectedException.invalid("TEXT_LIMIT_EXCEEDED", "The extracted text is too long");
            }
            throw DocumentRejectedException.invalid("UNREADABLE_FILE", "The DOCX file could not be read");
        }
        return handler.builder.build(null);
    }

    private static final class NoEmbedded implements EmbeddedDocumentExtractor {
        @Override
        public boolean shouldParseEmbedded(Metadata metadata, ParseContext context) {
            return false;
        }

        @Override
        public void parseEmbedded(TikaInputStream stream, org.xml.sax.ContentHandler handler, Metadata metadata,
                ParseContext context, boolean outputHtml) {
            // embedded objects are never parsed
        }
    }

    private static final class TextLimit extends SAXException {
        static final String MESSAGE = "peoplemind-text-limit";

        TextLimit() {
            super(MESSAGE);
        }
    }

    /** Collects Tika XHTML block elements: h1-h6, p and li. */
    private static final class DocxHandler extends DefaultHandler {
        final Builder builder = new Builder();
        private final int maxChars;
        private final StringBuilder text = new StringBuilder();
        private String element;
        private int depth;
        private long total;

        DocxHandler(int maxChars) {
            this.maxChars = maxChars;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) {
            String name = localName == null || localName.isEmpty() ? qName : localName;
            if (isBlock(name)) {
                if (depth == 0) {
                    element = name;
                    text.setLength(0);
                }
                depth++;
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) throws SAXException {
            if (depth > 0) {
                text.append(ch, start, length);
                total += length;
                if (total > maxChars) {
                    throw new TextLimit();
                }
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String name = localName == null || localName.isEmpty() ? qName : localName;
            if (!isBlock(name) || depth == 0) {
                return;
            }
            depth--;
            if (depth > 0) {
                return;
            }
            String t = TextNormalizer.normalize(text.toString()).replace('\n', ' ');
            if (t.isEmpty()) {
                return;
            }
            if (element.length() == 2 && element.charAt(0) == 'h' && Character.isDigit(element.charAt(1))) {
                builder.heading(element.charAt(1) - '0', t);
            } else {
                Matcher li = BULLET.matcher(t);
                if (element.equals("li") || li.matches()) {
                    builder.listItem(li.matches() ? li.group(1) : t);
                } else {
                    builder.paragraph(t);
                }
            }
        }

        private static boolean isBlock(String name) {
            return name.equals("p") || name.equals("li") || (name.length() == 2 && name.charAt(0) == 'h'
                    && name.charAt(1) >= '1' && name.charAt(1) <= '6');
        }
    }

    // ------------------------------------------------------------------ Markdown / TXT

    ParsedDocument parseMarkdown(String raw) {
        Builder b = new Builder();
        boolean fence = false;
        for (String line : TextNormalizer.normalize(raw).split("\n")) {
            if (line.startsWith("```") || line.startsWith("~~~")) {
                fence = !fence;
                b.flush();
                continue;
            }
            if (fence) {
                b.continueText(line);
                continue;
            }
            if (line.isBlank()) {
                b.flush();
                continue;
            }
            Matcher h = MD_HEADING.matcher(line);
            Matcher li = BULLET.matcher(line);
            if (h.matches()) {
                b.heading(h.group(1).length(), inline(h.group(2)));
            } else if (li.matches()) {
                b.listItem(inline(li.group(1)));
            } else {
                b.continueText(inline(line));
            }
        }
        return b.build(null);
    }

    ParsedDocument parseText(String raw) {
        Builder b = new Builder();
        String[] lines = TextNormalizer.normalize(raw).split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                b.flush();
                continue;
            }
            boolean isolated = (i == 0 || lines[i - 1].isBlank()) && (i + 1 >= lines.length || lines[i + 1].isBlank());
            if (b.title == null && isolated) {
                b.heading(1, line);
                continue;
            }
            Matcher h = NUMBERED_HEADING.matcher(line);
            Matcher li = BULLET.matcher(line);
            if (isolated && h.matches() && looksLikeHeading(h.group(2))) {
                b.heading(2 + h.group(1).split("\\.").length - 1, line);
            } else if (li.matches() && !(h.matches() && isolated)) {
                b.listItem(li.group(1));
            } else {
                b.continueText(line);
            }
        }
        return b.build(null);
    }

    private static String inline(String s) {
        return MD_INLINE.matcher(MD_LINK.matcher(s).replaceAll("$1 ($2)")).replaceAll("");
    }

    // ------------------------------------------------------------------ block builder

    /** Accumulates blocks and the heading path. */
    static final class Builder {
        private final List<Block> blocks = new ArrayList<>();
        private final String[] path = new String[7];
        private final StringBuilder current = new StringBuilder();
        private Kind currentKind;
        String title;
        Integer page;
        private long chars;

        void heading(int level, String text) {
            flush();
            int lvl = Math.max(1, Math.min(6, level));
            if (title == null && lvl == 1) {
                title = text;
            }
            path[lvl] = text;
            for (int i = lvl + 1; i < path.length; i++) {
                path[i] = null;
            }
            blocks.add(new Block(Kind.HEADING, lvl, text, page, sectionPath()));
            chars += text.length();
        }

        void paragraph(String text) {
            flush();
            add(Kind.PARAGRAPH, text);
        }

        void listItem(String text) {
            flush();
            currentKind = Kind.LIST_ITEM;
            current.append(text);
        }

        void continueText(String line) {
            if (currentKind == null) {
                currentKind = Kind.PARAGRAPH;
            }
            String joined = TextNormalizer.joinWrapped(current.toString(), line.strip());
            current.setLength(0);
            current.append(joined);
        }

        void flush() {
            if (currentKind != null && !current.isEmpty()) {
                add(currentKind, current.toString());
            }
            current.setLength(0);
            currentKind = null;
        }

        private void add(Kind kind, String text) {
            String t = text.strip();
            if (!t.isEmpty()) {
                blocks.add(new Block(kind, 0, t, page, sectionPath()));
                chars += t.length();
            }
        }

        String sectionPath() {
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < path.length; i++) {
                if (path[i] != null) {
                    if (!sb.isEmpty()) {
                        sb.append(" > ");
                    }
                    sb.append(path[i]);
                }
            }
            String s = sb.toString();
            return s.length() > 500 ? s.substring(0, 497) + "..." : s;
        }

        ParsedDocument build(Integer pageCount) {
            flush();
            StringBuilder all = new StringBuilder();
            for (Block b : blocks) {
                all.append(b.text()).append('\n');
            }
            return new ParsedDocument(blocks, pageCount, (int) Math.min(Integer.MAX_VALUE, chars),
                    TextNormalizer.language(all.toString()));
        }
    }
}
