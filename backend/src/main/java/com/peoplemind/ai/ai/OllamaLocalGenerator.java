package com.peoplemind.ai.ai;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.common.config.RagProperties;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Ollama {@code qwen3:4b} through Spring AI. Thinking is disabled and the answer is constrained by a JSON schema
 * (spike: the API with think=false emits no hidden reasoning tokens). Concurrency is limited by
 * AI_MAX_CONCURRENCY and every call is bounded by LOCAL_MODEL_TIMEOUT_SECONDS.
 */
@Component
public class OllamaLocalGenerator implements LocalGenerator {

    private static final Logger log = LoggerFactory.getLogger(OllamaLocalGenerator.class);
    private static final Duration HEALTH_TTL = Duration.ofSeconds(15);

    private final OllamaChatModel chatModel;
    private final OllamaRequestLogger requestLogger;
    private final String model;
    private final int numCtx;
    private final Duration timeout;
    private final Semaphore permits;
    private final RestClient health;
    private final Clock clock;
    // the current observation (trace) follows the task onto the virtual thread, so the model / retrieval spans of
    // this request stay in its trace; only registered context (observation, MDC) is copied
    private final ExecutorService executor = io.micrometer.context.ContextExecutorService.wrap(
            Executors.newVirtualThreadPerTaskExecutor(),
            () -> io.micrometer.context.ContextSnapshotFactory.builder().build().captureAll());
    private volatile Instant healthCheckedAt = Instant.EPOCH;
    private volatile boolean healthy;

    public OllamaLocalGenerator(OllamaChatModel chatModel, OllamaRequestLogger requestLogger,
            PeopleMindProperties props, RagProperties rag, Clock clock,
            @Value("${spring.ai.ollama.base-url}") String baseUrl,
            @Value("${spring.ai.ollama.chat.model}") String model,
            @Value("${spring.ai.ollama.chat.num-ctx:8192}") int numCtx) {
        this.chatModel = chatModel;
        this.requestLogger = requestLogger;
        this.model = model;
        this.numCtx = numCtx;
        this.timeout = Duration.ofSeconds(props.ai().localTimeoutSeconds());
        this.permits = new Semaphore(Math.max(1, rag.maxConcurrency()), true);
        this.clock = clock;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.health = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public ModelRouter.Provider provider() {
        return ModelRouter.Provider.LOCAL;
    }

    @Override
    public String modelId() {
        return model;
    }

    @Override
    public boolean available() {
        Instant now = clock.instant();
        if (Duration.between(healthCheckedAt, now).compareTo(HEALTH_TTL) < 0) {
            return healthy;
        }
        boolean ok;
        try {
            ok = health.get().uri("/api/version").retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RuntimeException e) {
            ok = false;
        }
        healthy = ok;
        healthCheckedAt = now;
        return ok;
    }

    @Override
    public Generation generate(GenerationRequest request) {
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            if (!permits.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new ModelUnavailableException("AI_CAPACITY_EXCEEDED", "The local model is busy; please retry later");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The request was interrupted", e);
        }
        Future<ChatResponse> future = null;
        try {
            var builder = OllamaChatOptions.builder().model(model).temperature(0.1).numCtx(numCtx)
                    .numPredict(request.maxOutputTokens())
//                    .thinkMedium();
                    .disableThinking();
            if (request.jsonSchema() != null) {
                builder.outputSchema(request.jsonSchema());
            }
            OllamaChatOptions options = builder.build();
            Prompt prompt = new Prompt(List.of(new SystemMessage(request.system()), new UserMessage(request.user())),
                    options);
            requestLogger.logRequest(request, options);
            future = executor.submit(() -> chatModel.call(prompt));
            long remaining = Math.max(1, deadline - System.nanoTime());
            ChatResponse response = future.get(remaining, TimeUnit.NANOSECONDS);
            var usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            String text = response.getResult() == null ? "" : response.getResult().getOutput().getText();
            return new Generation(text == null ? "" : text, usage == null ? null : usage.getPromptTokens(),
                    usage == null ? null : usage.getCompletionTokens());
        } catch (TimeoutException e) {
            future.cancel(true);   // frees the HTTP call; the permit is released below
            throw new ModelUnavailableException("MODEL_TIMEOUT", "The local model did not answer in time", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The request was interrupted", e);
        } catch (ExecutionException e) {
            // only the exception type is logged; the message may echo request content
            log.warn("local model call failed: {}", e.getCause() == null ? "unknown" : e.getCause().getClass().getName());
            healthy = false;
            healthCheckedAt = clock.instant();
            throw new ModelUnavailableException("MODEL_UNAVAILABLE", "The local model is currently unavailable", e);
        } finally {
            permits.release();
        }
    }
}
