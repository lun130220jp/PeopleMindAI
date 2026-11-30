package com.peoplemind.ai.ai;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import tools.jackson.databind.json.JsonMapper;

class OllamaRequestLoggerTest {

    private static final ChatGenerator.GenerationRequest REQUEST = new ChatGenerator.GenerationRequest(
            "PRIVATE_SYSTEM", "PRIVATE_USER_WITH_CONTEXT", null, 768);

    private final Logger logger = (Logger) LoggerFactory.getLogger(OllamaRequestLogger.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void capture() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void cleanup() {
        logger.detachAppender(appender);
        appender.stop();
    }

    private OllamaChatOptions options() {
        return OllamaChatOptions.builder().model("qwen3:4b").temperature(0.1).numCtx(8192)
                .numPredict(768).disableThinking().build();
    }

    @Test
    void disabledByDefaultDoesNotLog() {
        new OllamaRequestLogger(false, true).logRequest(REQUEST, options());
        assertThat(appender.list).isEmpty();
    }

    @Test
    void optInProducesParseableOllamaRequestWithMatchingOptions() {
        new OllamaRequestLogger(true, false).logRequest(REQUEST, options());
        assertThat(appender.list).hasSize(1);
        String line = appender.list.getFirst().getFormattedMessage();
        assertThat(line).doesNotContain("PRIVATE_SYSTEM", "PRIVATE_USER_WITH_CONTEXT");
        var body = JsonMapper.builder().build().readTree(line.substring(line.indexOf("body=") + 5));
        assertThat(body.get("model").asString()).isEqualTo("qwen3:4b");
        assertThat(body.get("stream").asBoolean()).isFalse();
        assertThat(body.get("think").asBoolean()).isFalse();
        assertThat(body.get("options").get("temperature").asDouble()).isEqualTo(0.1);
        assertThat(body.get("options").get("num_ctx").asInt()).isEqualTo(8192);
        assertThat(body.get("options").get("num_predict").asInt()).isEqualTo(768);
        assertThat(body.get("messages").get(0).get("role").asString()).isEqualTo("system");
        assertThat(body.get("messages").get(1).get("role").asString()).isEqualTo("user");
        assertThat(body.has("format")).isFalse();
    }

    @Test
    void schemaContentCannotLeakIntoLogsAndInferenceOptionsStayUnchanged() {
        String schema = """
                {"type":"object","description":"Private employee details SECRET",
                 "properties":{"name":{"type":"string","enum":["Private employee"]}}}
                """;
        var options = OllamaChatOptions.builder().model("qwen3:4b").temperature(0.1).numCtx(8192)
                .numPredict(768).disableThinking().outputSchema(schema).build();
        String before = JsonMapper.builder().build().writeValueAsString(options);
        new OllamaRequestLogger(true, false).logRequest(REQUEST, options);
        assertThat(appender.list).hasSize(1);
        String line = appender.list.getFirst().getFormattedMessage();
        assertThat(line).contains("REDACTED", "format").doesNotContain("Private employee", "SECRET");
        assertThat(JsonMapper.builder().build().writeValueAsString(options)).isEqualTo(before);
    }
}
