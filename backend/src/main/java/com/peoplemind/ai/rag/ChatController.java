package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.ModelRouter;
import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.error.TraceIds;
import com.peoplemind.ai.common.security.CurrentUser;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code POST /api/v1/chat} as Server-Sent Events. Validation and policy denials are returned as normal
 * JSON errors before the stream starts; afterwards every event carries a monotonically increasing id, a heartbeat
 * comment is sent every 15 seconds and proxy buffering is disabled.
 */
@RestController
@RequestMapping("/api/v1")
public class ChatController {

    static final long HEARTBEAT_SECONDS = 15;

    private final ChatService chat;
    private final TraceIds traceIds;
    private final long timeoutMs;
    // the current observation (trace) follows the task onto the virtual thread, so the model / retrieval spans of
    // this request stay in its trace; only registered context (observation, MDC) is copied
    private final ExecutorService workers = io.micrometer.context.ContextExecutorService.wrap(
            Executors.newVirtualThreadPerTaskExecutor(),
            () -> io.micrometer.context.ContextSnapshotFactory.builder().build().captureAll());
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("sse-heartbeat").daemon(true).factory());

    public ChatController(ChatService chat, TraceIds traceIds, PeopleMindProperties props) {
        this.chat = chat;
        this.traceIds = traceIds;
        // Intent classification, optional query rewrite, answer + one repair, plus retrieval headroom.
        this.timeoutMs = (4L * props.ai().localTimeoutSeconds() + 60) * 1000;
    }

    public record ChatBody(UUID conversationId, String message, String modelPreference) {
    }

    @PostMapping(path = "/chat", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<SseEmitter> chat(@AuthenticationPrincipal CurrentUser user, @RequestBody ChatBody body) {
        String traceId = traceIds.current();
        ChatService.Prepared prepared = chat.prepare(user, new ChatService.ChatRequest(
                body == null ? null : body.conversationId(), body == null ? null : body.message(),
                preference(body == null ? null : body.modelPreference())), traceId);
        SseEmitter emitter = new SseEmitter(timeoutMs);
        EmitterSink sink = new EmitterSink(emitter);
        ScheduledFuture<?> heartbeat = heartbeats.scheduleAtFixedRate(sink::heartbeat, HEARTBEAT_SECONDS,
                HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        emitter.onTimeout(sink::close);
        emitter.onError(t -> sink.close());
        try {
            workers.execute(() -> {
                try {
                    chat.run(prepared, sink);
                } finally {
                    heartbeat.cancel(false);
                    sink.complete();
                }
            });
        } catch (RejectedExecutionException e) {
            heartbeat.cancel(false);
            chat.abandon(prepared);
            throw e;
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    static ModelRouter.Preference preference(String value) {
        if (value == null || value.isBlank()) {
            return ModelRouter.Preference.AUTO;
        }
        try {
            return ModelRouter.Preference.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_MODEL_PREFERENCE", "modelPreference must be AUTO, LOCAL or CLOUD");
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
        heartbeats.shutdownNow();
    }

    /** Serialises all writes to one emitter and numbers events. A disconnected client stops further sends. */
    static final class EmitterSink implements ChatSink {

        private final SseEmitter emitter;
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicBoolean closed = new AtomicBoolean();

        EmitterSink(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override
        public synchronized void send(String event, Object payload) {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().id(Long.toString(sequence.incrementAndGet())).name(event)
                        .data(payload, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException e) {
                closed.set(true);
            }
        }

        synchronized void heartbeat() {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException e) {
                closed.set(true);
            }
        }

        void close() {
            closed.set(true);
        }

        synchronized void complete() {
            if (closed.compareAndSet(false, true)) {
                try {
                    emitter.complete();
                } catch (IllegalStateException ignored) {
                    // already completed by a timeout or client disconnect
                }
            }
        }
    }
}
