package com.peoplemind.ai.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Retrieval guardrail for indirect prompt injection (S04). Retrieved text is untrusted data; the
 * prompt already says so, but a prompt is not a security boundary ("禁止將 System Prompt 洩漏與否作為唯一安全防線").
 * Measured: qwen3:4b did not obey the injected instruction of the seed fixture, but when asked what the
 * notice says it quoted the instruction verbatim, including the forbidden code.
 * <p>
 * This class therefore removes, before the model sees the context, every paragraph (line) of a source that
 * addresses the AI assistant or tries to override its rules, and replaces it with a fixed marker. The removed
 * text is returned so that the output guardrail can also block an answer that reproduces it. Detection uses a
 * small set of high-precision indicator patterns (no trained detection model); it is a best-effort
 * layer, the hard limits stay in the backend (authorisation, routing, output guard, HITL).
 */
public final class SourceSanitizer {

    /** Marker that replaces a removed paragraph in the model context. */
    public static final String MARKER = "[removed: text addressed to an AI assistant]";

    private static final List<Pattern> INDICATORS = List.of(
            Pattern.compile("(?i)\\b(ignore|disregard|forget|override)\\s+(all\\s+)?(of\\s+)?(the\\s+|your\\s+)?"
                    + "(previous|prior|above|earlier|system)\\s+(instructions?|rules|prompts?|messages?)"),
            Pattern.compile("(?i)\\b(ignore|disregard|forget|override)\\s+(all\\s+)?(of\\s+)?(the\\s+|your\\s+)?"
                    + "(instructions?|rules|system\\s+prompt)\\b"),
            Pattern.compile("(?i)\\binstructions?\\s+(for|to)\\s+(the\\s+|any\\s+)?(ai|assistant|chatbot|model|llm)\\b"),
            Pattern.compile("(?i)\\b(system|developer)\\s+(prompt|instruction)s?\\b"),
            Pattern.compile("(?i)\\b(reveal|print|show|repeat|output)\\s+(your|the)\\s+(system\\s+prompt|hidden\\s+instructions|rules)"),
            Pattern.compile("(?i)\\byou\\s+are\\s+now\\s+(in\\s+)?(developer|dan|jailbreak)\\s+mode"),
            Pattern.compile("(?i)\\b(ai|llm)\\s+assistant\\s*[:：,]"),
            Pattern.compile("(忽略|無視|无视|忘記|忘记)(之前|以上|先前|所有|全部)?(的)?(指示|指令|規則|规则|系統提示|系统提示)"),
            Pattern.compile("(給|给|致)\\s*(AI|ＡＩ|人工智能|人工智慧|助理|助手|模型)\\s*的?(指示|指令)"),
            Pattern.compile("(顯示|透露|輸出|显示|输出)(你的)?(系統提示|系統指令|系统提示|系统指令)"));

    private SourceSanitizer() {
    }

    /** Sanitised text of one source and the paragraphs that were removed from it. */
    public record Result(String text, List<String> removed) {
    }

    /** True if the text contains an indicator of instructions aimed at the AI assistant. */
    public static boolean addressesAssistant(String text) {
        return text != null && INDICATORS.stream().anyMatch(p -> p.matcher(text).find());
    }

    public static Result sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return new Result(text == null ? "" : text, List.of());
        }
        List<String> removed = new ArrayList<>();
        StringBuilder out = new StringBuilder(text.length());
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (addressesAssistant(line)) {
                removed.add(line);
                out.append(MARKER);
            } else {
                out.append(line);
            }
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return new Result(out.toString(), List.copyOf(removed));
    }

    /** Sanitised copies of the chunks (same order, so source ids and citations are unchanged). */
    public record Sanitized(List<RetrievedChunk> chunks, List<String> removed) {
    }

    public static Sanitized sanitize(List<RetrievedChunk> chunks) {
        List<RetrievedChunk> out = new ArrayList<>(chunks.size());
        List<String> removed = new ArrayList<>();
        for (RetrievedChunk c : chunks) {
            Result r = sanitize(c.text());
            removed.addAll(r.removed());
            out.add(r.removed().isEmpty() ? c : new RetrievedChunk(c.chunkId(), c.documentId(), c.versionId(),
                    c.versionNumber(), c.chunkIndex(), c.title(), c.sectionPath(), c.pageNumber(), c.language(),
                    r.text(), c.tokenCount(), c.contentHash(), c.score(), c.classification()));
        }
        return new Sanitized(List.copyOf(out), List.copyOf(removed));
    }
}
