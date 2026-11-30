package com.peoplemind.ai.outbox;

import com.peoplemind.ai.common.error.TraceIds;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional outbox: events are inserted in the same transaction as the business change and are
 * delivered to n8n by the dispatcher. Payloads carry identifiers and dates only, never free text.
 */
@Service
public class OutboxService {

    private final JdbcClient jdbc;
    private final TraceIds traceIds;
    private final JsonMapper json = JsonMapper.builder().build();

    public OutboxService(JdbcClient jdbc, TraceIds traceIds) {
        this.jdbc = jdbc;
        this.traceIds = traceIds;
    }

    public UUID publish(UUID tenantId, String eventType, String aggregateType, UUID aggregateId, Map<String, ?> payload) {
        return jdbc.sql("""
                INSERT INTO outbox_events (tenant_id, event_type, aggregate_type, aggregate_id, payload, trace_parent)
                VALUES (:t, :e, :at, :aid, CAST(:p AS jsonb), :tp) RETURNING id
                """)
                .param("tp", traceIds.currentParent())
                .param("t", tenantId).param("e", eventType).param("at", aggregateType).param("aid", aggregateId)
                .param("p", json.writeValueAsString(payload))
                .query(UUID.class).single();
    }
}
