package com.peoplemind.ai.hr;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.AgentApi;
import com.peoplemind.ai.support.Api;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * (ADR-017): the HR leave agent's human-in-the-loop path against the real application and
 * PostgreSQL. The worker side is driven over HTTP exactly as the Python worker does it (claim, MCP
 * prepare_leave_draft with the delegation token, suspend, finalize, complete); the human side uses the public
 * API (confirm, approve / reject, cancel). Mary (manager Helen) is used with date windows no other test
 * touches; balance assertions are deltas so the class is independent of the test order.
 */
class AgentLeaveIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    AgentLeaveService agentLeave;
    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    ApprovalService approvalService;

    AgentApi agent;
    Api api;
    String mary;
    String helen;

    @BeforeEach
    void setUp() {
        agent = new AgentApi(port);
        api = agent.api();
        mary = api.token("apex", "mary");
        helen = api.token("apex", "helen");
        // isolate tests: no active agent job of an earlier test may be claimed by this one (test-only cleanup)
        jdbc.sql("""
                UPDATE agent_jobs SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL, completed_at = now(),
                       wait_kind = NULL, wait_resource_id = NULL, wait_expires_at = NULL, resume_json = NULL,
                       pending_result_json = NULL
                 WHERE job_type IN ('HR_AGENT', 'REPORT_AGENT')
                   AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL')
                """).update();
    }

    // ------------------------------------------------------------------------------------------- helpers

    UUID create(String token, String intent, String message) {
        Api.Response r = agent.createJob(token, intent, message);
        assertThat(r.status()).as(r.raw()).isEqualTo(202);
        return UUID.fromString(r.json().path("jobId").asString());
    }

    JsonNode claim(UUID expected) {
        Api.Response r = agent.claim();
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.json().path("jobId").asString()).isEqualTo(expected.toString());
        return r.json();
    }

    JsonNode balance(String token) {
        return api.get("/api/v1/hr/leave-balances/me?year=2026", token).json();
    }

    JsonNode job(String token, UUID jobId) {
        return api.get("/api/v1/agent-jobs/" + jobId, token).json();
    }

    String status(UUID jobId) {
        return jdbc.sql("SELECT status FROM agent_jobs WHERE id = :id").param("id", jobId).query(String.class).single();
    }

    String leaveStatus(String leaveId) {
        return jdbc.sql("SELECT status FROM leave_requests WHERE id = :id").param("id", UUID.fromString(leaveId))
                .query(String.class).single();
    }

    JsonNode prepareDraft(JsonNode claim, String start, String end) {
        AgentApi.Rpc rpc = agent.callTool(claim.path("delegationToken").asString(), "prepare_leave_draft",
                Map.of("leaveType", "ANNUAL", "startDate", start, "endDate", end));
        assertThat(rpc.toolError()).as(rpc.raw()).isFalse();
        return rpc.structured();
    }

    static Map<String, Object> result(String status, String message, Map<String, Object> data) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("schemaVersion", "1.1");
        r.put("intent", "LEAVE_APPLICATION");
        r.put("status", status);
        r.put("message", message);
        r.put("data", data);
        r.put("citations", List.of());
        r.put("requiresApproval", status.startsWith("WAITING_"));
        r.put("warnings", List.of());
        return r;
    }

    static Map<String, Object> draftResult(JsonNode d, int workingDaysOverride) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "LEAVE_DRAFT");
        data.put("draftId", d.path("draftId").asString());
        data.put("draftVersion", d.path("draftVersion").asLong());
        data.put("leaveType", "ANNUAL");
        data.put("startDate", d.path("startDate").asString());
        data.put("endDate", d.path("endDate").asString());
        data.put("workingDays", workingDaysOverride);
        data.put("availableDaysBefore", d.path("availableDaysBefore").asInt());
        data.put("availableDaysAfter", d.path("availableDaysAfter").asInt());
        return result("WAITING_USER_CONFIRMATION", "草稿：" + d.path("startDate").asString() + " 至 "
                + d.path("endDate").asString() + "，共 " + workingDaysOverride + " 個工作天，批核後尚餘 "
                + d.path("availableDaysAfter").asInt() + " 日。", data);
    }

    static Map<String, Object> statusResult(String resultStatus, String requestId, String leaveStatus, String start,
            String end, int days) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "LEAVE_STATUS");
        data.put("requestId", requestId);
        data.put("status", leaveStatus);
        data.put("startDate", start);
        data.put("endDate", end);
        data.put("requestedDays", days);
        return result(resultStatus, "請假申請 " + requestId + "（" + start + " 至 " + end + "，共 " + days
                + " 個工作天）。", data);
    }

    Api.Response suspend(JsonNode claim, String waitFor, String resourceId, Map<String, Object> result) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("waitFor", waitFor);
        body.put("resourceId", resourceId);
        body.put("result", result);
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/suspend", body);
    }

    Api.Response finalizeLeave(JsonNode claim, String draftId, String approvalId, String key) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("draftId", draftId);
        body.put("approvalId", approvalId);
        body.put("idempotencyKey", key);
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/finalize/leave", body);
    }

    Api.Response complete(JsonNode claim, Map<String, Object> result) {
        Map<String, Object> body = AgentApi.lease(claim);
        body.put("result", result);
        return agent.internal("/internal/v1/jobs/" + claim.path("jobId").asString() + "/complete", body);
    }

    Api.Response confirm(String token, String draftId, long version, String key) {
        return api.post("/api/v1/hr/leave-drafts/" + draftId + "/confirm", token,
                Api.json(Map.of("version", version, "idempotencyKey", key)));
    }

    Api.Response decide(String token, String approvalId, String decision, long version) {
        return api.post("/api/v1/approvals/" + approvalId + "/decide", token,
                Api.json(Map.of("decision", decision, "version", version)),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
    }

    JsonNode approvalFor(String token, String leaveId) {
        for (JsonNode a : api.get("/api/v1/approvals?status=PENDING", token).json()) {
            if (a.path("resourceId").asString().equals(leaveId)) {
                return a;
            }
        }
        return null;
    }

    /** create -> claim -> draft -> suspend: the job waits for Mary's confirmation. */
    record Waiting(UUID jobId, JsonNode draft) {
        String draftId() {
            return draft.path("draftId").asString();
        }

        long version() {
            return draft.path("draftVersion").asLong();
        }
    }

    Waiting waitingForConfirmation(String start, String end, int expectedDays) {
        UUID jobId = create(mary, "LEAVE_APPLICATION", "幫我申請 " + start + " 至 " + end);
        JsonNode claim = claim(jobId);
        assertThat(claim.path("scopes").toString()).contains("leave:draft");
        assertThat(claim.path("resume").isNull()).isTrue();
        JsonNode draft = prepareDraft(claim, start, end);
        assertThat(draft.path("validatedDays").asInt()).isEqualTo(expectedDays);
        assertThat(draft.path("requiredConfirmation").asBoolean()).isTrue();
        Api.Response s = suspend(claim, "USER_CONFIRMATION", draft.path("draftId").asString(),
                draftResult(draft, expectedDays));
        assertThat(s.status()).as(s.raw()).isEqualTo(200);
        assertThat(s.json().path("status").asString()).isEqualTo("WAITING_USER_CONFIRMATION");
        return new Waiting(jobId, draft);
    }

    // --------------------------------------------------------------------------------------------- tests

    /** H02 -> H07 -> H08 through the agent: draft, explicit confirmation, one reservation, manager approval. */
    @Test
    void confirmedDraftIsSubmittedOnceAndTheAssignedManagerApproves() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-29", "2026-12-31", 3);
        // a draft reserves nothing; the job view shows the pending draft and when the confirmation expires
        assertThat(balance(mary).path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        JsonNode view = job(mary, w.jobId());
        assertThat(view.path("status").asString()).isEqualTo("WAITING_USER_CONFIRMATION");
        assertThat(view.path("result").path("data").path("draftId").asString()).isEqualTo(w.draftId());
        assertThat(view.path("waitExpiresAt").isString()).isTrue();
        String events = api.stream("/api/v1/agent-jobs/" + w.jobId() + "/events", mary, null).raw();
        assertThat(events).contains("approval_required").contains("USER_CONFIRMATION");
        // a waiting job is not claimable
        assertThat(agent.claim().status()).isEqualTo(204);

        // nobody but Mary can confirm, and only the current draft version
        assertThat(confirm(helen, w.draftId(), w.version(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        Api.Response stale = confirm(mary, w.draftId(), w.version() + 3, UUID.randomUUID().toString());
        assertThat(stale.status()).isEqualTo(409);
        String key = UUID.randomUUID().toString();
        Api.Response confirmed = confirm(mary, w.draftId(), w.version(), key);
        assertThat(confirmed.status()).as(confirmed.raw()).isEqualTo(202);
        assertThat(confirmed.json().path("jobId").asString()).isEqualTo(w.jobId().toString());
        assertThat(status(w.jobId())).isEqualTo("RESUMING");
        assertThat(leaveStatus(w.draftId())).isEqualTo("DRAFT"); // confirming records the decision only
        // a replay of the same confirmation is idempotent
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);

        JsonNode resumed = claim(w.jobId());
        assertThat(resumed.path("resume").path("kind").asString()).isEqualTo("USER_CONFIRMATION");
        assertThat(resumed.path("resume").path("decision").asString()).isEqualTo("CONFIRMED");
        assertThat(resumed.path("resume").path("idempotencyKey").asString()).isEqualTo(key);
        String confirmationId = resumed.path("resume").path("approvalId").asString();
        // the confirmation can only be used with the key Mary confirmed with
        Api.Response wrongKey = finalizeLeave(resumed, w.draftId(), confirmationId, UUID.randomUUID().toString());
        assertThat(wrongKey.status()).isEqualTo(409);
        assertThat(wrongKey.errorCode()).isEqualTo("CONFIRMATION_MISMATCH");

        Api.Response submitted = finalizeLeave(resumed, w.draftId(), confirmationId, key);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        assertThat(submitted.json().path("status").asString()).isEqualTo("PENDING_APPROVAL");
        assertThat(submitted.json().path("workingDays").asInt()).isEqualTo(3);
        assertThat(submitted.json().path("replayed").asBoolean()).isFalse();
        // a repeated finalize (worker retry / crash after commit) replays and never reserves twice
        Api.Response again = finalizeLeave(resumed, w.draftId(), confirmationId, key);
        assertThat(again.json().path("replayed").asBoolean()).isTrue();
        assertThat(again.json().path("approvalId").asString()).isEqualTo(submitted.json().path("approvalId").asString());
        JsonNode reserved = balance(mary);
        assertThat(reserved.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt() + 3);
        assertThat(reserved.path("availableDays").asInt()).isEqualTo(before.path("availableDays").asInt() - 3);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'LEAVE_SUBMITTED' AND aggregate_id = :id")
                .param("id", UUID.fromString(w.draftId())).query(Integer.class).single()).isEqualTo(1);

        Api.Response waiting = suspend(resumed, "MANAGER_APPROVAL", w.draftId(), statusResult("WAITING_APPROVAL",
                w.draftId(), "PENDING_APPROVAL", "2026-12-29", "2026-12-31", 3));
        assertThat(waiting.status()).as(waiting.raw()).isEqualTo(200);
        assertThat(waiting.json().path("status").asString()).isEqualTo("WAITING_APPROVAL");
        // a WAITING_APPROVAL job does not count against Mary's active-job limit and cannot be claimed
        assertThat(agent.claim().status()).isEqualTo(204);

        JsonNode approval = approvalFor(helen, w.draftId());
        assertThat(approval).isNotNull();
        String approvalId = approval.path("id").asString();
        long approvalVersion = approval.path("version").asLong();
        Api.Response self = decide(mary, approvalId, "APPROVE", approvalVersion);
        assertThat(self.status()).isEqualTo(403);
        Api.Response notAssigned = decide(api.token("apex", "john"), approvalId, "APPROVE", approvalVersion);
        assertThat(notAssigned.status()).isEqualTo(403);
        assertThat(notAssigned.errorCode()).isEqualTo("NOT_ASSIGNED_APPROVER");
        assertThat(status(w.jobId())).isEqualTo("WAITING_APPROVAL");
        Api.Response approved = decide(helen, approvalId, "APPROVE", approvalVersion);
        assertThat(approved.status()).as(approved.raw()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("RESUMING");

        JsonNode decided = claim(w.jobId());
        assertThat(decided.path("resume").path("kind").asString()).isEqualTo("MANAGER_DECISION");
        assertThat(decided.path("resume").path("decision").asString()).isEqualTo("APPROVED");
        assertThat(decided.path("resume").path("approvalId").asString()).isEqualTo(approvalId);
        // the agent cannot report a decision that did not happen; the rejected result is never stored - the job
        // reports the real outcome, rendered by Spring from the decided request
        Api.Response wrong = complete(decided, statusResult("COMPLETED", w.draftId(), "REJECTED", "2026-12-29",
                "2026-12-31", 3));
        assertThat(wrong.status()).isEqualTo(422);
        assertThat(status(w.jobId())).isEqualTo("SUCCEEDED");
        JsonNode finalView = job(mary, w.jobId());
        assertThat(finalView.path("result").path("status").asString()).isEqualTo("COMPLETED");
        assertThat(finalView.path("result").path("data").path("status").asString()).isEqualTo("APPROVED");
        assertThat(finalView.path("result").path("message").asString()).contains("經理已批核");
        JsonNode after = balance(mary);
        assertThat(after.path("approvedDays").asInt()).isEqualTo(before.path("approvedDays").asInt() + 3);
        assertThat(after.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        assertThat(after.path("availableDays").asInt()).isEqualTo(before.path("availableDays").asInt() - 3);
        assertThat(leaveStatus(w.draftId())).isEqualTo("APPROVED");
    }

    /** E2E-11: the manager rejects; the reserved days come back and the job completes with the decision. */
    @Test
    void rejectionReleasesTheReservationAndCompletesTheJob() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-21", "2026-12-22", 2);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(w.jobId());
        String confirmationId = resumed.path("resume").path("approvalId").asString();
        assertThat(finalizeLeave(resumed, w.draftId(), confirmationId, key).status()).isEqualTo(200);
        // the manager decides before the worker paused (race): the pause turns into an immediate resume
        JsonNode approval = approvalFor(helen, w.draftId());
        assertThat(decide(helen, approval.path("id").asString(), "REJECT", approval.path("version").asLong()).status())
                .isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("RUNNING");
        Api.Response s = suspend(resumed, "MANAGER_APPROVAL", w.draftId(), statusResult("WAITING_APPROVAL",
                w.draftId(), "PENDING_APPROVAL", "2026-12-21", "2026-12-22", 2));
        assertThat(s.status()).as(s.raw()).isEqualTo(200);
        assertThat(s.json().path("status").asString()).isEqualTo("RESUMING");
        JsonNode decided = claim(w.jobId());
        assertThat(decided.path("resume").path("decision").asString()).isEqualTo("REJECTED");
        Api.Response done = complete(decided, statusResult("COMPLETED", w.draftId(), "REJECTED", "2026-12-21",
                "2026-12-22", 2));
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("SUCCEEDED");
        JsonNode after = balance(mary);
        assertThat(after.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        assertThat(after.path("availableDays").asInt()).isEqualTo(before.path("availableDays").asInt());
        assertThat(job(mary, w.jobId()).path("result").path("data").path("status").asString()).isEqualTo("REJECTED");
    }

    /** Fabricated facts, a missing confirmation and WAITING via /complete are all refused (fail closed). */
    @Test
    void pausesAndSubmissionsWithoutVerifiedFactsOrAConfirmationAreRefused() {
        UUID jobId = create(mary, "LEAVE_APPLICATION", "幫我申請 2026-12-17 至 2026-12-18");
        JsonNode claim = claim(jobId);
        JsonNode draft = prepareDraft(claim, "2026-12-17", "2026-12-18");
        String draftId = draft.path("draftId").asString();
        // the same dates again return the same draft; other dates are a conflict
        assertThat(prepareDraft(claim, "2026-12-17", "2026-12-18").path("draftId").asString()).isEqualTo(draftId);
        AgentApi.Rpc other = agent.callTool(claim.path("delegationToken").asString(), "prepare_leave_draft",
                Map.of("leaveType", "ANNUAL", "startDate", "2026-12-15", "endDate", "2026-12-15"));
        assertThat(other.toolError()).isTrue();
        // no finalize before the employee confirmed
        Api.Response early = finalizeLeave(claim, draftId, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.errorCode()).isEqualTo("CONFIRMATION_MISMATCH");
        // a waiting status cannot be stored as a final result
        Api.Response viaComplete = complete(claim, draftResult(draft, 2));
        assertThat(viaComplete.status()).isEqualTo(422);
        assertThat(status(jobId)).isEqualTo("FAILED");

        UUID second = create(mary, "LEAVE_APPLICATION", "幫我申請 2026-12-17 至 2026-12-18");
        JsonNode claim2 = claim(second);
        JsonNode draft2 = prepareDraft(claim2, "2026-12-17", "2026-12-18");
        Api.Response inflated = suspend(claim2, "USER_CONFIRMATION", draft2.path("draftId").asString(),
                draftResult(draft2, 1));
        assertThat(inflated.status()).isEqualTo(422);
        assertThat(inflated.errorCode()).isEqualTo("RESULT_VALIDATION_FAILED");
        assertThat(status(second)).isEqualTo("FAILED");
        // nothing was reserved by any of this, and no orphan draft is left behind: the failed jobs' drafts are
        // cancelled
        assertThat(jdbc.sql("""
                SELECT count(*) FROM leave_requests WHERE agent_job_id IN (:a, :b)
                   AND status = 'CANCELLED' AND decision_reason = 'AGENT_JOB_FAILED' AND submitted_at IS NULL
                """).param("a", jobId).param("b", second).query(Integer.class).single()).isEqualTo(2);
    }

    /** A balance job has no leave:draft scope: the MCP server refuses prepare_leave_draft. */
    @Test
    void aBalanceJobCannotCreateADraft() {
        UUID jobId = create(mary, "LEAVE_BALANCE", "幫我申請 2026-12-10 至 2026-12-11");
        JsonNode claim = claim(jobId);
        assertThat(claim.path("scopes").toString()).doesNotContain("leave:draft");
        AgentApi.Rpc rpc = agent.callTool(claim.path("delegationToken").asString(), "prepare_leave_draft",
                Map.of("leaveType", "ANNUAL", "startDate", "2026-12-10", "endDate", "2026-12-11"));
        assertThat(rpc.toolError()).as(rpc.raw()).isTrue();
        assertThat(rpc.toolErrorCode()).isEqualTo("SCOPE_DENIED");
        assertThat(jdbc.sql("SELECT count(*) FROM leave_requests WHERE agent_job_id = :j").param("j", jobId)
                .query(Integer.class).single()).isZero();
    }

    /** The confirmation window ends: the job expires, the draft is cancelled, a late confirmation is refused. */
    @Test
    void anUnconfirmedDraftExpires() {
        Waiting w = waitingForConfirmation("2026-12-10", "2026-12-11", 2);
        jdbc.sql("UPDATE agent_jobs SET wait_expires_at = now() - interval '1 minute' WHERE id = :id") // test-only
                .param("id", w.jobId()).update();
        assertThat(agentLeave.expireConfirmations()).isGreaterThanOrEqualTo(1);
        assertThat(status(w.jobId())).isEqualTo("EXPIRED");
        assertThat(leaveStatus(w.draftId())).isEqualTo("CANCELLED");
        assertThat(job(mary, w.jobId()).path("errorCode").asString()).isEqualTo("CONFIRMATION_EXPIRED");
        Api.Response late = confirm(mary, w.draftId(), w.version(), UUID.randomUUID().toString());
        assertThat(late.status()).isEqualTo(409);
    }

    /** Cancelling: a waiting draft job cancels its draft; a submitted request is cancelled via the leave API. */
    @Test
    void cancellingReleasesEverythingExactlyOnce() {
        Waiting w = waitingForConfirmation("2026-12-10", "2026-12-10", 1);
        Api.Response cancelled = api.post("/api/v1/agent-jobs/" + w.jobId() + "/cancel", mary, "{}");
        assertThat(cancelled.status()).as(cancelled.raw()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("CANCELLED");
        assertThat(leaveStatus(w.draftId())).isEqualTo("CANCELLED");
        assertThat(confirm(mary, w.draftId(), w.version(), UUID.randomUUID().toString()).status()).isEqualTo(409);

        JsonNode before = balance(mary);
        Waiting w2 = waitingForConfirmation("2026-12-14", "2026-12-14", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w2.draftId(), w2.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(w2.jobId());
        assertThat(finalizeLeave(resumed, w2.draftId(), resumed.path("resume").path("approvalId").asString(), key)
                .status()).isEqualTo(200);
        assertThat(suspend(resumed, "MANAGER_APPROVAL", w2.draftId(), statusResult("WAITING_APPROVAL", w2.draftId(),
                "PENDING_APPROVAL", "2026-12-14", "2026-12-14", 1)).status()).isEqualTo(200);
        assertThat(balance(mary).path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt() + 1);
        Api.Response jobCancel = api.post("/api/v1/agent-jobs/" + w2.jobId() + "/cancel", mary, "{}");
        assertThat(jobCancel.status()).isEqualTo(409);
        assertThat(jobCancel.errorCode()).isEqualTo("CANCEL_LEAVE_REQUEST_INSTEAD");
        long version = jdbc.sql("SELECT version FROM leave_requests WHERE id = :id")
                .param("id", UUID.fromString(w2.draftId())).query(Long.class).single();
        Api.Response leaveCancel = api.post("/api/v1/hr/leave-requests/" + w2.draftId() + "/cancel", mary,
                Api.json(Map.of("version", version)));
        assertThat(leaveCancel.status()).as(leaveCancel.raw()).isEqualTo(200);
        assertThat(status(w2.jobId())).isEqualTo("CANCELLED");
        assertThat(balance(mary).path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
    }

    /** The manager never decides: the approval expires, the reservation is released, the job ends EXPIRED. */
    @Test
    void anUndecidedApprovalExpiresTheJob() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-15", "2026-12-15", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(w.jobId());
        assertThat(finalizeLeave(resumed, w.draftId(), resumed.path("resume").path("approvalId").asString(), key)
                .status()).isEqualTo(200);
        assertThat(suspend(resumed, "MANAGER_APPROVAL", w.draftId(), statusResult("WAITING_APPROVAL", w.draftId(),
                "PENDING_APPROVAL", "2026-12-15", "2026-12-15", 1)).status()).isEqualTo(200);
        jdbc.sql("""
                UPDATE approval_requests SET expires_at = now() - interval '1 minute'
                 WHERE resource_type = 'LEAVE_REQUEST' AND resource_id = :r AND status = 'PENDING'
                """).param("r", UUID.fromString(w.draftId())).update(); // test-only: fast-forward the deadline
        approvalService.expireOverdue();
        assertThat(status(w.jobId())).isEqualTo("EXPIRED");
        assertThat(job(mary, w.jobId()).path("errorCode").asString()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(leaveStatus(w.draftId())).isEqualTo("CANCELLED");
        assertThat(balance(mary).path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
    }

    /**
     * Review /I5: the worker fails after the employee confirmed but before the submission. The confirmed
     * draft is cancelled (nothing reserved) instead of staying a DRAFT nobody can confirm again; a second
     * confirmation and a cross-tenant confirmation are refused.
     */
    @Test
    void aFailureAfterTheConfirmationNeverStrandsTheDraft() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-03", "2026-12-04", 2);
        assertThat(confirm(api.token("nova", "jack"), w.draftId(), w.version(), UUID.randomUUID().toString())
                .status()).isEqualTo(404);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);
        Api.Response second = confirm(mary, w.draftId(), w.version(), UUID.randomUUID().toString());
        assertThat(second.status()).isEqualTo(409);
        JsonNode resumed = claim(w.jobId());
        Map<String, Object> fail = AgentApi.lease(resumed);
        fail.put("errorCode", "TOOL_FAILED");
        Api.Response failed = agent.internal("/internal/v1/jobs/" + w.jobId() + "/fail", fail);
        assertThat(failed.status()).as(failed.raw()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("FAILED");
        assertThat(leaveStatus(w.draftId())).isEqualTo("CANCELLED");
        // the stale execution cannot submit any more, and nothing was reserved
        Api.Response late = finalizeLeave(resumed, w.draftId(), resumed.path("resume").path("approvalId").asString(),
                key);
        assertThat(late.status()).isEqualTo(409);
        assertThat(late.errorCode()).isEqualTo("LEASE_LOST");
        assertThat(balance(mary).path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        assertThat(job(mary, w.jobId()).path("errorCode").asString()).isEqualTo("TOOL_FAILED");
    }

    /**
     * the worker fails after the submission. The job does not report FAILED next to a live request:
     * it waits for the manager again (Spring-rendered pending result), and when the resumed execution cannot
     * continue either (checkpoint lost) the job reports the decided outcome. Days are deducted exactly once.
     */
    @Test
    void aFailureAfterTheSubmissionStillFollowsTheManagersDecision() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-09", "2026-12-09", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(w.jobId());
        assertThat(finalizeLeave(resumed, w.draftId(), resumed.path("resume").path("approvalId").asString(), key)
                .status()).isEqualTo(200);
        Map<String, Object> fail = AgentApi.lease(resumed);
        fail.put("errorCode", "AGENT_INTERNAL_ERROR");
        assertThat(agent.internal("/internal/v1/jobs/" + w.jobId() + "/fail", fail).status()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("WAITING_APPROVAL");
        JsonNode view = job(mary, w.jobId());
        assertThat(view.path("errorCode").isNull()).isTrue();
        assertThat(view.path("result").path("status").asString()).isEqualTo("WAITING_APPROVAL");
        assertThat(view.path("result").path("data").path("requestId").asString()).isEqualTo(w.draftId());
        assertThat(view.path("result").path("data").path("status").asString()).isEqualTo("PENDING_APPROVAL");
        assertThat(leaveStatus(w.draftId())).isEqualTo("PENDING_APPROVAL");

        JsonNode approval = approvalFor(helen, w.draftId());
        assertThat(decide(helen, approval.path("id").asString(), "APPROVE", approval.path("version").asLong())
                .status()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("RESUMING");
        JsonNode decided = claim(w.jobId());
        Map<String, Object> lost = AgentApi.lease(decided);
        lost.put("errorCode", "CHECKPOINT_MISSING");
        assertThat(agent.internal("/internal/v1/jobs/" + w.jobId() + "/fail", lost).status()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("SUCCEEDED");
        JsonNode done = job(mary, w.jobId());
        assertThat(done.path("result").path("status").asString()).isEqualTo("COMPLETED");
        assertThat(done.path("result").path("data").path("status").asString()).isEqualTo("APPROVED");
        JsonNode after = balance(mary);
        assertThat(after.path("approvedDays").asInt()).isEqualTo(before.path("approvedDays").asInt() + 1);
        assertThat(after.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'LEAVE_SUBMITTED' AND aggregate_id = :id")
                .param("id", UUID.fromString(w.draftId())).query(Integer.class).single()).isEqualTo(1);
    }

    /**
     * Re-review R3: finalize committed but its response was lost, the job was parked for the manager by the
     * reconciliation, and the resumed run re-executes the submit node. Finalize then only replays the decided
     * request; it never submits or reserves again, and the job finishes with the worker's verified result.
     */
    @Test
    void aSubmitReRunAfterTheManagersDecisionOnlyReplays() {
        JsonNode before = balance(mary);
        Waiting w = waitingForConfirmation("2026-12-01", "2026-12-01", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, w.draftId(), w.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(w.jobId());
        String confirmationId = resumed.path("resume").path("approvalId").asString();
        assertThat(finalizeLeave(resumed, w.draftId(), confirmationId, key).status()).isEqualTo(200);
        Map<String, Object> fail = AgentApi.lease(resumed);
        fail.put("errorCode", "TOOL_FAILED"); // the worker never saw the finalize response
        assertThat(agent.internal("/internal/v1/jobs/" + w.jobId() + "/fail", fail).status()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("WAITING_APPROVAL");
        JsonNode approval = approvalFor(helen, w.draftId());
        assertThat(decide(helen, approval.path("id").asString(), "APPROVE", approval.path("version").asLong())
                .status()).isEqualTo(200);

        JsonNode decided = claim(w.jobId());
        assertThat(decided.path("resume").path("kind").asString()).isEqualTo("MANAGER_DECISION");
        // a MANAGER_DECISION execution can neither use another key nor submit anything
        assertThat(finalizeLeave(decided, w.draftId(), confirmationId, UUID.randomUUID().toString()).errorCode())
                .isEqualTo("CONFIRMATION_MISMATCH");
        Api.Response replay = finalizeLeave(decided, w.draftId(), confirmationId, key);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.json().path("status").asString()).isEqualTo("APPROVED");
        assertThat(replay.json().path("replayed").asBoolean()).isTrue();
        Api.Response done = complete(decided, statusResult("COMPLETED", w.draftId(), "APPROVED", "2026-12-01",
                "2026-12-01", 1));
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(status(w.jobId())).isEqualTo("SUCCEEDED");
        JsonNode after = balance(mary);
        assertThat(after.path("approvedDays").asInt()).isEqualTo(before.path("approvedDays").asInt() + 1);
        assertThat(after.path("reservedDays").asInt()).isEqualTo(before.path("reservedDays").asInt());
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'LEAVE_SUBMITTED' AND aggregate_id = :id")
                .param("id", UUID.fromString(w.draftId())).query(Integer.class).single()).isEqualTo(1);
    }

    /**
     * Re-review R1: the failure commits before its reconciliation. If the reconciliation never ran (crash in
     * between), the sweep repairs the divergence: a submitted request gets its job back, a draft is cancelled,
     * and a revoked actor's job is never revived.
     */
    @Test
    void theSweepRepairsAFailureWhoseReconciliationNeverRan() {
        Waiting submitted = waitingForConfirmation("2026-12-02", "2026-12-02", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, submitted.draftId(), submitted.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(submitted.jobId());
        assertThat(finalizeLeave(resumed, submitted.draftId(), resumed.path("resume").path("approvalId").asString(),
                key).status()).isEqualTo(200);
        strand(submitted.jobId(), "AGENT_INTERNAL_ERROR");

        UUID draftJob = create(mary, "LEAVE_APPLICATION", "幫我申請 2026-12-16 至 2026-12-16");
        String draftId = prepareDraft(claim(draftJob), "2026-12-16", "2026-12-16").path("draftId").asString();
        strand(draftJob, "TOOL_FAILED");

        // still within the settle time of the in-line reconciliation: untouched
        agentLeave.reconcileStranded(3600);
        assertThat(status(submitted.jobId())).isEqualTo("FAILED");
        assertThat(leaveStatus(draftId)).isEqualTo("DRAFT");

        jdbc.sql("UPDATE agent_jobs SET error_code = 'ACTOR_NOT_AUTHORIZED' WHERE id = :id")
                .param("id", submitted.jobId()).update();
        agentLeave.reconcileStranded(0);
        assertThat(status(submitted.jobId())).as("a revoked actor's job is not revived").isEqualTo("FAILED");
        assertThat(leaveStatus(draftId)).isEqualTo("CANCELLED");

        jdbc.sql("UPDATE agent_jobs SET error_code = 'AGENT_INTERNAL_ERROR' WHERE id = :id")
                .param("id", submitted.jobId()).update();
        agentLeave.reconcileStranded(0);
        assertThat(status(submitted.jobId())).isEqualTo("WAITING_APPROVAL");
        assertThat(job(mary, submitted.jobId()).path("result").path("data").path("status").asString())
                .isEqualTo("PENDING_APPROVAL");
        // idempotent: a second sweep changes nothing
        agentLeave.reconcileStranded(0);
        assertThat(status(submitted.jobId())).isEqualTo("WAITING_APPROVAL");
        assertThat(leaveStatus(submitted.draftId())).isEqualTo("PENDING_APPROVAL");
        // clean up the pending request so later tests see Mary's usual balance
        JsonNode approval = approvalFor(helen, submitted.draftId());
        assertThat(decide(helen, approval.path("id").asString(), "REJECT", approval.path("version").asLong())
                .status()).isEqualTo(200);
    }

    /**
     * Re-review R8: a stranded job whose reconciliation keeps failing must not be retried in every sweep (100 of
     * them would starve newer ones). It is skipped for an hour and repaired once the cause is gone.
     */
    @Test
    void aJobTheSweepCannotRepairIsCooledDownInsteadOfRetriedEveryRun() throws Exception {
        // LeaveApprovalFlowIT may approve Mary's December 7-8 request in the shared database.
        Waiting submitted = waitingForConfirmation("2026-11-30", "2026-11-30", 1);
        String key = UUID.randomUUID().toString();
        assertThat(confirm(mary, submitted.draftId(), submitted.version(), key).status()).isEqualTo(202);
        JsonNode resumed = claim(submitted.jobId());
        assertThat(finalizeLeave(resumed, submitted.draftId(), resumed.path("resume").path("approvalId").asString(),
                key).status()).isEqualTo(200);
        strand(submitted.jobId(), "AGENT_INTERNAL_ERROR");

        // TEST-ONLY fault injection (owner role): every UPDATE of this one job row fails
        try (Connection owner = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement st = owner.createStatement()) {
            st.execute("""
                    CREATE OR REPLACE FUNCTION test_only_fail_job_update() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'TEST-ONLY injected failure'; END $$""");
            st.execute("CREATE TRIGGER test_only_fail_job_update BEFORE UPDATE ON agent_jobs FOR EACH ROW WHEN (OLD.id = '"
                    + submitted.jobId() + "') EXECUTE FUNCTION test_only_fail_job_update()");
            try {
                agentLeave.reconcileStranded(0);
                assertThat(status(submitted.jobId())).isEqualTo("FAILED");
            } finally {
                st.execute("DROP TRIGGER test_only_fail_job_update ON agent_jobs");
                st.execute("DROP FUNCTION test_only_fail_job_update()");
            }
        }
        agentLeave.reconcileStranded(0);
        assertThat(status(submitted.jobId())).as("cooled down: not retried in the next run").isEqualTo("FAILED");

        agentLeave.clearSweepCoolDownForTest();
        agentLeave.reconcileStranded(0);
        assertThat(status(submitted.jobId())).isEqualTo("WAITING_APPROVAL");
        JsonNode approval = approvalFor(helen, submitted.draftId());
        assertThat(decide(helen, approval.path("id").asString(), "REJECT", approval.path("version").asLong())
                .status()).isEqualTo(200);
    }

    /**
     * Simulates a failure whose in-line reconciliation never ran (the process died right after the commit). 30 s
     * old: older than the explicit sweeps below, younger than the scheduled sweep's 60 s settle time.
     */
    private void strand(UUID jobId, String errorCode) {
        assertThat(jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = :c, lease_token = NULL, lease_until = NULL,
                       pending_result_json = NULL, wait_kind = NULL, wait_resource_id = NULL, wait_expires_at = NULL,
                       resume_json = NULL, completed_at = now() - interval '30 seconds', updated_at = now()
                 WHERE id = :id AND status = 'RUNNING'
                """).param("c", errorCode).param("id", jobId).update()).isEqualTo(1);
    }

    /**: once the job created a draft, a final answer that hides it is refused. */
    @Test
    void aJobWithADraftCannotFinishWithAnUnrelatedAnswer() {
        UUID jobId = create(mary, "LEAVE_APPLICATION", "幫我申請 2026-12-24 至 2026-12-24");
        JsonNode claim = claim(jobId);
        String draftId = prepareDraft(claim, "2026-12-24", "2026-12-24").path("draftId").asString();
        Api.Response r = complete(claim, result("UNSUPPORTED", "我目前可以協助查詢你本人的年假餘額。", null));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.raw()).contains("LEAVE_IN_PROGRESS");
        assertThat(status(jobId)).isEqualTo("FAILED");
        assertThat(leaveStatus(draftId)).isEqualTo("CANCELLED");
    }

    /**: the employee cancels the draft while the worker is still running; the job ends CANCELLED. */
    @Test
    void cancellingADraftStopsTheRunningExecution() {
        UUID jobId = create(mary, "LEAVE_APPLICATION", "幫我申請 2026-12-23 至 2026-12-23");
        JsonNode claim = claim(jobId);
        JsonNode draft = prepareDraft(claim, "2026-12-23", "2026-12-23");
        Api.Response cancel = api.post("/api/v1/hr/leave-requests/" + draft.path("draftId").asString() + "/cancel",
                mary, Api.json(Map.of("version", draft.path("draftVersion").asLong())));
        assertThat(cancel.status()).as(cancel.raw()).isEqualTo(200);
        assertThat(status(jobId)).isEqualTo("CANCELLED");
        Api.Response s = suspend(claim, "USER_CONFIRMATION", draft.path("draftId").asString(), draftResult(draft, 1));
        assertThat(s.status()).isEqualTo(409);
        assertThat(s.errorCode()).isEqualTo("LEASE_LOST");
        assertThat(status(jobId)).isEqualTo("CANCELLED");
    }
}
