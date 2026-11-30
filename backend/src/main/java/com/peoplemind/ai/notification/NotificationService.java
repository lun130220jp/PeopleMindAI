package com.peoplemind.ai.notification;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Application inbox. Notifications are created only by the n8n workflows WF-01 / WF-02 through
 * {@link #deliver}: n8n passes an outbox event id and the audience its branch handles, never recipients or text.
 * Recipients, title and resource come from the outbox row that the backend itself wrote in the business
 * transaction, so the n8n service credential cannot address arbitrary users or inject content. The unique
 * constraint (tenant, recipient, event) makes a duplicated webhook create each notification at most once.
 */
@Service
public class NotificationService {

    /** Which audience each event type notifies (the WF-02 switch must route the event to the same audience). */
    public enum Audience { APPROVER, REQUESTER, REPORT_SUBSCRIBERS }

    static final Map<String, Audience> AUDIENCES = Map.of(
            "LEAVE_SUBMITTED", Audience.APPROVER,
            "LEAVE_CANCELLED", Audience.APPROVER,
            "LEAVE_APPROVED", Audience.REQUESTER,
            "LEAVE_REJECTED", Audience.REQUESTER,
            "LEAVE_APPROVAL_EXPIRED", Audience.REQUESTER,
            "REPORT_WAITING_APPROVAL", Audience.APPROVER,
            "REPORT_PUBLISHED", Audience.REPORT_SUBSCRIBERS,
            "REPORT_REJECTED", Audience.REPORT_SUBSCRIBERS,
            "REPORT_APPROVAL_EXPIRED", Audience.REPORT_SUBSCRIBERS);

    /** Fixed server-side titles: no free text from the event payload, n8n or the LLM reaches the inbox. */
    static final Map<String, String> TITLES = Map.of(
            "LEAVE_SUBMITTED", "A leave request is waiting for your approval",
            "LEAVE_CANCELLED", "A leave request assigned to you was cancelled",
            "LEAVE_APPROVED", "Your leave request was approved",
            "LEAVE_REJECTED", "Your leave request was rejected",
            "LEAVE_APPROVAL_EXPIRED", "Your leave request expired without a decision",
            "REPORT_WAITING_APPROVAL", "A monthly HR report is waiting for your approval",
            "REPORT_PUBLISHED", "A monthly HR report was published",
            "REPORT_REJECTED", "A monthly HR report was rejected",
            "REPORT_APPROVAL_EXPIRED", "A monthly HR report approval expired");

    /** n8n sees the event while the dispatcher's webhook call is in flight; a redelivered event is PENDING again. */
    private static final Set<String> DELIVERABLE = Set.of("IN_FLIGHT", "DELIVERED");

    public record NotificationView(UUID id, String type, String resourceType, UUID resourceId, String title,
            OffsetDateTime readAt, OffsetDateTime createdAt) {
    }

    public record Inbox(List<NotificationView> items, int page, int size, long totalElements, long unreadCount) {
    }

    public record DeliveryResult(UUID eventId, String eventType, String audience, int created, int existing) {
    }

    record EventRow(UUID id, UUID tenantId, String eventType, String aggregateType, UUID aggregateId,
            String payload, String deliveryStatus) {
    }

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final JsonMapper json = JsonMapper.builder().build();

    public NotificationService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Inbox inbox(CurrentUser user, int page, int size, boolean unreadOnly) {
        String filter = unreadOnly ? " AND read_at IS NULL" : "";
        List<NotificationView> items = jdbc.sql("""
                SELECT id, type, resource_type, resource_id, title, read_at, created_at FROM notifications
                 WHERE tenant_id = :t AND recipient_id = :u""" + filter + """
                 ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset
                """)
                .param("t", user.tenantId()).param("u", user.userId())
                .param("size", size).param("offset", (long) page * size)
                .query((rs, n) -> map(rs)).list();
        long total = jdbc.sql("SELECT count(*) FROM notifications WHERE tenant_id = :t AND recipient_id = :u" + filter)
                .param("t", user.tenantId()).param("u", user.userId()).query(Long.class).single();
        long unread = jdbc.sql("""
                SELECT count(*) FROM notifications WHERE tenant_id = :t AND recipient_id = :u AND read_at IS NULL
                """).param("t", user.tenantId()).param("u", user.userId()).query(Long.class).single();
        return new Inbox(items, page, size, total, unread);
    }

    /** Marks the caller's own notification read (idempotent); another user's notification is a 404. */
    @Transactional
    public NotificationView markRead(CurrentUser user, UUID id) {
        jdbc.sql("""
                UPDATE notifications SET read_at = now()
                 WHERE tenant_id = :t AND recipient_id = :u AND id = :id AND read_at IS NULL
                """).param("t", user.tenantId()).param("u", user.userId()).param("id", id).update();
        return jdbc.sql("""
                SELECT id, type, resource_type, resource_id, title, read_at, created_at FROM notifications
                 WHERE tenant_id = :t AND recipient_id = :u AND id = :id
                """).param("t", user.tenantId()).param("u", user.userId()).param("id", id)
                .query((rs, n) -> map(rs)).optional().orElseThrow(ApiException::notFound);
    }

    /**
     * Workflow notification delivery (n8n WF-01 / WF-02, internal endpoint). Creates one notification per
     * recipient listed in the outbox row; the audience the workflow branch claims must match the event type.
     */
    @Transactional
    public DeliveryResult deliver(UUID tenantId, UUID eventId, String eventType, String audience) {
        EventRow event = jdbc.sql("""
                SELECT id, tenant_id, event_type, aggregate_type, aggregate_id, payload::text AS payload, delivery_status
                  FROM outbox_events WHERE tenant_id = :t AND id = :id
                """).param("t", tenantId).param("id", eventId)
                .query((rs, n) -> new EventRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        rs.getString("event_type"), rs.getString("aggregate_type"),
                        rs.getObject("aggregate_id", UUID.class), rs.getString("payload"),
                        rs.getString("delivery_status")))
                .optional().orElseThrow(ApiException::notFound);
        if (!event.eventType().equals(eventType)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "EVENT_TYPE_MISMATCH",
                    "The event type does not match the stored event");
        }
        Audience expected = AUDIENCES.get(event.eventType());
        if (expected == null || !expected.name().equals(audience)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "AUDIENCE_MISMATCH",
                    "This workflow branch may not notify that audience for this event type");
        }
        if (!DELIVERABLE.contains(event.deliveryStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "EVENT_NOT_DISPATCHED",
                    "The event has not been dispatched to the workflow engine");
        }
        List<UUID> recipients = activeRecipients(tenantId, recipientIds(event.payload()));
        int created = 0;
        for (UUID recipient : recipients) {
            created += jdbc.sql("""
                    INSERT INTO notifications (tenant_id, recipient_id, event_id, type, resource_type, resource_id, title)
                    VALUES (:t, :r, :e, :type, :rt, :rid, :title)
                    ON CONFLICT (tenant_id, recipient_id, event_id) DO NOTHING
                    """).param("t", tenantId).param("r", recipient).param("e", eventId)
                    .param("type", event.eventType()).param("rt", event.aggregateType())
                    .param("rid", event.aggregateId()).param("title", TITLES.get(event.eventType()))
                    .update();
        }
        int existing = recipients.size() - created;
        if (created > 0) {
            audit.record(new AuditEntry(tenantId, null, "SERVICE", "NOTIFICATION_CREATE", "OUTBOX_EVENT", eventId,
                    "SUCCESS", null, Map.of("eventType", event.eventType(), "audience", audience,
                            "created", created, "existing", existing)));
        }
        return new DeliveryResult(eventId, event.eventType(), audience, created, existing);
    }

    /** Recipient ids from the stored payload; the older single {@code recipientUserId} key is still accepted. */
    List<UUID> recipientIds(String payload) {
        JsonNode node = json.readTree(payload);
        Set<UUID> ids = new LinkedHashSet<>();
        JsonNode many = node.path("recipientUserIds");
        if (many.isArray()) {
            for (JsonNode n : many) {
                parse(n.asString(null)).ifPresent(ids::add);
            }
        }
        parse(node.path("recipientUserId").asString(null)).ifPresent(ids::add);
        return new ArrayList<>(ids);
    }

    /** Only enabled users of the event's own tenant ever receive a notification. */
    private List<UUID> activeRecipients(UUID tenantId, List<UUID> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND enabled AND id IN (:ids) ORDER BY id")
                .param("t", tenantId).param("ids", candidates).query(UUID.class).list();
    }

    private static Optional<UUID> parse(String value) {
        if (value == null || value.isBlank() || "null".equals(value)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static NotificationView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new NotificationView(rs.getObject("id", UUID.class), rs.getString("type"),
                rs.getString("resource_type"), rs.getObject("resource_id", UUID.class), rs.getString("title"),
                rs.getObject("read_at", OffsetDateTime.class), rs.getObject("created_at", OffsetDateTime.class));
    }
}
