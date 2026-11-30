package com.peoplemind.ai.outbox;

import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.observability.AiMetrics;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional outbox worker (ADR-008): polls {@code outbox_events} and delivers each event to
 * the n8n webhook of its workflow (WF-01 for LEAVE_SUBMITTED, WF-02 for every other business event) with the
 * webhook header credential. Delivery is at least once: a row is claimed with {@code FOR UPDATE SKIP LOCKED} and a
 * lease, the attempt is counted at claim time, and a crash mid-call leaves an expired IN_FLIGHT row that is claimed
 * again. Failures back off 5 / 15 / 60 / 300 s; after the 5th attempt the event is DEAD_LETTER and only an
 * Administrator can redeliver it ({@link OutboxAdminService}). n8n answers only after its Notification API call
 * succeeded (webhook responseMode lastNode), so a failed workflow run is retried; duplicates are harmless because
 * notifications are unique per (tenant, recipient, event).
 *
 * <p>The webhook body contains identifiers only (outbox-event.schema.json): never names, dates, reasons or text.
 */
@Component
public class OutboxDispatcher {

    static final int MAX_ATTEMPTS = 5;
    /** Delay before attempt 2, 3, 4 and 5. */
    static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(5), Duration.ofSeconds(15),
            Duration.ofSeconds(60), Duration.ofSeconds(300));
    static final String LEAVE_SUBMITTED_PATH = "/webhook/pm-leave-submitted";
    static final String BUSINESS_EVENT_PATH = "/webhook/pm-business-event";
    static final String SECRET_HEADER = "X-PeopleMind-Webhook-Secret";

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    record Claimed(UUID id, UUID tenantId, String eventType, String aggregateType, UUID aggregateId, String payload,
            int attemptCount, OffsetDateTime createdAt, String traceParent) {
    }

    /** Outcome of one delivery attempt (exposed for tests and the live check). */
    public record Outcome(UUID eventId, String status, String errorCode) {
    }

    private final JdbcClient jdbc;
    private final ContractSchemas schemas;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http;
    private final boolean enabled;
    private final String baseUrl;
    private final String webhookSecret;
    private final int batchSize;
    private final Duration requestTimeout;
    private final int leaseSeconds;
    private final AtomicBoolean warnedNoSecret = new AtomicBoolean();
    private final AiMetrics metrics;
    private final ObjectProvider<Tracer> tracer;
    private final ObjectProvider<Propagator> propagator;

    public OutboxDispatcher(JdbcClient jdbc, ContractSchemas schemas, AiMetrics metrics, ObjectProvider<Tracer> tracer,
            ObjectProvider<Propagator> propagator,
            @Value("${peoplemind.outbox.enabled:true}") boolean enabled,
            @Value("${peoplemind.outbox.n8n-base-url:http://n8n:5678}") String baseUrl,
            @Value("${peoplemind.outbox.webhook-secret:}") String webhookSecret,
            @Value("${peoplemind.outbox.batch-size:20}") int batchSize,
            @Value("${peoplemind.outbox.request-timeout-ms:20000}") long requestTimeoutMs,
            @Value("${peoplemind.outbox.lease-seconds:120}") int leaseSeconds) {
        this.jdbc = jdbc;
        this.schemas = schemas;
        this.metrics = metrics;
        this.tracer = tracer;
        this.propagator = propagator;
        this.enabled = enabled;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.webhookSecret = webhookSecret == null ? "" : webhookSecret.trim();
        this.batchSize = Math.max(1, Math.min(batchSize, 100));
        this.requestTimeout = Duration.ofMillis(Math.max(1000, requestTimeoutMs));
        // the lease must outlive the webhook call, otherwise a slow call would be claimed twice
        this.leaseSeconds = (int) Math.max(leaseSeconds, this.requestTimeout.toSeconds() * 2 + 10);
        // HTTP/1.1 explicitly: the JDK default (HTTP/2) sends an h2c "Upgrade" on plain http, which the n8n webhook
        // server never answers for a POST with a body - every call timed out in the live check
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        if (this.webhookSecret.length() > 0 && this.webhookSecret.length() < 32) {
            throw new IllegalStateException("N8N_WEBHOOK_SECRET must be at least 32 characters");
        }
    }

    @Scheduled(initialDelayString = "${peoplemind.outbox.initial-delay-ms:10000}",
            fixedDelayString = "${peoplemind.outbox.poll-ms:3000}")
    void poll() {
        if (!enabled) {
            return;
        }
        try {
            dispatchOnce();
        } catch (RuntimeException e) {
            // the database may be briefly unavailable; the rows stay claimable and are retried on the next poll
            log.warn("outbox dispatch round failed: {}", e.getClass().getSimpleName());
        }
    }

    /** One polling round: dead-letters exhausted stale leases, claims a batch and delivers it. */
    public List<Outcome> dispatchOnce() {
        if (webhookSecret.isEmpty()) {
            // fail closed: without the webhook credential nothing is sent and every event stays PENDING
            if (warnedNoSecret.compareAndSet(false, true)) {
                log.warn("outbox dispatcher has no N8N_WEBHOOK_SECRET; events stay pending");
            }
            return List.of();
        }
        deadLetterExhaustedLeases();
        List<Outcome> outcomes = new ArrayList<>();
        for (Claimed c : claim()) {
            // one lease covers the whole batch; rows late in a batch behind slow calls would outlive it and could be
            // claimed again by another instance, so each row's lease is renewed just before its call
            if (!renewLease(c)) {
                outcomes.add(new Outcome(c.id(), "SKIPPED", "LEASE_LOST"));
                continue;
            }
            outcomes.add(deliver(c));
        }
        return outcomes;
    }

    /** A row whose last allowed attempt crashed mid-call (lease expired, attempts used up) is dead-lettered. */
    int deadLetterExhaustedLeases() {
        return jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'DEAD_LETTER', last_error_code = 'LEASE_EXPIRED'
                 WHERE delivery_status = 'IN_FLIGHT' AND attempt_count >= :max AND next_attempt_at <= now()
                """).param("max", MAX_ATTEMPTS).update();
    }

    /** Extends this claim's lease; false if the row was meanwhile re-claimed or settled (then it is not sent). */
    boolean renewLease(Claimed c) {
        return jdbc.sql("""
                UPDATE outbox_events SET next_attempt_at = now() + make_interval(secs => :lease)
                 WHERE id = :id AND delivery_status = 'IN_FLIGHT' AND attempt_count = :a
                """).param("lease", leaseSeconds).param("id", c.id()).param("a", c.attemptCount()).update() == 1;
    }

    List<Claimed> claim() {
        return jdbc.sql("""
                UPDATE outbox_events o
                   SET delivery_status = 'IN_FLIGHT', attempt_count = o.attempt_count + 1,
                       next_attempt_at = now() + make_interval(secs => :lease)
                 WHERE o.id IN (SELECT id FROM outbox_events
                                 WHERE delivery_status IN ('PENDING', 'FAILED', 'IN_FLIGHT')
                                   AND next_attempt_at <= now() AND attempt_count < :max
                                 ORDER BY next_attempt_at, created_at
                                 LIMIT :n FOR UPDATE SKIP LOCKED)
                RETURNING o.id, o.tenant_id, o.event_type, o.aggregate_type, o.aggregate_id, o.payload::text AS payload,
                          o.attempt_count, o.created_at, o.trace_parent
                """).param("lease", leaseSeconds).param("max", MAX_ATTEMPTS).param("n", batchSize)
                .query((rs, n) -> new Claimed(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        rs.getString("event_type"), rs.getString("aggregate_type"),
                        rs.getObject("aggregate_id", UUID.class), rs.getString("payload"), rs.getInt("attempt_count"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("trace_parent")))
                .list();
    }

    Outcome deliver(Claimed c) {
        long started = System.nanoTime();
        Span span = deliverySpan(c);
        try (Tracer.SpanInScope ignored = span == null ? null : tracer.getObject().withSpan(span)) {
            log.info("operation=workflow.deliver status=STARTED event_id={} event_type={} attempt={}",
                    c.id(), c.eventType(), c.attemptCount());
            try {
                Outcome outcome = deliverAttempt(c, span);
                log.info("operation=workflow.deliver status={} event_id={} event_type={} attempt={} duration_ms={} error_code={}",
                        outcome.status(), c.id(), c.eventType(), c.attemptCount(),
                        (System.nanoTime() - started) / 1_000_000, outcome.errorCode());
                if (span != null && outcome.errorCode() != null) {
                    span.tag("error_code", outcome.errorCode());
                }
                return outcome;
            } catch (RuntimeException e) {
                log.warn("operation=workflow.deliver status=FAILED event_id={} duration_ms={} error_type={}",
                        c.id(), (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
                throw e;
            }
        } finally {
            if (span != null) {
                span.end();
            }
        }
    }

    private Outcome deliverAttempt(Claimed c, Span span) {
        JsonNode stored = json.readTree(c.payload());
        List<String> recipients = recipients(stored);
        if (recipients.isEmpty()) {
            // nobody to notify (e.g. a manager-less request): nothing to send, the event is settled
            return markDelivered(c, "NO_RECIPIENTS") ? new Outcome(c.id(), "DELIVERED", "NO_RECIPIENTS") : leaseLost(c);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        // advisory only: n8n forwards just {tenantId, eventId, eventType, audience} and the backend notifies the full
        // stored list (re-checked there); the schema caps the wire list at 50
        payload.put("recipientUserIds", recipients.size() > 50 ? recipients.subList(0, 50) : recipients);
        JsonNode version = stored.path("resourceVersion");
        if (version.isIntegralNumber()) {
            payload.put("resourceVersion", version.asLong());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", c.id().toString());
        body.put("eventType", c.eventType());
        body.put("tenantId", c.tenantId().toString());
        body.put("aggregateType", c.aggregateType());
        body.put("aggregateId", c.aggregateId().toString());
        body.put("occurredAt", c.createdAt().withOffsetSameInstant(ZoneOffset.UTC).toString());
        body.put("schemaVersion", 1);
        body.put("payload", payload);
        JsonNode node = json.valueToTree(body);
        List<String> violations = schemas.validateOutboxEvent(node);
        if (!violations.isEmpty()) {
            // a server-side contract bug: never send it, never retry it blindly
            if (!markDeadLetter(c, "INVALID_EVENT")) {
                return leaseLost(c);
            }
            metrics.workflowDeliveryFailure(c.eventType(), "DEAD_LETTER", "INVALID_EVENT");
            log.warn("operation=workflow.deliver status=REJECTED event_id={} error_code=INVALID_EVENT violation_count={}",
                    c.id(), violations.size());
            return new Outcome(c.id(), "DEAD_LETTER", "INVALID_EVENT");
        }
        String path = "LEAVE_SUBMITTED".equals(c.eventType()) ? LEAVE_SUBMITTED_PATH : BUSINESS_EVENT_PATH;
        String error = null;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header(SECRET_HEADER, webhookSecret)
                    .header("X-PeopleMind-Event-Id", c.id().toString());
            Propagator p = span == null ? null : propagator.getIfAvailable();
            if (p != null) {
                // W3C traceparent: n8n forwards it on its Notification API callback, so the callback joins the trace
                p.inject(span.context(), builder, (b, key, value) -> b.header(key, value));
            }
            HttpRequest request = builder
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(node), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (span != null) {
                span.tag("http.response.status_code", String.valueOf(response.statusCode()));
            }
            if (response.statusCode() / 100 == 2) {
                if (!markDelivered(c, null)) {
                    return leaseLost(c);
                }
                log.info("outbox event {} ({}) delivered on attempt {}", c.id(), c.eventType(), c.attemptCount());
                return new Outcome(c.id(), "DELIVERED", null);
            }
            error = "N8N_HTTP_" + response.statusCode();
        } catch (HttpTimeoutException e) {
            error = "N8N_TIMEOUT";
        } catch (IOException e) {
            error = "N8N_UNAVAILABLE";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "INTERRUPTED";
        }
        return fail(c, error);
    }

    /**
     * A client span for one delivery attempt (including validation / no-recipient settlement), child of the
     * request that wrote the outbox row (V016 trace_parent), or a new root when the row has none.
     * Only the event type and attempt are attached - never the payload.
     */
    private Span deliverySpan(Claimed c) {
        Tracer t = tracer == null ? null : tracer.getIfAvailable();
        if (t == null) {
            return null;
        }
        Span.Builder b = t.spanBuilder().name("outbox.deliver " + c.eventType()).kind(Span.Kind.CLIENT)
                .tag("event_type", c.eventType()).tag("attempt", String.valueOf(c.attemptCount()));
        TraceContext parent = parent(t, c.traceParent());
        if (parent != null) {
            b.setParent(parent);
        } else {
            b.setNoParent();
        }
        return b.start();
    }

    static TraceContext parent(Tracer t, String traceParent) {
        if (traceParent == null || !traceParent.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) {
            return null;
        }
        String[] parts = traceParent.split("-");
        return t.traceContextBuilder().traceId(parts[1]).spanId(parts[2]).sampled(!"00".equals(parts[3])).build();
    }

    private Outcome fail(Claimed c, String error) {
        if (c.attemptCount() >= MAX_ATTEMPTS) {
            if (!markDeadLetter(c, error)) {
                return leaseLost(c);
            }
            metrics.workflowDeliveryFailure(c.eventType(), "DEAD_LETTER", error);
            log.warn("outbox event {} ({}) dead-lettered after {} attempts: {}", c.id(), c.eventType(),
                    c.attemptCount(), error);
            return new Outcome(c.id(), "DEAD_LETTER", error);
        }
        Duration delay = BACKOFF.get(Math.min(c.attemptCount(), BACKOFF.size()) - 1);
        int updated = jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'FAILED', last_error_code = :e,
                       next_attempt_at = now() + make_interval(secs => :d)
                 WHERE id = :id AND delivery_status = 'IN_FLIGHT' AND attempt_count = :a
                """).param("e", error).param("d", delay.toSeconds()).param("id", c.id()).param("a", c.attemptCount())
                .update();
        if (updated != 1) {
            return leaseLost(c);
        }
        metrics.workflowDeliveryFailure(c.eventType(), "FAILED", error);
        log.info("outbox event {} ({}) attempt {} failed: {}; retry in {}s", c.id(), c.eventType(), c.attemptCount(),
                error, delay.toSeconds());
        return new Outcome(c.id(), "FAILED", error);
    }

    /** The row was re-claimed by a newer attempt: this stale holder's result is discarded. */
    private Outcome leaseLost(Claimed c) {
        log.warn("outbox event {} ({}) attempt {} lost its lease; result discarded", c.id(), c.eventType(),
                c.attemptCount());
        return new Outcome(c.id(), "SKIPPED", "LEASE_LOST");
    }

    private boolean markDelivered(Claimed c, String note) {
        return jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'DELIVERED', delivered_at = now(), last_error_code = :e
                 WHERE id = :id AND delivery_status = 'IN_FLIGHT' AND attempt_count = :a
                """).param("e", note).param("id", c.id()).param("a", c.attemptCount()).update() == 1;
    }

    private boolean markDeadLetter(Claimed c, String error) {
        return jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'DEAD_LETTER', last_error_code = :e
                 WHERE id = :id AND delivery_status = 'IN_FLIGHT' AND attempt_count = :a
                """).param("e", error).param("id", c.id()).param("a", c.attemptCount()).update() == 1;
    }

    /** {@code recipientUserIds} or the older single {@code recipientUserId}; invalid ids are dropped. */
    static List<String> recipients(JsonNode payload) {
        Set<String> ids = new LinkedHashSet<>();
        JsonNode many = payload.path("recipientUserIds");
        if (many.isArray()) {
            many.forEach(n -> addUuid(ids, n.asString(null)));
        }
        addUuid(ids, payload.path("recipientUserId").asString(null));
        return new ArrayList<>(ids);
    }

    private static void addUuid(Set<String> ids, String value) {
        if (value == null) {
            return;
        }
        try {
            ids.add(UUID.fromString(value).toString());
        } catch (IllegalArgumentException e) {
            // not an id: ignored (never forwarded)
        }
    }
}
