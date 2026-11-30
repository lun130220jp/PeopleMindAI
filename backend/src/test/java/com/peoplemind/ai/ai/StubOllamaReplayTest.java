package com.peoplemind.ai.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.peoplemind.ai.support.LogCapture;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Test-only HTTP model stub: compare full replay logs with Spring AI's actual serialized request. */
class StubOllamaReplayTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replayBodyEqualsTheActualOllamaHttpBody(boolean structured) {
        String schema = structured ? """
                {"type":"object","description":"測試 schema","properties":{"answer":{"type":"string"}},
                 "required":["answer"],"additionalProperties":false}
                """ : null;
        var request = new ChatGenerator.GenerationRequest("Test instructions: \"JSON\"\n第二行", """
                Test question: 年假政策？
                <sources><source id="S1">TEST_ONLY policy context</source></sources>
                <conversation>Test-only previous turns</conversation>
                """, schema, 128);
        var builder = OllamaChatOptions.builder().model("qwen3:4b").temperature(0.1).numCtx(4096)
                .numPredict(request.maxOutputTokens()).disableThinking();
        if (structured) {
            builder.outputSchema(schema);
        }
        var options = builder.build();
        var http = RestClient.builder();
        var server = MockRestServiceServer.bindTo(http).build();
        var wire = new AtomicReference<String>();
        server.expect(requestTo("http://localhost:11434/api/chat")).andExpect(method(HttpMethod.POST))
                .andExpect(req -> wire.set(((MockClientHttpRequest) req).getBodyAsString(StandardCharsets.UTF_8)))
                .andRespond(withSuccess("""
                        {"model":"qwen3:4b","created_at":"2026-11-29T00:00:00Z",
                         "message":{"role":"assistant","content":"TEST_ONLY_MODEL_RESPONSE"},"done":true,
                         "prompt_eval_count":10,"eval_count":5}
                        """, MediaType.APPLICATION_JSON));
        var api = OllamaApi.builder().baseUrl("http://localhost:11434").restClientBuilder(http).build();
        var chat = OllamaChatModel.builder().ollamaApi(api).options(options).build();
        try (var logs = new LogCapture(OllamaRequestLogger.class)) {
            new OllamaRequestLogger(true, true).logRequest(request, options);
            chat.call(new Prompt(List.of(new SystemMessage(request.system()), new UserMessage(request.user())), options));
            server.verify();
            String line = logs.messages();
            var json = JsonMapper.builder().build();
            var replay = json.readTree(line.substring(line.indexOf("body=") + 5));
            assertThat(replay).isEqualTo(json.readTree(wire.get()));
            assertThat(replay.get("messages").get(0).get("content").asString()).isEqualTo(request.system());
            assertThat(replay.get("messages").get(1).get("content").asString()).isEqualTo(request.user());
            assertThat(replay.has("format")).isEqualTo(structured);
            assertThat(line).contains("request (full content)").doesNotContain("REDACTED", "TEST_ONLY_MODEL_RESPONSE");
        }
    }
}
