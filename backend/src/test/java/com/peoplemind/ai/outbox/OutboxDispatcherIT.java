package com.peoplemind.ai.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.FakeN8n;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Claim / lease semantics of the outbox dispatcher against the real database and the TEST-ONLY FakeN8n webhook
 * (review -2 /): concurrent dispatchers send each event once, a stale claim is not renewed (so
 * dispatchOnce never sends it) and cannot settle (fenced by attempt_count), and a crashed final attempt is
 * dead-lettered.
 */
class OutboxDispatcherIT extends AbstractIntegrationTest {

    @Test
    void deliveryLogsItsCommittedOutcomeWithoutStoredPayload() {
        UUID id = outbox.publish(apex(), "LEAVE_SUBMITTED", "LEAVE_REQUEST", UUID.randomUUID(),
                Map.of("recipientUserIds", List.of(), "privateText", "PRIVATE_OUTBOX_PAYLOAD"));
        List<OutboxDispatcher.Claimed> rows = dispatcher.claim();
        release(rows, id);
        OutboxDispatcher.Claimed row = rows.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
        try (var logs = new com.peoplemind.ai.support.LogCapture(OutboxDispatcher.class)) {
            var outcome = dispatcher.deliver(row);
            assertThat(outcome.status()).isEqualTo("DELIVERED");
            assertThat(status(id)).isEqualTo("DELIVERED");
            assertThat(logs.messages()).contains("operation=workflow.deliver", "status=STARTED", "status=DELIVERED",
                    "NO_RECIPIENTS", "duration_ms=").doesNotContain("PRIVATE_OUTBOX_PAYLOAD", "privateText");
        }
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    OutboxService outbox;
    @Autowired
    OutboxDispatcher dispatcher;

    UUID apex() {
        return jdbc.sql("SELECT id FROM tenants WHERE code = 'apex'").query(UUID.class).single();
    }

    UUID john() {
        return jdbc.sql("SELECT u.id FROM users u JOIN tenants t ON t.id = u.tenant_id WHERE t.code = 'apex' AND u.username = 'john'")
                .query(UUID.class).single();
    }

    String status(UUID id) {
        return jdbc.sql("SELECT delivery_status FROM outbox_events WHERE id = :id").param("id", id).query(String.class)
                .single();
    }

    UUID publish() {
        UUID resource = UUID.randomUUID();
        return outbox.publish(apex(), "LEAVE_SUBMITTED", "LEAVE_REQUEST", resource,
                Map.of("recipientUserIds", List.of(john().toString())));
    }

    /** Rows of other tests claimed by a direct claim() call are made claimable again at once (their attempt count
     * stays bumped by one; harmless for the remaining tests). */
    void release(List<OutboxDispatcher.Claimed> claimed, UUID keep) {
        for (OutboxDispatcher.Claimed c : claimed) {
            if (!c.id().equals(keep)) {
                jdbc.sql("UPDATE outbox_events SET next_attempt_at = now() WHERE id = :id AND delivery_status = 'IN_FLIGHT'")
                        .param("id", c.id()).update();
            }
        }
    }

    @Test
    void concurrentDispatchersSendEachEventOnce() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ids.add(publish());
        }
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<Void>> rounds = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                rounds.add(() -> {
                    for (int i = 0; i < 20 && ids.stream().anyMatch(id -> !"DELIVERED".equals(status(id))); i++) {
                        dispatcher.dispatchOnce();
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(rounds)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        for (UUID id : ids) {
            assertThat(status(id)).isEqualTo("DELIVERED");
            assertThat(FakeN8n.receivedFor(id.toString())).as(id.toString()).hasSize(1);
            assertThat(jdbc.sql("SELECT attempt_count FROM outbox_events WHERE id = :id").param("id", id)
                    .query(Integer.class).single()).isEqualTo(1);
        }
    }

    @Test
    void staleClaimIsNotRenewedAndCannotSettle() {
        UUID id = publish();
        List<OutboxDispatcher.Claimed> claimed = dispatcher.claim();
        release(claimed, id);
        OutboxDispatcher.Claimed mine = claimed.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
        // another instance re-claims the row after the lease ran out: attempt 2 belongs to it now
        jdbc.sql("UPDATE outbox_events SET attempt_count = attempt_count + 1 WHERE id = :id").param("id", id).update();
        assertThat(dispatcher.renewLease(mine)).isFalse();
        // even if the stale holder had already called n8n, its result must not overwrite the newer claim
        assertThat(dispatcher.deliver(mine)).isEqualTo(new OutboxDispatcher.Outcome(id, "SKIPPED", "LEASE_LOST"));
        assertThat(status(id)).isEqualTo("IN_FLIGHT");
        assertThat(jdbc.sql("SELECT delivered_at IS NULL FROM outbox_events WHERE id = :id").param("id", id)
                .query(Boolean.class).single()).isTrue();
        // the current claim renews and settles normally
        OutboxDispatcher.Claimed current = new OutboxDispatcher.Claimed(mine.id(), mine.tenantId(), mine.eventType(),
                mine.aggregateType(), mine.aggregateId(), mine.payload(), mine.attemptCount() + 1, mine.createdAt(), mine.traceParent());
        assertThat(dispatcher.renewLease(current)).isTrue();
        assertThat(dispatcher.deliver(current).status()).isEqualTo("DELIVERED");
        assertThat(status(id)).isEqualTo("DELIVERED");
    }

    @Test
    void crashedFinalAttemptIsDeadLettered() {
        UUID id = publish();
        jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'IN_FLIGHT', attempt_count = 5,
                       next_attempt_at = now() - interval '1 second' WHERE id = :id
                """).param("id", id).update();
        assertThat(dispatcher.deadLetterExhaustedLeases()).isPositive();
        assertThat(status(id)).isEqualTo("DEAD_LETTER");
        assertThat(jdbc.sql("SELECT last_error_code FROM outbox_events WHERE id = :id").param("id", id)
                .query(String.class).single()).isEqualTo("LEASE_EXPIRED");
        assertThat(FakeN8n.receivedFor(id.toString())).isEmpty();
    }
}
