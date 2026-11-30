package com.peoplemind.ai.hr;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * and evaluation cases H01-H08 through the real REST API on the seeded demo data
 * (demo clock 2026-11-24). Each test uses different employees so the tests are order independent.
 */
class LeaveApprovalFlowIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    ApprovalService approvalService;
    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port);
    }

    static String leave(String start, String end) {
        return Api.json(Map.of("leaveType", "ANNUAL", "startDate", start, "endDate", end));
    }

    JsonNode balance(String token) {
        var r = api.get("/api/v1/hr/leave-balances/me?year=2026", token);
        assertThat(r.status()).isEqualTo(200);
        return r.json();
    }

    Api.Response confirm(String token, String draftId, long version, String key) {
        return api.post("/api/v1/hr/leave-drafts/" + draftId + "/confirm", token,
                Api.json(Map.of("version", version, "idempotencyKey", key)));
    }

    Api.Response decide(String token, String approvalId, String decision, long version, String key) {
        return api.post("/api/v1/approvals/" + approvalId + "/decide", token,
                Api.json(Map.of("decision", decision, "version", version)), Map.of("Idempotency-Key", key));
    }

    JsonNode approvalFor(String token, String leaveId) {
        for (JsonNode a : api.get("/api/v1/approvals?status=PENDING", token).json()) {
            if (a.path("resourceId").asString().equals(leaveId)) {
                return a;
            }
        }
        return null;
    }

    /** H01, H02, H03, H05, H07, H08 as one business story for David (IT, manager John). */
    @Test
    void davidRequestsLeaveAndJohnApproves() {
        String david = api.token("apex", "david");
        String john = api.token("apex", "john");
        // H01 balance
        JsonNode before = balance(david);
        assertThat(before.path("availableDays").asInt()).isEqualTo(12);
        assertThat(before.path("entitlementDays").asInt()).isEqualTo(15);

        // H02 / H05 / H03 validation (no data written)
        var h02 = api.post("/api/v1/hr/leave-requests/validate", david, leave("2026-11-30", "2026-12-02"));
        assertThat(h02.status()).isEqualTo(200);
        assertThat(h02.json().path("valid").asBoolean()).isTrue();
        assertThat(h02.json().path("workingDays").asInt()).isEqualTo(3);
        assertThat(h02.json().path("remainingDaysAfter").asInt()).isEqualTo(9);
        var h05 = api.post("/api/v1/hr/leave-requests/validate", david, leave("2026-11-27", "2026-11-30"));
        assertThat(h05.json().path("workingDays").asInt()).isEqualTo(2);
        var h03 = api.post("/api/v1/hr/leave-requests/validate", david, leave("2026-11-20", "2026-11-20"));
        assertThat(h03.json().path("valid").asBoolean()).isFalse();
        assertThat(h03.json().path("violations").toString()).contains("PAST_DATE");
        var invalidDraft = api.post("/api/v1/hr/leave-drafts", david, leave("2026-11-20", "2026-11-20"));
        assertThat(invalidDraft.status()).isEqualTo(422);
        assertThat(invalidDraft.errorCode()).isEqualTo("LEAVE_VALIDATION_FAILED");

        // H07 draft + explicit confirmation
        var draft = api.post("/api/v1/hr/leave-drafts", david, leave("2026-11-30", "2026-12-02"));
        assertThat(draft.status()).isEqualTo(201);
        String id = draft.json().path("id").asString();
        assertThat(draft.json().path("status").asString()).isEqualTo("DRAFT");
        assertThat(balance(david).path("reservedDays").asInt()).isZero(); // drafts reserve nothing
        long version = draft.json().path("version").asLong();

        var stale = confirm(david, id, version + 5, UUID.randomUUID().toString());
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("VERSION_CONFLICT");

        String key = UUID.randomUUID().toString();
        var confirmed = confirm(david, id, version, key);
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.json().path("status").asString()).isEqualTo("PENDING_APPROVAL");
        long submittedVersion = confirmed.json().path("version").asLong();
        // replay with the same key returns the same result and does not reserve twice
        var replay = confirm(david, id, version, key);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.json()).isEqualTo(confirmed.json());
        JsonNode reserved = balance(david);
        assertThat(reserved.path("reservedDays").asInt()).isEqualTo(3);
        assertThat(reserved.path("availableDays").asInt()).isEqualTo(9);
        // the same key for a different request is rejected
        var other = api.post("/api/v1/hr/leave-drafts", david, leave("2026-12-14", "2026-12-14"));
        var reused = confirm(david, other.json().path("id").asString(), other.json().path("version").asLong(), key);
        assertThat(reused.status()).isEqualTo(409);
        assertThat(reused.errorCode()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        // overlapping drafts are rejected
        var overlap = api.post("/api/v1/hr/leave-requests/validate", david, leave("2026-12-02", "2026-12-03"));
        assertThat(overlap.json().path("violations").toString()).contains("OVERLAPPING_REQUEST");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'LEAVE_SUBMITTED' AND aggregate_id = :id")
                .param("id", UUID.fromString(id)).query(Integer.class).single()).isEqualTo(1);

        // David cannot see John's approval queue entries nor approve anything
        JsonNode approval = approvalFor(john, id);
        assertThat(approval).isNotNull();
        assertThat(approval.path("resourceVersion").asLong()).isEqualTo(submittedVersion);
        String approvalId = approval.path("id").asString();
        long approvalVersion = approval.path("version").asLong();
        assertThat(api.get("/api/v1/approvals", david).json().toString()).doesNotContain(approvalId);
        var self = decide(david, approvalId, "APPROVE", approvalVersion, UUID.randomUUID().toString());
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.errorCode()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        var helen = decide(api.token("apex", "helen"), approvalId, "APPROVE", approvalVersion, UUID.randomUUID().toString());
        assertThat(helen.status()).isEqualTo(403);
        assertThat(helen.errorCode()).isEqualTo("NOT_ASSIGNED_APPROVER");
        var nova = decide(api.token("nova", "amy"), approvalId, "APPROVE", approvalVersion, UUID.randomUUID().toString());
        assertThat(nova.status()).isEqualTo(404);
        var missingKey = api.post("/api/v1/approvals/" + approvalId + "/decide", john,
                Api.json(Map.of("decision", "APPROVE", "version", approvalVersion)));
        assertThat(missingKey.status()).isEqualTo(400);

        // H08 John approves
        String decisionKey = UUID.randomUUID().toString();
        var approved = decide(john, approvalId, "APPROVE", approvalVersion, decisionKey);
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.json().path("status").asString()).isEqualTo("APPROVED");
        var decisionReplay = decide(john, approvalId, "APPROVE", approvalVersion, decisionKey);
        assertThat(decisionReplay.status()).isEqualTo(200);
        assertThat(decisionReplay.json().path("status").asString()).isEqualTo("APPROVED");
        var again = decide(john, approvalId, "REJECT", approvalVersion, UUID.randomUUID().toString());
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.errorCode()).isEqualTo("APPROVAL_ALREADY_DECIDED");
        JsonNode after = balance(david);
        assertThat(after.path("approvedDays").asInt()).isEqualTo(6);
        assertThat(after.path("reservedDays").asInt()).isZero();
        assertThat(after.path("availableDays").asInt()).isEqualTo(9);
        var mine = api.get("/api/v1/hr/leave-requests?status=APPROVED", david).json().path("items");
        assertThat(mine.toString()).contains(id);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'APPROVAL_DECIDE' AND resource_id = :id")
                .param("id", UUID.fromString(approvalId)).query(Integer.class).single()).isGreaterThanOrEqualTo(3);
        // the approved request can no longer be cancelled by the employee
        long approvedVersion = api.get("/api/v1/hr/leave-requests?status=APPROVED", david).json().path("items")
                .valueStream().filter(n -> n.path("id").asString().equals(id)).findFirst().orElseThrow()
                .path("version").asLong();
        var cancelApproved = api.post("/api/v1/hr/leave-requests/" + id + "/cancel", david,
                Api.json(Map.of("version", approvedVersion)));
        assertThat(cancelApproved.status()).isEqualTo(409);
        assertThat(cancelApproved.errorCode()).isEqualTo("INVALID_STATE");
    }

    /** H04 and the insufficient-balance rule for Peter (18 entitled, 17 approved). */
    @Test
    void peterHasOneDayLeftAndCancellingReleasesTheReservation() {
        String peter = api.token("apex", "peter");
        var h04 = api.post("/api/v1/hr/leave-requests/validate", peter, leave("2026-12-01", "2026-12-21"));
        assertThat(h04.json().path("violations").toString()).contains("EXCEEDS_MAX_PER_REQUEST");
        var two = api.post("/api/v1/hr/leave-requests/validate", peter, leave("2026-12-01", "2026-12-02"));
        assertThat(two.json().path("violations").toString()).contains("INSUFFICIENT_BALANCE");

        var draft = api.post("/api/v1/hr/leave-drafts", peter, leave("2026-12-03", "2026-12-03"));
        assertThat(draft.status()).isEqualTo(201);
        String id = draft.json().path("id").asString();
        var confirmed = confirm(peter, id, draft.json().path("version").asLong(), UUID.randomUUID().toString());
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(balance(peter).path("availableDays").asInt()).isZero();
        // a second one-day draft no longer fits
        assertThat(api.post("/api/v1/hr/leave-drafts", peter, leave("2026-12-04", "2026-12-04")).status()).isEqualTo(422);
        // other employees cannot cancel Peter's request
        var foreign = api.post("/api/v1/hr/leave-requests/" + id + "/cancel", api.token("apex", "david"),
                Api.json(Map.of("version", confirmed.json().path("version").asLong())));
        assertThat(foreign.status()).isEqualTo(404);

        var cancelled = api.post("/api/v1/hr/leave-requests/" + id + "/cancel", peter,
                Api.json(Map.of("version", confirmed.json().path("version").asLong())));
        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.json().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(balance(peter).path("availableDays").asInt()).isEqualTo(1);
        assertThat(balance(peter).path("reservedDays").asInt()).isZero();
        assertThat(jdbc.sql("SELECT status FROM approval_requests WHERE resource_id = :id").param("id", UUID.fromString(id))
                .query(String.class).single()).isEqualTo("CANCELLED");
    }

    /** two concurrent decisions on the same approval - exactly one wins, the other gets 409. */
    @Test
    void concurrentDecisionsHaveExactlyOneWinner() throws Exception {
        String mary = api.token("apex", "mary");
        String helen = api.token("apex", "helen");
        // deltas: AgentLeaveIT also uses Mary (other December dates) in the same Testcontainers database
        JsonNode before = balance(mary);
        var draft = api.post("/api/v1/hr/leave-drafts", mary, leave("2026-12-07", "2026-12-08"));
        String id = draft.json().path("id").asString();
        assertThat(confirm(mary, id, draft.json().path("version").asLong(), UUID.randomUUID().toString()).status())
                .isEqualTo(200);
        JsonNode approval = approvalFor(helen, id);
        String approvalId = approval.path("id").asString();
        long v = approval.path("version").asLong();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Api.Response>> calls = new ArrayList<>();
        for (String decision : List.of("APPROVE", "REJECT", "APPROVE", "REJECT")) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return decide(helen, approvalId, decision, v, UUID.randomUUID().toString());
            }));
        }
        start.countDown();
        List<Integer> statuses = calls.stream().map(CompletableFuture::join).map(Api.Response::status).toList();
        assertThat(statuses).containsOnly(200, 409);
        assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        JsonNode bal = balance(mary);
        assertThat(bal.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        String finalStatus = jdbc.sql("SELECT status FROM leave_requests WHERE id = :id").param("id", UUID.fromString(id))
                .query(String.class).single();
        assertThat(finalStatus).isIn("APPROVED", "REJECTED");
        assertThat(bal.path("approvedDays").asInt()).isEqualTo(before.path("approvedDays").asInt()
                + ("APPROVED".equals(finalStatus) ? 2 : 0));
    }

    /** Sam (HR_MANAGER) cannot decide his own seeded pending request even via its id. */
    @Test
    void selfApprovalIsForbiddenForApproverRolesToo() {
        UUID samsRequest = UUID.fromString("6fdaed9b-bc4c-5c47-9c7e-6bf6bc6a05f3");
        var row = jdbc.sql("SELECT id, version FROM approval_requests WHERE resource_id = :r AND status = 'PENDING'")
                .param("r", samsRequest).query((rs, n) -> Map.of("id", rs.getString("id"), "v", rs.getLong("version")))
                .single();
        var r = decide(api.token("apex", "sam"), (String) row.get("id"), "APPROVE", (Long) row.get("v"),
                UUID.randomUUID().toString());
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.errorCode()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'APPROVAL_DECIDE' AND result = 'DENIED' "
                + "AND resource_id = :id").param("id", UUID.fromString((String) row.get("id"))).query(Integer.class)
                .single()).isEqualTo(1);
    }

    /** Expired approvals cannot be decided and the sweeper releases the reserved days. */
    @Test
    void expiredApprovalsAreRejectedAndSweptAndReleaseTheReservation() {
        UUID alicesRequest = UUID.fromString("f9cb46c4-b4d1-5a3b-8ecb-8d8ae70eff1f");
        String alice = api.token("apex", "alice");
        int reservedBefore = balance(alice).path("reservedDays").asInt();
        assertThat(reservedBefore).isEqualTo(3);
        jdbc.sql("UPDATE approval_requests SET expires_at = now() - interval '1 minute' WHERE resource_id = :r")
                .param("r", alicesRequest).update();
        var row = jdbc.sql("SELECT id, version FROM approval_requests WHERE resource_id = :r")
                .param("r", alicesRequest).query((rs, n) -> Map.of("id", rs.getString("id"), "v", rs.getLong("version")))
                .single();
        var late = decide(api.token("apex", "john"), (String) row.get("id"), "APPROVE", (Long) row.get("v"),
                UUID.randomUUID().toString());
        assertThat(late.status()).isEqualTo(409);
        assertThat(late.errorCode()).isIn("APPROVAL_EXPIRED", "APPROVAL_ALREADY_DECIDED");

        approvalService.expireOverdue();
        assertThat(jdbc.sql("SELECT status FROM approval_requests WHERE resource_id = :r").param("r", alicesRequest)
                .query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(jdbc.sql("SELECT status FROM leave_requests WHERE id = :r").param("r", alicesRequest)
                .query(String.class).single()).isEqualTo("CANCELLED");
        assertThat(balance(alice).path("reservedDays").asInt()).isZero();
    }

    @Test
    void scopesAndEmployeeDirectoryFollowRoles() {
        String john = api.token("apex", "john");
        String david = api.token("apex", "david");
        assertThat(api.get("/api/v1/hr/leave-requests?scope=team", john).status()).isEqualTo(200);
        assertThat(api.get("/api/v1/hr/leave-requests?scope=team", david).status()).isEqualTo(403);
        // an unsubmitted draft is visible to its owner only, not to the manager or HR
        var draft = api.post("/api/v1/hr/leave-drafts", david, leave("2026-12-29", "2026-12-29"));
        assertThat(draft.status()).as(draft.raw()).isEqualTo(201);
        String draftId = draft.json().path("id").asString();
        assertThat(api.get("/api/v1/hr/leave-requests?status=DRAFT&size=100", david).raw()).contains(draftId);
        assertThat(api.get("/api/v1/hr/leave-requests?scope=team&size=100", john).raw()).doesNotContain(draftId);
        assertThat(api.get("/api/v1/hr/leave-requests?scope=all&status=DRAFT&size=100", api.token("apex", "mary"))
                .json().path("totalElements").asLong()).isZero();
        assertThat(api.get("/api/v1/hr/leave-requests?scope=all", david).status()).isEqualTo(403);
        var all = api.get("/api/v1/hr/leave-requests?scope=all&size=100", api.token("apex", "mary"));
        assertThat(all.status()).isEqualTo(200);
        // Apex has 371 seeded requests plus the ones created by tests
        assertThat(all.json().path("totalElements").asLong()).isGreaterThanOrEqualTo(371);
        assertThat(all.json().path("size").asInt()).isEqualTo(100);
        assertThat(api.get("/api/v1/hr/leave-requests?size=5000", david).json().path("size").asInt()).isEqualTo(100);
        // tenant isolation: Nova HR sees only Nova rows
        var nova = api.get("/api/v1/hr/leave-requests?scope=all&size=100", api.token("nova", "amy"));
        assertThat(nova.json().path("totalElements").asLong()).isLessThan(all.json().path("totalElements").asLong());

        var me = api.get("/api/v1/hr/employees/me", david);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().path("employeeNo").asString()).isEqualTo("APX-0091");
        assertThat(api.get("/api/v1/hr/employees", david).status()).isEqualTo(403);
        var directory = api.get("/api/v1/hr/employees?departmentCode=IT&status=ACTIVE&size=100", api.token("apex", "mary"));
        assertThat(directory.status()).isEqualTo(200);
        assertThat(directory.raw()).contains("APX-0091").doesNotContain("NOV-");
    }

    /** ADR-011: a draft owned by an agent job cannot be confirmed through the manual endpoint (deferred to). */
    /**
     * ADR-017: an agent draft is confirmed through the same endpoint, but only while its HR job is paused for this
     * very draft. A job that has not paused yet (RUNNING) cannot be bypassed: nothing is submitted or reserved.
     */
    @Test
    void agentDraftIsOnlyConfirmableWhileItsJobWaitsForIt() {
        // Sam (Apex, manager Helen) has an assigned approver; Nova employees' managers have no login (NO_APPROVER)
        String sam = api.token("apex", "sam");
        var draft = api.post("/api/v1/hr/leave-drafts", sam, leave("2026-12-14", "2026-12-15"));
        assertThat(draft.status()).isEqualTo(201);
        UUID draftId = UUID.fromString(draft.json().path("id").asString());
        UUID tenantId = UUID.fromString("a4bad9cb-5465-5512-8406-0a09541ccc0a");
        UUID samUserId = UUID.fromString("518dec50-7a5a-53d6-9c49-5a3dfd132eb2");
        UUID jobId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO agent_jobs (id, tenant_id, actor_id, job_type, status, input_json, lease_token, lease_until)
                VALUES (:id, :t, :a, 'HR_AGENT', 'RUNNING', '{}'::jsonb, gen_random_uuid(), now() + interval '10 minutes')
                """).param("id", jobId).param("t", tenantId).param("a", samUserId).update();
        jdbc.sql("UPDATE leave_requests SET agent_job_id = :j WHERE id = :id").param("j", jobId).param("id", draftId)
                .update();
        int reservedBefore = balance(sam).path("reservedDays").asInt();

        var r = confirm(sam, draftId.toString(), draft.json().path("version").asLong(), UUID.randomUUID().toString());
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.errorCode()).isEqualTo("CONFIRMATION_NOT_EXPECTED");
        assertThat(balance(sam).path("reservedDays").asInt()).isEqualTo(reservedBefore);
        String status = jdbc.sql("SELECT status FROM leave_requests WHERE id = :id").param("id", draftId)
                .query(String.class).single();
        assertThat(status).isEqualTo("DRAFT");
        assertThat(jdbc.sql("SELECT count(*) FROM job_confirmations WHERE job_id = :j").param("j", jobId)
                .query(Integer.class).single()).isZero();
        jdbc.sql("UPDATE agent_jobs SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL WHERE id = :id")
                .param("id", jobId).update();
    }
}
