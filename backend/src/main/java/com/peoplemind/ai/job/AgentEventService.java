package com.peoplemind.ai.job;

import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.observability.AiMetrics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Agent job events. Events are produced only by Spring - never forwarded from the worker - so the stream
 * can contain nothing but the allow-listed, schema-checked payloads of sse-event.schema.json. The sequence number
 * comes from an atomic per-job counter and is strictly monotonic.
 */
@Service
public class AgentEventService {

    private static final Logger log = LoggerFactory.getLogger(AgentEventService.class);

    private final JdbcClient jdbc;
    private final ContractSchemas schemas;
    private final com.networknt.schema.Schema sseSchema;

    private final AiMetrics metrics;

    public AgentEventService(JdbcClient jdbc, ContractSchemas schemas, AiMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
        this.schemas = schemas;
        this.sseSchema = schemas.compile("sse-event.schema.json", schemas.document("sse-event.schema.json"));
    }

    public record StoredEvent(long sequence, String type, JsonNode data) {
    }

    /**
     * Appends an event; an event that does not match the SSE contract is dropped (fail closed) and logged. The
     * counter row stays locked until commit, so concurrent appends become visible in sequence order and a reader
     * that has seen sequence n never misses a smaller one.
     */
    @Transactional
    public void append(UUID tenantId, UUID jobId, String type, Map<String, ?> payload) {
        ObjectNode data = schemas.mapper().valueToTree(new LinkedHashMap<>(payload));
        ObjectNode probe = schemas.mapper().createObjectNode();
        probe.put("id", 1);
        probe.put("event", type);
        probe.set("data", data);
        List<String> errors = ContractSchemas.messages(sseSchema.validate(probe));
        if (!errors.isEmpty()) {
            log.error("dropped non-contract agent event type={} errors={}", type, errors);
            return;
        }
        record Counted(long seq, String jobType, String errorCode) {
        }
        Counted row = jdbc.sql("""
                UPDATE agent_jobs SET event_seq = event_seq + 1 WHERE tenant_id = :t AND id = :id
                RETURNING event_seq, job_type, error_code
                """).param("t", tenantId).param("id", jobId)
                .query((rs, n) -> new Counted(rs.getLong(1), rs.getString(2), rs.getString(3))).optional().orElse(null);
        if (row == null) {
            return;
        }
        long seq = row.seq();
        if ("completed".equals(type)) {
            // the single terminal announcement of a job
            String outcome = data.path("outcome").asString("UNKNOWN");
            metrics.agentJob(row.jobType(), outcome, row.errorCode());
            metrics.aiRequest(row.jobType(), outcome, row.errorCode(), null);
        }
        jdbc.sql("""
                INSERT INTO agent_events (tenant_id, job_id, sequence_no, event_type, safe_payload)
                VALUES (:t, :j, :s, :type, CAST(:p AS jsonb))
                """).param("t", tenantId).param("j", jobId).param("s", seq).param("type", type)
                .param("p", schemas.mapper().writeValueAsString(data)).update();
    }

    /** Events after {@code afterSequence}, oldest first, for the owner's stream (ownership checked by the caller). */
    public List<StoredEvent> after(UUID tenantId, UUID jobId, long afterSequence, int limit) {
        return jdbc.sql("""
                SELECT sequence_no, event_type, safe_payload::text AS p FROM agent_events
                 WHERE tenant_id = :t AND job_id = :j AND sequence_no > :s ORDER BY sequence_no LIMIT :l
                """).param("t", tenantId).param("j", jobId).param("s", afterSequence).param("l", limit)
                .query((rs, n) -> new StoredEvent(rs.getLong(1), rs.getString(2),
                        schemas.mapper().readTree(rs.getString(3))))
                .list();
    }
}
