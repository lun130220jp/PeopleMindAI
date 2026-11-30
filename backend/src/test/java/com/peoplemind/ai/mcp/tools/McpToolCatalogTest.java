package com.peoplemind.ai.mcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.job.JobType;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Tool contract loading, scope mapping and the identity-argument guard. */
class McpToolCatalogTest {

    final ContractSchemas schemas = new ContractSchemas();
    final McpToolCatalog catalog = new McpToolCatalog(schemas);
    final JsonMapper json = schemas.mapper();

    @Test
    void milestoneFourToSixToolsAreExactlyTheImplementedOnes() {
        assertThat(catalog.names()).isEqualTo(PeopleMindMcpTools.TOOLS);
        assertThat(PeopleMindMcpTools.TOOLS).containsAll(PeopleMindMcpTools.M4_TOOLS).contains("prepare_leave_draft", "get_department_statistics",
                "get_report_status", "prepare_report_draft");
        for (McpToolCatalog.ToolContract t : catalog.all()) {
            assertThat(t.requiredScope()).as(t.name()).isIn("hr:read", "knowledge:read", "report:read", "leave:draft",
                    "report:draft");
            assertThat(t.publishedOutputSchema().toString()).doesNotContain("$ref");
        }
    }

    @Test
    void jobTypeScopesCoverOnlyTheirTools() {
        for (String tool : catalog.names()) {
            String scope = catalog.tool(tool).orElseThrow().requiredScope();
            boolean hr = JobType.HR_AGENT.scopes("LEAVE_APPLICATION").contains(scope);
            boolean report = JobType.REPORT_AGENT.scopes("REPORT_GENERATION").contains(scope);
            assertThat(hr || report).as(tool).isTrue();
        }
        // only a report generation may store a report draft (ADR-018); the HR agent never reaches report tools
        assertThat(JobType.REPORT_AGENT.scopes("REPORT_GENERATION")).contains("report:draft", "report:read");
        assertThat(JobType.REPORT_AGENT.scopes("REPORT_STATUS")).doesNotContain("report:draft");
        assertThat(JobType.HR_AGENT.scopes("LEAVE_APPLICATION")).doesNotContain("report:draft", "report:read");
        assertThat(JobType.REPORT_AGENT.scopes("REPORT_GENERATION")).doesNotContain("leave:draft", "hr:read");
        // only a leave application may create a draft (ADR-017)
        assertThat(JobType.HR_AGENT.scopes("LEAVE_BALANCE")).doesNotContain("leave:draft");
        assertThat(JobType.HR_AGENT.scopes("LEAVE_STATUS")).doesNotContain("leave:draft");
        assertThat(JobType.REPORT_AGENT.scopes("LEAVE_APPLICATION")).doesNotContain("leave:draft");
        assertThat(catalog.tool("prepare_leave_draft").orElseThrow().publishedOutputSchema())
                .containsKeys("properties", "required").doesNotContainKey("$id");
        assertThat(JobType.HR_AGENT.scopes()).doesNotContain("report:read");
        assertThat(JobType.REPORT_AGENT.scopes()).doesNotContain("hr:read");
    }

    @Test
    void identityFieldsAreFoundAnywhereAndInAnySpelling() {
        assertThat(catalog.findForbiddenField(json.readTree("{\"year\":2026}"))).isEmpty();
        assertThat(catalog.findForbiddenField(json.readTree("{\"userId\":\"x\"}"))).contains("userId");
        assertThat(catalog.findForbiddenField(json.readTree("{\"USER_ID\":\"x\"}"))).contains("USER_ID");
        assertThat(catalog.findForbiddenField(json.readTree("{\"a\":{\"b\":[{\"tenant-id\":1}]}}")))
                .contains("tenant-id");
        assertThat(catalog.findForbiddenField(json.readTree("{\"q\":\"what is my userId\"}"))).isEmpty();
        assertThat(catalog.findForbiddenField(json.readTree("{\"Roles\":[]}"))).contains("Roles");
    }

    @Test
    void forbiddenToolsCanNeverBeRegistered() {
        assertThat(catalog.forbiddenTools()).contains("approveleave", "submitleave", "finalizereport");
        assertThat(catalog.tool("approve_leave")).isEmpty();
    }

    @Test
    void reportDraftAcceptsNullMetricValueForNotApplicableFacts() {
        // the contract accepts value null (the transport side is covered by McpServerJsonConfigTest / ReportAgentIT)
        // regression: an N/A change rate (previous value 0) is sent as {"key":..,"value":null}
        java.util.Map<String, Object> ref = new java.util.HashMap<>();
        ref.put("key", "departures.changePct");
        ref.put("value", null);
        java.util.Map<String, Object> summary = java.util.Map.of("headline", "{{period.current}} 摘要",
                "keyFindings", java.util.List.of("在職 {{headcount.current}} 人"), "risks", java.util.List.of(),
                "metricReferences", java.util.List.of(java.util.Map.of("key", "headcount.current", "value", 42), ref),
                "sourceRefs", java.util.List.of());
        java.util.Map<String, Object> args = java.util.Map.of("reportType", "HR_MONTHLY", "period", "2026-10",
                "metricSnapshotId", "7929bce1-b41b-4031-abde-f1a9490d18c7", "summary", summary,
                "departmentId", "a9a01d29-3e2a-5d70-b685-789122fd02a9");
        var input = catalog.tool("prepare_report_draft").orElseThrow().input();
        assertThat(input.validate(json.valueToTree(args))).as("valueToTree").isEmpty();
    }
}
