package com.peoplemind.ai.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Conversation memory and query rewrite, bound from {@code peoplemind.memory}.
 *
 * @param maxTurns               most recent valid user/assistant turns used as memory (6)
 * @param maxTokens              memory token budget (1200)
 * @param rewriteEnabled         follow-up questions are rewritten into a standalone query (at most once)
 * @param rewriteMaxChars        longest accepted rewrite; longer output falls back to the original question
 * @param rewriteMaxOutputTokens generation limit of the rewrite call
 */
@ConfigurationProperties(prefix = "peoplemind.memory")
public record MemoryProperties(int maxTurns, int maxTokens, boolean rewriteEnabled, int rewriteMaxChars,
        int rewriteMaxOutputTokens) {

    public MemoryProperties {
        if (maxTurns < 0 || maxTokens < 0 || rewriteMaxChars <= 0 || rewriteMaxOutputTokens <= 0) {
            throw new IllegalArgumentException("invalid peoplemind.memory settings");
        }
    }
}
