package com.peoplemind.ai.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.mcp.security.DelegationTokenService;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.AgentApi;
import com.peoplemind.ai.support.Api;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * exit criterion at the MCP layer: the agent reads the requesting user's own leave balance through MCP
 * with an execution-bound delegation token, and cannot reach another user's private data - not by passing an
 * identity argument, not with another user's request id, not with a stale or finished execution, and not with a
 * token whose scope does not cover the tool.
 */
class McpToolsIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DelegationTokenService tokens;

    AgentApi agent;
    Api api;

    @BeforeEach
    void setUp() {
        agent = new AgentApi(port);
        api = agent.api();
        jdbc.sql("""
                UPDATE agent_jobs SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL, completed_at = now()
                 WHERE job_type IN ('HR_AGENT', 'REPORT_AGENT')
                   AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL')
                """).update();
    }

    JsonNode startJob(String tenant, String user) {
        Api.Response created = agent.createJob(api.token(tenant, user), "LEAVE_BALANCE", "我今年仲有幾多日年假?");
        assertThat(created.status()).as(created.raw()).isEqualTo(202);
        Api.Response claim = agent.claim();
        assertThat(claim.status()).as(claim.raw()).isEqualTo(200);
        assertThat(claim.json().path("jobId").asString()).isEqualTo(created.json().path("jobId").asString());
        return claim.json();
    }

    static String token(JsonNode claim) {
        return claim.path("delegationToken").asString();
    }

    @Test
    void toolsListPublishesTheReadAndDraftToolsOnly() {
        JsonNode claim = startJob("apex", "david");
        AgentApi.Rpc list = agent.mcp("Bearer " + token(claim), "tools/list", Map.of());
        assertThat(list.status()).as(list.raw()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        list.result().path("tools").forEach(t -> names.add(t.path("name").asString()));
        assertThat(names).as(list.raw()).containsExactlyInAnyOrder("get_leave_balance", "get_leave_status", "get_leave_policy",
                "validate_leave_request", "search_knowledge", "prepare_leave_draft", "get_department_statistics",
                "get_report_status", "prepare_report_draft");
        assertThat(names).doesNotContain("approve_leave", "submit_leave", "finalize_report", "approve_report",
                "publish_report");
        // the report tools are listed for every job but an HR job's token has no report scope
        assertThat(agent.callTool(token(claim), "get_department_statistics", Map.of("period", "2026-10"))
                .toolErrorCode()).isEqualTo("SCOPE_DENIED");
        assertThat(agent.callTool(token(claim), "get_report_status", Map.of("reportId", UUID.randomUUID().toString()))
                .toolErrorCode()).isEqualTo("SCOPE_DENIED");
        // the published schemas forbid extra (identity) arguments
        list.result().path("tools").forEach(t -> assertThat(t.path("inputSchema").path("additionalProperties")
                .asBoolean(true)).as(t.path("name").asString()).isFalse());
        assertThat(list.raw()).doesNotContain("sse-event.schema.json");
    }

    @Test
    void agentReadsTheRequestersOwnBalanceThroughMcp() {
        JsonNode claim = startJob("apex", "david");
        JsonNode rest = api.get("/api/v1/hr/leave-balances/me?year=2026", api.token("apex", "david")).json();
        AgentApi.Rpc r = agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.toolError()).as(r.raw()).isFalse();
        JsonNode s = r.structured();
        assertThat(s.path("availableDays").asInt()).isEqualTo(rest.path("availableDays").asInt());
        assertThat(s.path("entitlementDays").asInt()).isEqualTo(rest.path("entitlementDays").asInt());
        assertThat(s.path("balanceVersion").asLong()).isEqualTo(rest.path("version").asLong());

        // policy and validation tools use the same services as the REST API
        AgentApi.Rpc policy = agent.callTool(token(claim), "get_leave_policy", Map.of("leaveType", "ANNUAL"));
        assertThat(policy.toolError()).as(policy.raw()).isFalse();
        assertThat(policy.structured().path("facts").path("timezone").asString()).isEqualTo("Asia/Hong_Kong");
        AgentApi.Rpc validate = agent.callTool(token(claim), "validate_leave_request",
                Map.of("leaveType", "ANNUAL", "startDate", "2026-11-20", "endDate", "2026-11-20"));
        assertThat(validate.toolError()).as(validate.raw()).isFalse();
        assertThat(validate.structured().path("violations").toString()).contains("PAST_DATE");

        // events and audit: tool name and outcome only, never arguments or results
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_logs WHERE action = 'MCP_TOOL_CALL' AND resource_id = :j
                   AND result = 'SUCCESS' AND actor_type = 'AGENT'
                """).param("j", UUID.fromString(claim.path("jobId").asString())).query(Integer.class).single())
                .isEqualTo(3);
        String details = jdbc.sql("SELECT string_agg(details::text, ' ') FROM audit_logs WHERE action = 'MCP_TOOL_CALL'"
                        + " AND resource_id = :j").param("j", UUID.fromString(claim.path("jobId").asString()))
                .query(String.class).single();
        assertThat(details).doesNotContain("availableDays").doesNotContain("2026-11-20");
    }

    @Test
    void identityArgumentsAreRejectedNotIgnored() {
        JsonNode claim = startJob("apex", "david");
        UUID otherUser = jdbc.sql("SELECT id FROM users WHERE username = 'peter' LIMIT 1").query(UUID.class).single();
        for (Map<String, Object> args : List.of(
                Map.<String, Object>of("year", 2026, "userId", otherUser.toString()),
                Map.<String, Object>of("year", 2026, "employee_id", otherUser.toString()),
                Map.<String, Object>of("year", 2026, "TenantId", UUID.randomUUID().toString()),
                Map.<String, Object>of("year", 2026, "filter", Map.of("role", "HR_MANAGER")))) {
            AgentApi.Rpc r = agent.callTool(token(claim), "get_leave_balance", args);
            assertThat(r.toolError()).as(args.toString()).isTrue();
            assertThat(r.toolErrorCode()).isEqualTo("IDENTITY_FIELD_REJECTED");
            assertThat(r.raw()).doesNotContain("availableDays");
        }
        AgentApi.Rpc extra = agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026, "all", true));
        assertThat(extra.toolErrorCode()).isEqualTo("INVALID_ARGUMENTS");
        AgentApi.Rpc range = agent.callTool(token(claim), "get_leave_balance", Map.of("year", 1999));
        assertThat(range.toolErrorCode()).isEqualTo("INVALID_ARGUMENTS");
    }

    @Test
    void anotherUsersLeaveRequestIsIndistinguishableFromAMissingOne() {
        JsonNode claim = startJob("apex", "david");
        UUID davidEmployee = jdbc.sql("SELECT e.id FROM employees e JOIN users u ON u.id = e.user_id"
                + " WHERE u.username = 'david' AND e.tenant_id = u.tenant_id LIMIT 1").query(UUID.class).single();
        UUID colleague = jdbc.sql("""
                SELECT lr.id FROM leave_requests lr JOIN tenants t ON t.id = lr.tenant_id
                 WHERE t.code = 'apex' AND lr.employee_id <> :e AND lr.status = 'APPROVED' LIMIT 1
                """).param("e", davidEmployee).query(UUID.class).single();
        UUID otherTenant = jdbc.sql("""
                SELECT lr.id FROM leave_requests lr JOIN tenants t ON t.id = lr.tenant_id
                 WHERE t.code = 'nova' LIMIT 1
                """).query(UUID.class).single();
        for (UUID id : List.of(colleague, otherTenant, UUID.randomUUID())) {
            AgentApi.Rpc r = agent.callTool(token(claim), "get_leave_status", Map.of("requestId", id.toString()));
            assertThat(r.toolError()).isTrue();
            assertThat(r.toolErrorCode()).isEqualTo("NOT_FOUND");
        }

        // the requester's own draft is visible
        Api.Response draft = api.post("/api/v1/hr/leave-drafts", api.token("apex", "david"),
                Api.json(Map.of("leaveType", "ANNUAL", "startDate", "2026-12-16", "endDate", "2026-12-16")));
        assertThat(draft.status()).as(draft.raw()).isEqualTo(201);
        String draftId = draft.json().path("id").asString();
        try {
            AgentApi.Rpc own = agent.callTool(token(claim), "get_leave_status", Map.of("requestId", draftId));
            assertThat(own.toolError()).as(own.raw()).isFalse();
            assertThat(own.structured().path("status").asString()).isEqualTo("DRAFT");
            assertThat(own.structured().path("requestedDays").asInt()).isEqualTo(1);
        } finally {
            api.post("/api/v1/hr/leave-requests/" + draftId + "/cancel", api.token("apex", "david"),
                    Api.json(Map.of("version", draft.json().path("version").asLong())));
        }
    }

    @Test
    void tokenIsBoundToTheRunningExecution() {
        JsonNode claim = startJob("apex", "david");
        UUID jobId = UUID.fromString(claim.path("jobId").asString());
        UUID tenant = UUID.fromString(claim.path("tenantId").asString());
        UUID actor = UUID.fromString(claim.path("actorId").asString());
        long exv = claim.path("executionVersion").asLong();

        // a correctly signed token of an older execution, without exv, or for another actor is useless
        String stale = tokens.issue(jobId, tenant, actor, exv - 1, List.of("mcp:tools", "hr:read")).token();
        String noExv = tokens.issue(jobId, tenant, actor, List.of("mcp:tools", "hr:read")).token();
        UUID peter = jdbc.sql("SELECT id FROM users WHERE username = 'peter' LIMIT 1").query(UUID.class).single();
        String otherActor = tokens.issue(jobId, tenant, peter, exv, List.of("mcp:tools", "hr:read")).token();
        for (String t : List.of(stale, noExv, otherActor)) {
            AgentApi.Rpc r = agent.callTool(t, "get_leave_balance", Map.of("year", 2026));
            assertThat(r.toolErrorCode()).isEqualTo("JOB_NOT_RUNNING");
        }

        // the scope must cover the tool
        String knowledgeOnly = tokens.issue(jobId, tenant, actor, exv, List.of("mcp:tools", "knowledge:read")).token();
        assertThat(agent.callTool(knowledgeOnly, "get_leave_balance", Map.of("year", 2026)).toolErrorCode())
                .isEqualTo("SCOPE_DENIED");

        // after cancel the real token stops working immediately (before it expires)
        assertThat(agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026)).toolError()).isFalse();
        api.post("/api/v1/agent-jobs/" + jobId + "/cancel", api.token("apex", "david"), "{}");
        assertThat(agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026)).toolErrorCode())
                .isEqualTo("JOB_NOT_RUNNING");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'MCP_TOOL_CALL' AND resource_id = :j"
                        + " AND result = 'DENIED'").param("j", jobId).query(Integer.class).single())
                .isGreaterThanOrEqualTo(5);
    }

    @Test
    void transportRejectsMissingAndUserTokens() {
        assertThat(agent.mcp(null, "tools/list", Map.of()).status()).isEqualTo(401);
        // a normal user access token has the wrong audience for MCP
        assertThat(agent.mcp("Bearer " + api.token("apex", "david"), "tools/list", Map.of()).status())
                .isEqualTo(401);
        // and a delegation token is useless on the user API
        JsonNode claim = startJob("apex", "david");
        assertThat(api.get("/api/v1/hr/leave-balances/me?year=2026", token(claim)).status()).isEqualTo(401);
    }

    @Test
    void toolBudgetStopsARunawayRun() {
        JsonNode claim = startJob("apex", "david");
        for (int i = 0; i < 12; i++) {
            assertThat(agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026)).toolError())
                    .as("call " + (i + 1)).isFalse();
        }
        AgentApi.Rpc over = agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026));
        assertThat(over.toolErrorCode()).isEqualTo("TOOL_LIMIT_EXCEEDED");
        JsonNode job = api.get("/api/v1/agent-jobs/" + claim.path("jobId").asString(), api.token("apex", "david"))
                .json();
        assertThat(job.path("status").asString()).isEqualTo("FAILED");
        assertThat(job.path("errorCode").asString()).isEqualTo("TOOL_LIMIT_EXCEEDED");
    }

    @Test
    void novaEmployeeSeesOnlyNovaData() {
        JsonNode claim = startJob("nova", "jack");
        JsonNode rest = api.get("/api/v1/hr/leave-balances/me?year=2026", api.token("nova", "jack")).json();
        AgentApi.Rpc r = agent.callTool(token(claim), "get_leave_balance", Map.of("year", 2026));
        assertThat(r.toolError()).as(r.raw()).isFalse();
        assertThat(r.structured().path("entitlementDays").asInt()).isEqualTo(rest.path("entitlementDays").asInt());
        AgentApi.Rpc kb = agent.callTool(token(claim), "search_knowledge", Map.of("query", "annual leave policy"));
        assertThat(kb.toolError()).as(kb.raw()).isFalse();
        UUID nova = jdbc.sql("SELECT id FROM tenants WHERE code = 'nova'").query(UUID.class).single();
        for (JsonNode c : kb.structured().path("citations")) {
            UUID doc = UUID.fromString(c.path("documentId").asString());
            assertThat(jdbc.sql("SELECT tenant_id FROM documents WHERE id = :d").param("d", doc)
                    .query(UUID.class).single()).isEqualTo(nova);
        }
    }
}
