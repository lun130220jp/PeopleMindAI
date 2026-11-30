package com.peoplemind.ai.ai;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Redacted replay template, or explicitly opted-in full requests for local reproduction. */
@Component
public class OllamaRequestLogger {

    private static final Logger log = LoggerFactory.getLogger(OllamaRequestLogger.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final boolean enabled;
    private final boolean includeContent;

    public OllamaRequestLogger(@Value("${peoplemind.ai.log-ollama-request:false}") boolean enabled,
            @Value("${peoplemind.ai.log-ollama-request-content:false}") boolean includeContent) {
        this.enabled = enabled;
        this.includeContent = includeContent;
    }

    public void logRequest(ChatGenerator.GenerationRequest request, OllamaChatOptions options) {
        if (!enabled || !log.isInfoEnabled()) {
            return;
        }
        try {
            // Use the same Spring AI wire types as OllamaChatModel. Full content is an explicit local-debug
            // exception requested by the owner; otherwise omit entire texts rather than guessing with regex.
            var builder = OllamaApi.ChatRequest.builder(options.getModel())
                    .stream(false).options(options).think(options.getThinkOption())
                    .messages(List.of(
                            OllamaApi.Message.builder(OllamaApi.Message.Role.SYSTEM)
                                    .content(includeContent ? request.system()
                                            : "[REDACTED: insert system message locally]").build(),
                            OllamaApi.Message.builder(OllamaApi.Message.Role.USER)
                                    .content(includeContent ? request.user()
                                            : "[REDACTED: insert user message and context locally]").build()));
            if (options.getFormat() != null) {
                builder.format(includeContent ? options.getFormat()
                        : Map.of("$comment", "REDACTED: replace format with the original JSON schema locally"));
            }
            if (options.getKeepAlive() != null) {
                builder.keepAlive(options.getKeepAlive());
            }
            log.info("Ollama manual replay {}: POST /api/chat body={}",
                    includeContent ? "request (full content)" : "template (content redacted)",
                    JSON.writeValueAsString(builder.build()));
        } catch (RuntimeException e) {
            // Logging must not break inference or echo an exception message containing request content.
            log.warn("Ollama replay template could not be serialized");
        }
    }
}
