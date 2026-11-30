package com.peoplemind.ai.outbox;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Operator view of the outbox: an Administrator sees the delivery state of the own tenant's events
 * (identifiers and error codes only, never the payload) and may redeliver a DEAD_LETTER event.
 */
@Service
public class OutboxAdminService {

    static final Set<String> STATUSES = Set.of("PENDING", "IN_FLIGHT", "DELIVERED", "FAILED", "DEAD_LETTER");

    public record OutboxEventView(UUID id, String eventType, String aggregateType, UUID aggregateId,
            String deliveryStatus, int attemptCount, OffsetDateTime nextAttemptAt, String lastErrorCode,
            OffsetDateTime createdAt, OffsetDateTime deliveredAt) {
    }

    private final JdbcClient jdbc;
    private final AuditService audit;

    public OutboxAdminService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResponse<OutboxEventView> list(CurrentUser admin, String status, int page, int size) {
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "unknown delivery status");
        }
        String filter = status == null ? "" : " AND delivery_status = :s";
        var query = jdbc.sql("""
                SELECT id, event_type, aggregate_type, aggregate_id, delivery_status, attempt_count, next_attempt_at,
                       last_error_code, created_at, delivered_at
                  FROM outbox_events WHERE tenant_id = :t""" + filter + """
                 ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset
                """).param("t", admin.tenantId()).param("size", size).param("offset", (long) page * size);
        var count = jdbc.sql("SELECT count(*) FROM outbox_events WHERE tenant_id = :t" + filter)
                .param("t", admin.tenantId());
        if (status != null) {
            query = query.param("s", status);
            count = count.param("s", status);
        }
        List<OutboxEventView> items = query.query((rs, n) -> new OutboxEventView(rs.getObject("id", UUID.class),
                rs.getString("event_type"), rs.getString("aggregate_type"), rs.getObject("aggregate_id", UUID.class),
                rs.getString("delivery_status"), rs.getInt("attempt_count"),
                rs.getObject("next_attempt_at", OffsetDateTime.class), rs.getString("last_error_code"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("delivered_at", OffsetDateTime.class)))
                .list();
        return new PageResponse<>(items, page, size, count.query(Long.class).single());
    }

    /** DEAD_LETTER -> PENDING with a fresh attempt budget; any other state is a 409. */
    @Transactional
    public Map<String, Object> redeliver(CurrentUser admin, UUID id) {
        int updated = jdbc.sql("""
                UPDATE outbox_events SET delivery_status = 'PENDING', attempt_count = 0, next_attempt_at = now(),
                       last_error_code = NULL
                 WHERE tenant_id = :t AND id = :id AND delivery_status = 'DEAD_LETTER'
                """).param("t", admin.tenantId()).param("id", id).update();
        if (updated == 0) {
            boolean exists = jdbc.sql("SELECT count(*) FROM outbox_events WHERE tenant_id = :t AND id = :id")
                    .param("t", admin.tenantId()).param("id", id).query(Long.class).single() > 0;
            if (!exists) {
                throw ApiException.notFound();
            }
            throw new ApiException(HttpStatus.CONFLICT, "OUTBOX_NOT_DEAD_LETTER",
                    "Only dead-lettered events can be redelivered");
        }
        audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "OUTBOX_REDELIVER", "OUTBOX_EVENT", id,
                "SUCCESS", null, Map.of()));
        return Map.of("id", id, "deliveryStatus", "PENDING");
    }
}
