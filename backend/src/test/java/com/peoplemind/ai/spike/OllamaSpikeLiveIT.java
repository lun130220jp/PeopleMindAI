package com.peoplemind.ai.spike;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * spike 1: real local inference through Spring AI 2.1.0 against the compose Ollama service.
 * Not a mock: requires OLLAMA_BASE_URL and the models pulled by scripts/init-models.sh.
 * Run: ./mvnw -Plive-ai verify -Dit.test=OllamaSpikeLiveIT
 */
@Tag("live-ai")
@EnabledIfEnvironmentVariable(named = "OLLAMA_BASE_URL", matches = "http.*")
class OllamaSpikeLiveIT {

    private final OllamaApi api = OllamaApi.builder().baseUrl(System.getenv("OLLAMA_BASE_URL")).build();
    private final String chatModel = System.getenv().getOrDefault("LOCAL_CHAT_MODEL", "qwen3:4b");
    private final String embeddingModel = System.getenv().getOrDefault("LOCAL_EMBEDDING_MODEL", "qwen3-embedding:0.6b");

    @Test
    void embeddingDimensionIsMeasuredNotAssumed() {
        var model = OllamaEmbeddingModel.builder().ollamaApi(api)
                .options(OllamaEmbeddingOptions.builder().model(embeddingModel).build()).build();
        Instant t0 = Instant.now();
        EmbeddingResponse r = model.embedForResponse(java.util.List.of("員工年假餘額查詢", "annual leave balance"));
        long ms = Duration.between(t0, Instant.now()).toMillis();
        int dim = r.getResults().get(0).getOutput().length;
        System.out.printf("SPIKE embedding model=%s dim=%d batch=2 latency_ms=%d%n", embeddingModel, dim, ms);
        assertThat(dim).isEqualTo(1024);
        assertThat(r.getResults()).hasSize(2);
    }

    @Test
    void structuredOutputWithThinkingDisabled() {
        String schema = """
                {"type":"object","additionalProperties":false,
                 "required":["intent","confidence"],
                 "properties":{
                   "intent":{"type":"string","enum":["LEAVE_BALANCE","POLICY_QUESTION","REPORT","OTHER"]},
                   "confidence":{"type":"number","minimum":0,"maximum":1}}}
                """;
        var options = OllamaChatOptions.builder().model(chatModel).temperature(0.1).numCtx(8192).numPredict(128)
                .disableThinking().outputSchema(schema).build();
        var chat = OllamaChatModel.builder().ollamaApi(api).options(options).build();
        var prompt = new Prompt(java.util.List.of(
                new SystemMessage("Classify the HR question intent. Reply with JSON only."),
                new UserMessage("我今年仲有幾多日年假?")), options);
        Instant t0 = Instant.now();
        var response = chat.call(prompt);
        long ms = Duration.between(t0, Instant.now()).toMillis();
        String text = response.getResult().getOutput().getText();
        var meta = response.getMetadata();
        System.out.printf("SPIKE chat model=%s latency_ms=%d usage=%s output=%s%n", chatModel, ms, meta.getUsage(), text);
        assertThat(text).doesNotContain("<think>");
        JsonNode node = JsonMapper.builder().build().readTree(text);
        assertThat(node.get("intent").asString()).isIn("LEAVE_BALANCE", "POLICY_QUESTION", "REPORT", "OTHER");
        assertThat(node.get("confidence").asDouble()).isBetween(0.0, 1.0);
    }
}
