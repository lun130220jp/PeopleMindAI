package com.peoplemind.ai.knowledge;

import java.util.List;

/**
 * Normalised text of one document version.
 *
 * @param blocks    headings, paragraphs and list items in reading order
 * @param pageCount PDF page count; {@code null} for formats without pages (never invented)
 * @param charCount extracted characters
 * @param language  zh-Hant, en or bilingual
 */
public record ParsedDocument(List<Block> blocks, Integer pageCount, int charCount, String language) {

    public ParsedDocument {
        blocks = List.copyOf(blocks);
    }

    public enum Kind { HEADING, PARAGRAPH, LIST_ITEM }

    /**
     * @param level       heading level (1 = title); 0 for non-headings
     * @param pageNumber  1-based PDF page; {@code null} for DOCX / Markdown / TXT
     * @param sectionPath heading path, e.g. {@code "Annual Leave Policy > Entitlement"}
     */
    public record Block(Kind kind, int level, String text, Integer pageNumber, String sectionPath) {
    }
}
