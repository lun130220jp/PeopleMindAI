package com.peoplemind.ai.spike;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

/**
 * spike 2: Spring AI -> OpenAI. Only runs when OPENAI_API_KEY is present; without a key the
 * result is recorded as "pending verification", never as passed.
 * Sends only a synthetic, non-confidential prompt.
 */
@Tag("live-ai")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = "sk-.+")
class OpenAiSpikeLiveIT {

    @Test
    void cloudChatCallSucceeds() {
        var options = OpenAiChatOptions.builder()
                .model(System.getenv().getOrDefault("CLOUD_CHAT_MODEL", "gpt-4.1-mini"))
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .temperature(0.1).build();
        var model = OpenAiChatModel.builder().options(options).build();
        String text = model.call(new Prompt("Reply with the single word: pong", options)).getResult().getOutput().getText();
        System.out.println("SPIKE openai output=" + text);
        assertThat(text.toLowerCase()).contains("pong");
    }
}
