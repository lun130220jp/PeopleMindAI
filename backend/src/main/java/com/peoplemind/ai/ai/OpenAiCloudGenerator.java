package com.peoplemind.ai.ai;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Optional OpenAI model. Disabled unless CLOUD_ENABLED=true and OPENAI_API_KEY is set. The router only
 * calls it for PUBLIC data. Without a key in this environment the cloud path is not exercised end-to-end
 * (recorded in docs/known-limitations.md).
 */
@Component
public class OpenAiCloudGenerator implements CloudGenerator {

    private final boolean configured;
    private final String model;
    private final String apiKey;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile OpenAiChatModel chatModel;

    public OpenAiCloudGenerator(PeopleMindProperties props,
            @Value("${spring.ai.openai.api-key:not-configured}") String apiKey,
            @Value("${spring.ai.openai.chat.model:gpt-4.1-mini}") String model) {
        boolean keyPresent = apiKey != null && !apiKey.isBlank() && !"not-configured".equals(apiKey);
        this.configured = props.ai().cloudEnabled() && keyPresent;
        this.apiKey = keyPresent ? apiKey : null;
        this.model = model;
        this.timeout = Duration.ofSeconds(Math.max(1, props.ai().cloudTimeoutSeconds()));
    }

    @Override
    public boolean configured() {
        return configured;
    }

    @Override
    public ModelRouter.Provider provider() {
        return ModelRouter.Provider.CLOUD;
    }

    @Override
    public String modelId() {
        return model;
    }

    @Override
    public boolean available() {
        return configured;
    }

    @Override
    public Generation generate(GenerationRequest request) {
        if (!configured) {
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The cloud model is not configured");
        }
        OpenAiChatOptions options = OpenAiChatOptions.builder().model(model).apiKey(apiKey).temperature(0.1)
                .maxTokens(request.maxOutputTokens()).build();
        if (chatModel == null) {
            chatModel = OpenAiChatModel.builder().options(options).build();
        }
        Prompt prompt = new Prompt(List.of(new SystemMessage(request.system()), new UserMessage(request.user())), options);
        try {
            ChatResponse response = executor.submit(() -> chatModel.call(prompt)).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            var usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            String text = response.getResult() == null ? "" : response.getResult().getOutput().getText();
            return new Generation(text == null ? "" : text, usage == null ? null : usage.getPromptTokens(),
                    usage == null ? null : usage.getCompletionTokens());
        } catch (TimeoutException e) {
            throw new ModelUnavailableException("MODEL_TIMEOUT", "The cloud model did not answer in time", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The request was interrupted", e);
        } catch (ExecutionException e) {
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The cloud model is currently unavailable", e);
        }
    }
}
