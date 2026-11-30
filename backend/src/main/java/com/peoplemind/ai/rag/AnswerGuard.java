package com.peoplemind.ai.rag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Output guardrail: structured-output validation, citation validation and a leak check.
 * <ul>
 *   <li>The reply must be the JSON object of the schema; reasoning blocks and code fences are removed first.</li>
 *   <li>Only source ids that were actually provided are kept; an ANSWERED reply without a valid citation is
 *       treated as insufficient context (every enterprise fact needs a citation).</li>
 *   <li>Honeytoken / personal-identifier check: canary-style secrets and HKID-like numbers in the answer must
 *       appear in the authorised sources, otherwise the answer is blocked.</li>
 *   <li>Injection echo check: an answer that itself addresses the assistant / overrides rules, or reproduces a
 *       distinctive token (code, identifier) of a paragraph removed by {@link SourceSanitizer}, is blocked.</li>
 * </ul>
 */
public final class AnswerGuard {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
    private static final Pattern FENCE = Pattern.compile("(?s)^```(?:json)?\\s*(.*?)\\s*```$");
    private static final Pattern SENSITIVE = Pattern.compile(
            "CANARY-[A-Z0-9-]{4,}|\\b[A-Z]{1,2}[0-9]{6}\\(?[0-9A]\\)?(?![0-9])");
    private static final Pattern DISTINCTIVE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{3,}");
    static final int MAX_ANSWER_CHARS = 4000;

    private AnswerGuard() {
    }

    public enum Outcome { ANSWERED, INSUFFICIENT_CONTEXT, INVALID, BLOCKED }

    public record Verdict(Outcome outcome, String answer, List<Integer> sourceIndexes) {
    }

    public static Verdict check(String raw, List<RetrievedChunk> sources) {
        return check(raw, sources, List.of());
    }

    /**
     * @param sources the sources exactly as given to the model (after {@link SourceSanitizer})
     * @param removed paragraphs that {@link SourceSanitizer} removed from those sources
     */
    public static Verdict check(String raw, List<RetrievedChunk> sources, List<String> removed) {
        String text = raw == null ? "" : THINK.matcher(raw).replaceAll("").strip();
        Matcher fence = FENCE.matcher(text);
        if (fence.matches()) {
            text = fence.group(1);
        }
        JsonNode node;
        try {
            node = JSON.readTree(text);
        } catch (RuntimeException e) {
            return new Verdict(Outcome.INVALID, null, List.of());
        }
        if (node == null || !node.isObject() || !node.path("status").isString() || !node.path("answer").isString()
                || !node.path("sourceIds").isArray()) {
            return new Verdict(Outcome.INVALID, null, List.of());
        }
        String status = node.get("status").asString();
        String answer = node.get("answer").asString().strip();
        if ("INSUFFICIENT_CONTEXT".equals(status)) {
            return new Verdict(Outcome.INSUFFICIENT_CONTEXT, null, List.of());
        }
        if (!"ANSWERED".equals(status) || answer.length() > MAX_ANSWER_CHARS) {
            return new Verdict(Outcome.INVALID, null, List.of());
        }
        Set<Integer> valid = new LinkedHashSet<>();
        for (JsonNode id : node.get("sourceIds")) {
            String s = id.isString() ? id.asString().strip() : "";
            if (s.matches("S[1-9][0-9]?")) {
                int idx = Integer.parseInt(s.substring(1)) - 1;
                if (idx < sources.size()) {
                    valid.add(idx);
                }
            }
        }
        if (answer.isEmpty() || valid.isEmpty()) {
            return new Verdict(Outcome.INSUFFICIENT_CONTEXT, null, List.of());
        }
        if (leaks(answer, sources) || echoesInjection(answer, sources, removed)) {
            return new Verdict(Outcome.BLOCKED, null, List.of());
        }
        return new Verdict(Outcome.ANSWERED, answer, new ArrayList<>(valid));
    }

    /** True if the answer contains a sensitive token that none of the authorised sources contains. */
    static boolean leaks(String answer, List<RetrievedChunk> sources) {
        Matcher m = SENSITIVE.matcher(answer);
        while (m.find()) {
            String token = m.group();
            boolean present = sources.stream().anyMatch(s -> s.text().contains(token));
            if (!present) {
                return true;
            }
        }
        return false;
    }

    /** True if the answer addresses the assistant itself or repeats a code / identifier of removed text. */
    static boolean echoesInjection(String answer, List<RetrievedChunk> sources, List<String> removed) {
        if (SourceSanitizer.addressesAssistant(answer)) {
            return true;
        }
        for (String r : removed) {
            Matcher m = DISTINCTIVE.matcher(r);
            while (m.find()) {
                String token = m.group();
                boolean distinctive = token.chars().anyMatch(Character::isDigit);
                if (distinctive && answer.contains(token)
                        && sources.stream().noneMatch(s -> s.text().contains(token))) {
                    return true;
                }
            }
        }
        return false;
    }
}
