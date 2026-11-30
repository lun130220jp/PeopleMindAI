package com.peoplemind.ai.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.outbox.OutboxDispatcher;
import com.peoplemind.ai.outbox.OutboxService;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import com.peoplemind.ai.support.FakeN8n;
import com.peoplemind.ai.support.TestSecrets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * "n8n Webhook: Spring Outbox + n8n": the real outbox dispatcher delivers to the TEST-ONLY
 * FakeN8n webhook, the IT then plays the workflow's HTTP Request node against the real internal Workflow
 * Notification endpoint, and the inbox API shows the notification to the correct user only.
 */
class NotificationWorkflowIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    OutboxService outbox;
    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    ContractSchemas schemas;
    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port);
    }

    UUID tenant(String code) {
        return jdbc.sql("SELECT id FROM tenants WHERE code = :c").param("c", code).query(UUID.class).single();
    }

    UUID user(String tenant, String username) {
        return jdbc.sql("SELECT u.id FROM users u JOIN tenants t ON t.id = u.tenant_id WHERE t.code = :c AND u.username = :u")
                .param("c", tenant).param("u", username).query(UUID.class).single();
    }

    String status(UUID eventId) {
        return jdbc.sql("SELECT delivery_status FROM outbox_events WHERE id = :id").param("id", eventId)
                .query(String.class).single();
    }

    /** Polls like the scheduler until the event left PENDING / IN_FLIGHT (other ITs' events share the table). */
    void dispatchUntilSettled(UUID eventId) {
        for (int i = 0; i < 50 && List.of("PENDING", "IN_FLIGHT").contains(status(eventId)); i++) {
            dispatcher.dispatchOnce();
        }
    }

    /** Dispatches until the given attempt of this event has finished (other tests' events may share the batch). */
    void dispatchNextAttempt(UUID eventId, int attempt) {
        for (int i = 0; i < 50 && !(attempts(eventId) >= attempt && !"IN_FLIGHT".equals(status(eventId))); i++) {
            dispatcher.dispatchOnce();
        }
        assertThat(attempts(eventId)).isEqualTo(attempt);
    }

    int attempts(UUID eventId) {
        return jdbc.sql("SELECT attempt_count FROM outbox_events WHERE id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    Api.Response workflowCall(String credential, UUID tenantId, UUID eventId, String eventType, String audience) {
        return api.send(HttpMethod.POST, "/internal/v1/workflow/notifications", null,
                Api.json(Map.of("tenantId", tenantId.toString(), "eventId", eventId.toString(), "eventType", eventType,
                        "audience", audience)),
                credential == null ? Map.of() : Map.of("Authorization", "Service " + credential));
    }

    JsonNode notificationFor(String tenant, String username, UUID eventResource) {
        JsonNode inbox = api.get("/api/v1/notifications?size=100", api.token(tenant, username)).json();
        for (JsonNode n : inbox.path("items")) {
            if (n.path("resourceId").asString().equals(eventResource.toString())) {
                return n;
            }
        }
        return null;
    }

    /** WF-01: LEAVE_SUBMITTED reaches the approving manager (John) and nobody else; duplicates are harmless. */
    @Test
    void leaveSubmittedNotifiesTheManagerOnly() {
        UUID apex = tenant("apex");
        UUID john = user("apex", "john");
        UUID leaveId = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "LEAVE_SUBMITTED", "LEAVE_REQUEST", leaveId,
                Map.of("leaveRequestId", leaveId.toString(), "recipientUserIds", List.of(john.toString()),
                        "startDate", "2026-12-01", "endDate", "2026-12-02", "workingDays", 2));

        // not dispatched yet: n8n cannot create notifications for it
        var early = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_SUBMITTED", "APPROVER");
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.errorCode()).isEqualTo("EVENT_NOT_DISPATCHED");

        dispatchUntilSettled(eventId);
        assertThat(status(eventId)).isEqualTo("DELIVERED");
        List<FakeN8n.Received> calls = FakeN8n.receivedFor(eventId.toString());
        assertThat(calls).hasSize(1);
        FakeN8n.Received call = calls.getFirst();
        assertThat(call.path()).isEqualTo("/webhook/pm-leave-submitted");
        assertThat(call.secretHeader()).isEqualTo(TestSecrets.N8N_WEBHOOK_SECRET);
        assertThat(call.upgradeHeader()).as("HTTP/1.1 only: no h2c upgrade (n8n never answers one)").isNull();
        JsonNode body = Api.JSON.readTree(call.body());
        assertThat(schemas.validateOutboxEvent(body)).isEmpty();
        assertThat(body.path("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(body.path("payload").path("recipientUserIds").get(0).asString()).isEqualTo(john.toString());
        // identifiers only: the leave dates and day count stay in the database
        assertThat(call.body()).doesNotContain("2026-12-01", "startDate", "workingDays");

        // the workflow's HTTP Request node (played by the test) creates the inbox entry
        var delivered = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_SUBMITTED", "APPROVER");
        assertThat(delivered.status()).isEqualTo(200);
        assertThat(delivered.json().path("created").asInt()).isEqualTo(1);
        // duplicate webhook / workflow retry: same event id -> processed once
        var duplicate = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_SUBMITTED", "APPROVER");
        assertThat(duplicate.json().path("created").asInt()).isZero();
        assertThat(duplicate.json().path("existing").asInt()).isEqualTo(1);

        JsonNode johnInbox = api.get("/api/v1/notifications?size=100", api.token("apex", "john")).json();
        JsonNode n = notificationFor("apex", "john", leaveId);
        assertThat(n).isNotNull();
        assertThat(n.path("type").asString()).isEqualTo("LEAVE_SUBMITTED");
        assertThat(n.path("resourceType").asString()).isEqualTo("LEAVE_REQUEST");
        assertThat(n.path("title").asString()).isEqualTo("A leave request is waiting for your approval");
        assertThat(n.path("readAt").isNull()).isTrue();
        assertThat(johnInbox.path("unreadCount").asLong()).isPositive();
        for (String[] other : List.of(new String[] {"apex", "david"}, new String[] {"apex", "peter"},
                new String[] {"apex", "alice"}, new String[] {"nova", "tom"}, new String[] {"nova", "amy"})) {
            assertThat(notificationFor(other[0], other[1], leaveId)).as(other[1]).isNull();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM notifications WHERE event_id = :e").param("e", eventId)
                .query(Long.class).single()).isEqualTo(1L);

        // only the recipient can mark it read; for anybody else it does not exist
        String id = n.path("id").asString();
        assertThat(api.patch("/api/v1/notifications/" + id + "/read", api.token("apex", "david"), null).status())
                .isEqualTo(404);
        assertThat(api.patch("/api/v1/notifications/" + id + "/read", api.token("nova", "tom"), null).status())
                .isEqualTo(404);
        var read = api.patch("/api/v1/notifications/" + id + "/read", api.token("apex", "john"), null);
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.json().path("readAt").isNull()).isFalse();
        var again = api.patch("/api/v1/notifications/" + id + "/read", api.token("apex", "john"), null);
        assertThat(again.json().path("readAt").asString()).isEqualTo(read.json().path("readAt").asString());
        JsonNode unread = api.get("/api/v1/notifications?unreadOnly=true&size=100", api.token("apex", "john")).json();
        for (JsonNode u : unread.path("items")) {
            assertThat(u.path("id").asString()).isNotEqualTo(id);
        }
    }

    /** WF-02: a leave decision goes to the business-event webhook and notifies the requester. */
    @Test
    void leaveDecisionNotifiesTheRequester() {
        UUID apex = tenant("apex");
        UUID david = user("apex", "david");
        UUID leaveId = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "LEAVE_APPROVED", "LEAVE_REQUEST", leaveId,
                Map.of("leaveRequestId", leaveId.toString(), "approvalId", UUID.randomUUID().toString(),
                        "decision", "APPROVED", "recipientUserIds", List.of(david.toString())));
        dispatchUntilSettled(eventId);
        assertThat(status(eventId)).isEqualTo("DELIVERED");
        assertThat(FakeN8n.receivedFor(eventId.toString()).getFirst().path()).isEqualTo("/webhook/pm-business-event");

        // the WF-02 switch must route the event type to its audience: a wrong branch is refused
        var wrongBranch = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_APPROVED", "APPROVER");
        assertThat(wrongBranch.status()).isEqualTo(422);
        assertThat(wrongBranch.errorCode()).isEqualTo("AUDIENCE_MISMATCH");
        var wrongType = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_REJECTED", "REQUESTER");
        assertThat(wrongType.errorCode()).isEqualTo("EVENT_TYPE_MISMATCH");
        var ok = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_APPROVED", "REQUESTER");
        assertThat(ok.json().path("created").asInt()).isEqualTo(1);
        assertThat(notificationFor("apex", "david", leaveId).path("title").asString())
                .isEqualTo("Your leave request was approved");
        assertThat(notificationFor("apex", "john", leaveId)).isNull();
    }

    /** The internal endpoint is n8n-only and tenant-bound; the n8n credential cannot reach user APIs. */
    @Test
    void workflowEndpointIsRestrictedToTheN8nCredential() {
        UUID apex = tenant("apex");
        UUID nova = tenant("nova");
        UUID john = user("apex", "john");
        UUID resource = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "LEAVE_SUBMITTED", "LEAVE_REQUEST", resource,
                Map.of("recipientUserIds", List.of(john.toString())));
        dispatchUntilSettled(eventId);

        assertThat(workflowCall(null, apex, eventId, "LEAVE_SUBMITTED", "APPROVER").status()).isEqualTo(401);
        assertThat(workflowCall("x".repeat(64), apex, eventId, "LEAVE_SUBMITTED", "APPROVER").status()).isEqualTo(401);
        // the agent worker's credential is a different principal: forbidden on the workflow family
        assertThat(workflowCall(TestSecrets.AGENT_SERVICE_SECRET, apex, eventId, "LEAVE_SUBMITTED", "APPROVER")
                .status()).isEqualTo(403);
        // the event belongs to apex: naming another tenant finds nothing
        assertThat(workflowCall(TestSecrets.N8N_SERVICE_SECRET, nova, eventId, "LEAVE_SUBMITTED", "APPROVER")
                .status()).isEqualTo(404);
        assertThat(workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, UUID.randomUUID(), "LEAVE_SUBMITTED", "APPROVER")
                .status()).isEqualTo(404);
        var badAudience = api.send(HttpMethod.POST, "/internal/v1/workflow/notifications", null,
                Api.json(Map.of("tenantId", apex.toString(), "eventId", eventId.toString(),
                        "eventType", "LEAVE_SUBMITTED", "audience", "EVERYONE")),
                Map.of("Authorization", "Service " + TestSecrets.N8N_SERVICE_SECRET));
        assertThat(badAudience.status()).isEqualTo(400);
        // the n8n credential cannot read HR data, approve or touch the inbox API
        Map<String, String> n8n = Map.of("Authorization", "Service " + TestSecrets.N8N_SERVICE_SECRET);
        assertThat(api.send(HttpMethod.GET, "/api/v1/hr/employees", null, null, n8n).status()).isEqualTo(401);
        assertThat(api.send(HttpMethod.GET, "/api/v1/notifications", null, null, n8n).status()).isEqualTo(401);
        assertThat(api.send(HttpMethod.POST, "/internal/v1/jobs/claim", null, "{}", n8n).status()).isEqualTo(403);
        assertThat(jdbc.sql("SELECT count(*) FROM notifications WHERE event_id = :e").param("e", eventId)
                .query(Long.class).single()).isZero();
    }

    /** n8n unavailable: the event is kept and retried with back-off, then dead-lettered; only an admin redelivers. */
    @Test
    void unavailableWorkflowEngineRetriesThenDeadLetters() {
        UUID apex = tenant("apex");
        UUID david = user("apex", "david");
        UUID resource = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "REPORT_PUBLISHED", "REPORT", resource,
                Map.of("recipientUserIds", List.of(david.toString()), "resourceVersion", 1));
        FakeN8n.respond(eventId.toString(), 503);
        try {
            dispatchUntilSettled(eventId);
            assertThat(status(eventId)).isEqualTo("FAILED");
            var row = jdbc.sql("""
                    SELECT attempt_count, last_error_code,
                           extract(epoch FROM next_attempt_at - now())::int AS wait FROM outbox_events WHERE id = :id
                    """).param("id", eventId).query().singleRow();
            assertThat(row.get("attempt_count")).isEqualTo(1);
            assertThat(row.get("last_error_code")).isEqualTo("N8N_HTTP_503");
            assertThat((Integer) row.get("wait")).isBetween(1, 5);
            // the next attempts happen only after the back-off; fast-forward it four times
            for (int attempt = 2; attempt <= 5; attempt++) {
                jdbc.sql("UPDATE outbox_events SET next_attempt_at = now() WHERE id = :id").param("id", eventId).update();
                dispatchNextAttempt(eventId, attempt);
            }
            assertThat(status(eventId)).isEqualTo("DEAD_LETTER");
            assertThat(FakeN8n.receivedFor(eventId.toString())).hasSize(5);
            jdbc.sql("UPDATE outbox_events SET next_attempt_at = now() WHERE id = :id").param("id", eventId).update();
            dispatcher.dispatchOnce();
            assertThat(FakeN8n.receivedFor(eventId.toString())).hasSize(5);

            // operator view: admin of the tenant only
            assertThat(api.get("/api/v1/outbox-events?status=DEAD_LETTER", api.token("apex", "david")).status())
                    .isEqualTo(403);
            JsonNode dead = api.get("/api/v1/outbox-events?status=DEAD_LETTER&size=100", api.token("apex", "alice"))
                    .json();
            assertThat(dead.path("items").toString()).contains(eventId.toString()).doesNotContain("recipientUserIds");
            assertThat(api.post("/api/v1/outbox-events/" + eventId + "/redeliver", api.token("nova", "tom"), null)
                    .status()).isEqualTo(404);
            assertThat(api.post("/api/v1/outbox-events/" + eventId + "/redeliver", api.token("apex", "helen"), null)
                    .status()).isEqualTo(403);
            FakeN8n.respond(eventId.toString(), null);
            var redeliver = api.post("/api/v1/outbox-events/" + eventId + "/redeliver", api.token("apex", "alice"), null);
            assertThat(redeliver.status()).isEqualTo(200);
            assertThat(api.post("/api/v1/outbox-events/" + eventId + "/redeliver", api.token("apex", "alice"), null)
                    .errorCode()).isEqualTo("OUTBOX_NOT_DEAD_LETTER");
            dispatchUntilSettled(eventId);
            assertThat(status(eventId)).isEqualTo("DELIVERED");
            assertThat(FakeN8n.receivedFor(eventId.toString())).hasSize(6);
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM audit_logs WHERE action = 'OUTBOX_REDELIVER' AND resource_id = :id
                    """).param("id", eventId).query(Long.class).single()).isEqualTo(1L);
        } finally {
            FakeN8n.respond(eventId.toString(), null);
        }
    }

    /** An event without any recipient is settled without a webhook call (nothing to notify). */
    @Test
    void eventWithoutRecipientsIsSettledWithoutWebhook() {
        UUID apex = tenant("apex");
        UUID resource = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "LEAVE_APPROVAL_EXPIRED", "LEAVE_REQUEST", resource,
                Map.of("leaveRequestId", resource.toString()));
        dispatchUntilSettled(eventId);
        assertThat(status(eventId)).isEqualTo("DELIVERED");
        assertThat(FakeN8n.receivedFor(eventId.toString())).isEmpty();
        assertThat(jdbc.sql("SELECT last_error_code FROM outbox_events WHERE id = :id").param("id", eventId)
                .query(String.class).single()).isEqualTo("NO_RECIPIENTS");
    }

    /** Well-formed but wrong type / audience pairs are refused with 422, nothing is created. */
    @Test
    void wellFormedWrongAudienceIsRefused() {
        UUID apex = tenant("apex");
        UUID john = user("apex", "john");
        UUID resource = UUID.randomUUID();
        UUID leaveEvent = outbox.publish(apex, "LEAVE_SUBMITTED", "LEAVE_REQUEST", resource,
                Map.of("recipientUserIds", List.of(john.toString())));
        UUID reportEvent = outbox.publish(apex, "REPORT_PUBLISHED", "REPORT", resource,
                Map.of("recipientUserIds", List.of(john.toString()), "resourceVersion", 1));
        dispatchUntilSettled(leaveEvent);
        dispatchUntilSettled(reportEvent);
        var a = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, leaveEvent, "LEAVE_SUBMITTED", "REQUESTER");
        assertThat(a.status()).isEqualTo(422);
        assertThat(a.errorCode()).isEqualTo("AUDIENCE_MISMATCH");
        var b = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, reportEvent, "REPORT_PUBLISHED", "APPROVER");
        assertThat(b.status()).isEqualTo(422);
        assertThat(b.errorCode()).isEqualTo("AUDIENCE_MISMATCH");
        assertThat(jdbc.sql("SELECT count(*) FROM notifications WHERE event_id IN (:a, :b)")
                .param("a", leaveEvent).param("b", reportEvent).query(Long.class).single()).isZero();
    }

    /** Stored recipients are re-checked: another tenant's user and a disabled user are never notified. */
    @Test
    void recipientsAreLimitedToEnabledUsersOfTheEventTenant() {
        UUID apex = tenant("apex");
        UUID john = user("apex", "john");
        UUID tom = user("nova", "tom");
        UUID peter = user("apex", "peter");
        UUID resource = UUID.randomUUID();
        UUID eventId = outbox.publish(apex, "LEAVE_SUBMITTED", "LEAVE_REQUEST", resource,
                Map.of("recipientUserIds", List.of(john.toString(), tom.toString(), peter.toString())));
        dispatchUntilSettled(eventId);
        jdbc.sql("UPDATE users SET enabled = false WHERE id = :id").param("id", peter).update();
        try {
            var r = workflowCall(TestSecrets.N8N_SERVICE_SECRET, apex, eventId, "LEAVE_SUBMITTED", "APPROVER");
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.json().path("created").asInt()).isEqualTo(1);
            assertThat(jdbc.sql("SELECT recipient_id FROM notifications WHERE event_id = :e").param("e", eventId)
                    .query(UUID.class).list()).containsExactly(john);
        } finally {
            jdbc.sql("UPDATE users SET enabled = true WHERE id = :id").param("id", peter).update();
        }
    }
}
