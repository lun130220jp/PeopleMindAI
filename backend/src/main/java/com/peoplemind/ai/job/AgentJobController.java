package com.peoplemind.ai.job;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.error.TraceIds;
import com.peoplemind.ai.common.security.CurrentUser;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code /api/v1/agent-jobs}. The event stream replays the owner's events after {@code Last-Event-ID}
 * and then follows new ones until the job is terminal; a heartbeat comment is sent every 15 s.
 */
@RestController
@RequestMapping("/api/v1/agent-jobs")
public class AgentJobController {

    private final AgentJobService service;
    private final AgentEventService events;
    private final AgentProperties props;
    private final TraceIds traceIds;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, AtomicInteger> openStreams = new ConcurrentHashMap<>();

    public AgentJobController(AgentJobService service, AgentEventService events, AgentProperties props,
            TraceIds traceIds) {
        this.service = service;
        this.events = events;
        this.props = props;
        this.traceIds = traceIds;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@AuthenticationPrincipal CurrentUser user,
            @RequestBody(required = false) AgentJobService.CreateRequest body,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        UUID key = null;
        if (idempotencyKey != null) {
            try {
                key = UUID.fromString(idempotencyKey);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be a UUID");
            }
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.create(user, body, key, traceIds.current()));
    }

    @GetMapping
    public com.peoplemind.ai.common.web.PageResponse<AgentJobService.JobView> list(
            @AuthenticationPrincipal CurrentUser user,
            @RequestParam(name = "status", required = false) java.util.List<String> status,
            @RequestParam(required = false) UUID conversationId,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.list(user, status, com.peoplemind.ai.common.web.PageResponse.clampPage(page),
                com.peoplemind.ai.common.web.PageResponse.clampSize(size), conversationId);
    }

    @GetMapping("/{id}")
    public AgentJobService.JobView get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return service.get(user, id);
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return service.cancel(user, id);
    }

    @GetMapping(path = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        long after = parseLastEventId(lastEventId);
        service.statusForOwner(user, id);
        AtomicInteger open = openStreams.computeIfAbsent(user.userId(), k -> new AtomicInteger());
        if (open.incrementAndGet() > props.maxStreamsPerUser()) {
            open.decrementAndGet();
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_STREAMS", "Too many open event streams");
        }
        SseEmitter emitter = new SseEmitter(props.sseTimeoutSeconds() * 1000L);
        AtomicBoolean closed = new AtomicBoolean();
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(t -> closed.set(true));
        emitter.onCompletion(() -> closed.set(true));
        try {
            streams.execute(() -> {
                try {
                    follow(user, id, after, emitter, closed);
                } finally {
                    open.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            open.decrementAndGet();
            throw e;
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Accel-Buffering", "no").body(emitter);
    }

    static long parseLastEventId(String header) {
        if (header == null || header.isBlank()) {
            return 0;
        }
        try {
            long v = Long.parseLong(header.strip());
            if (v < 0) {
                throw new NumberFormatException();
            }
            return v;
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("INVALID_LAST_EVENT_ID", "Last-Event-ID must be a non-negative integer");
        }
    }

    /** Empty polls a terminal / waiting stream waits for its announcing event (about 5 s at the default poll). */
    static final int SETTLE_ROUNDS = 5;

    private void follow(CurrentUser user, UUID id, long after, SseEmitter emitter, AtomicBoolean closed) {
        long last = after;
        // type of the newest event this client has seen: a stream only ends on the event that announces the state
        String lastType = after > 0 ? events.after(user.tenantId(), id, after - 1, 1).stream()
                .filter(e -> e.sequence() == after).map(AgentEventService.StoredEvent::type).findFirst().orElse(null)
                : null;
        int settleRounds = 0;
        long lastWrite = System.nanoTime();
        long heartbeatNanos = props.sseHeartbeatSeconds() * 1_000_000_000L;
        try {
            while (!closed.get()) {
                // re-checks ownership each round: the stream ends if the job is no longer visible to the user
                JobStatus status = service.statusForOwner(user, id);
                List<AgentEventService.StoredEvent> batch = events.after(user.tenantId(), id, last, 100);
                for (AgentEventService.StoredEvent e : batch) {
                    emitter.send(SseEmitter.event().id(Long.toString(e.sequence())).name(e.type())
                            .data(e.data(), MediaType.APPLICATION_JSON));
                    last = e.sequence();
                    lastType = e.type();
                    lastWrite = System.nanoTime();
                }
                // a HITL pause can last days: the stream ends after approval_required; the client reconnects with
                // Last-Event-ID once it has confirmed (ADR-017). The status commits before its announcing event, and
                // a failed leave job may still be revived by the reconciliation, so a terminal or
                // waiting status without that event is given a few polls to settle before the stream closes.
                if (batch.isEmpty() && (status.terminal() || status.waiting())) {
                    boolean announced = status.terminal() ? "completed".equals(lastType)
                            : "approval_required".equals(lastType);
                    if (announced || ++settleRounds > SETTLE_ROUNDS) {
                        break;
                    }
                } else {
                    settleRounds = 0;
                }
                if (System.nanoTime() - lastWrite >= heartbeatNanos) {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                    lastWrite = System.nanoTime();
                }
                if (batch.size() < 100) {
                    Thread.sleep(props.ssePollMillis());
                }
            }
            emitter.complete();
        } catch (IOException | IllegalStateException e) {
            closed.set(true);
        } catch (ApiException e) {
            emitter.complete();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException e) {
            emitter.completeWithError(e);
        }
    }

    @PreDestroy
    void shutdown() {
        streams.shutdownNow();
    }
}
