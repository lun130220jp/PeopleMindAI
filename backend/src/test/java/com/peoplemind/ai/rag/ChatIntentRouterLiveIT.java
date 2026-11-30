package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;

/** Real local inference of the production router prompt/schema; no job, report or business write is created. */
@Tag("live-ai")
@EnabledIfEnvironmentVariable(named = "OLLAMA_BASE_URL", matches = "http.*")
class ChatIntentRouterLiveIT {
    @ParameterizedTest
    @Timeout(120)
    @CsvSource(delimiter = '|', value = {
            "generate 2026-12 hr report|REPORT_GENERATION",
            "幫我生成 2026 年 10 月 HR 月報|REPORT_GENERATION",
            "查詢報告 88b846ea-282a-44f1-a71f-65fb129278cd 狀態|REPORT_STATUS",
            "apply a annual leave from 2026-12-3 to 2026-12-6|LEAVE_APPLICATION",
            "how many annual leave i have?|LEAVE_BALANCE",
            "How are HR report metrics calculated?|KNOWLEDGE_QA"
    })
    void realModelDistinguishesReportsLeaveAndKnowledge(String message, ChatIntentRouter.Intent expected) {
        var options = OllamaChatOptions.builder().model(System.getenv().getOrDefault("LOCAL_CHAT_MODEL", "qwen3:4b"))
                .temperature(0.1).numCtx(8192).numPredict(256).disableThinking().outputSchema(ChatIntentRouter.SCHEMA).build();
        var api = OllamaApi.builder().baseUrl(System.getenv("OLLAMA_BASE_URL")).build();
        var model = OllamaChatModel.builder().ollamaApi(api).options(options).build();
        var prompt = new Prompt(List.of(new SystemMessage(ChatIntentRouter.SYSTEM),
                new UserMessage("Trusted context: {\"resolvedYear\":2026,\"previousBalanceYear\":null,\"needsContext\":false,\"unsupportedLeaveType\":false}"
                        + "\n<request>\n" + PromptBuilder.escape(message) + "\n</request>")), options);
        String output = model.call(prompt).getResult().getOutput().getText();
        assertThat(ChatIntentRouter.parse(output)).isEqualTo(expected);
    }
}
