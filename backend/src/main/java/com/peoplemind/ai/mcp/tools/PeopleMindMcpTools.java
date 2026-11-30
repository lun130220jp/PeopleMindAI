package com.peoplemind.ai.mcp.tools;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.hr.HrRepository;
import com.peoplemind.ai.hr.LeaveService;
import com.peoplemind.ai.rag.RetrievalService;
import com.peoplemind.ai.rag.RetrievedChunk;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The MCP tools. Every tool delegates to the same business service the REST API uses,
 * with the actor re-loaded from the delegation token, so the agent can never see more than the user could see in
 * the web UI. prepare_leave_draft only creates a DRAFT; the report tools read SQL statistics and store a
 * narrative draft validated against the metric snapshot. Approval / submit / publish are never MCP tools.
 */
@Configuration(proxyBeanMethods = false)
public class PeopleMindMcpTools {

    static final Set<String> M4_TOOLS = Set.of("get_leave_balance", "get_leave_status", "get_leave_policy",
            "validate_leave_request", "search_knowledge");
    /** Implemented tools: plus prepare_leave_draft (scope leave:draft, LEAVE_APPLICATION jobs only). */
    static final Set<String> TOOLS = Set.of("get_leave_balance", "get_leave_status", "get_leave_policy",
            "validate_leave_request", "search_knowledge", "prepare_leave_draft", "get_department_statistics",
            "get_report_status", "prepare_report_draft");

    /**
     * Spring AI 2.1.0 streams {@code List<SyncToolSpecification>} beans (ObjectProvider.stream()), so single
     * specification beans are silently ignored. The list also fails fast if it drifts from the catalogue.
     */
    @Bean
    List<SyncToolSpecification> peopleMindToolSpecifications(McpToolExecutor executor, McpToolCatalog catalog,
            LeaveService leave, HrRepository hr, BusinessClock clock, RetrievalService retrieval, JdbcClient jdbc,
            com.peoplemind.ai.report.ReportAgentService reports, OwnLeaveBalanceTool balance, LeaveStatusTool status) {
        List<SyncToolSpecification> specs = List.of(getLeaveBalanceTool(executor, balance),
                getLeaveStatusTool(executor, status), getLeavePolicyTool(executor, hr, clock),
                validateLeaveRequestTool(executor, leave), searchKnowledgeTool(executor, retrieval, jdbc),
                prepareLeaveDraftTool(executor, leave, clock),
                // report tools (ADR-018): numbers only from SQL; the draft tool needs report:draft
                executor.specification("get_department_statistics", reports::statistics),
                executor.specification("get_report_status", (actor, job, args) -> reports.status(actor, args)),
                executor.specification("prepare_report_draft", reports::prepare));
        Set<String> names = new java.util.HashSet<>();
        specs.forEach(spec -> names.add(spec.tool().name()));
        if (!names.equals(TOOLS) || !names.equals(catalog.names())) {
            throw new IllegalStateException("MCP tool registrations drifted from contracts/mcp-tools.json");
        }
        return specs;
    }

    /**
     * The SDK's own input validation (mcp-core 2.2.0 ToolInputValidator) answers before the handler runs, with a
     * free-text message and no audit row. McpToolExecutor performs the same schema validation plus the identity
     * argument guard, the scope check and auditing, and returns a stable errorCode, so the SDK copy is turned off.
     * Tools are only ever executed through McpToolExecutor (the catalogue check above enforces it).
     */
    @Bean
    McpServerCustomizer<McpServer.StatelessSyncSpecification> peopleMindMcpServerCustomizer() {
        return spec -> spec.validateToolInputs(false);
    }

    SyncToolSpecification getLeaveBalanceTool(McpToolExecutor executor, OwnLeaveBalanceTool balance) {
        return executor.specification("get_leave_balance", (actor, job, args) -> balance.read(actor, args));
    }

    SyncToolSpecification getLeaveStatusTool(McpToolExecutor executor, LeaveStatusTool status) {
        return executor.specification("get_leave_status", (actor, job, args) -> status.read(actor, args));
    }

    SyncToolSpecification getLeavePolicyTool(McpToolExecutor executor, HrRepository hr, BusinessClock clock) {
        return executor.specification("get_leave_policy", (actor, job, args) -> {
            int max = hr.maxDaysPerRequest(actor.tenantId()).orElseThrow(ApiException::notFound);
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("minWorkingDays", 1);
            facts.put("maxWorkingDaysPerRequest", max);
            facts.put("workingDays", "MON-FRI excluding public holidays");
            facts.put("timezone", clock.zone().getId());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("leaveType", "ANNUAL");
            out.put("facts", facts);
            // policy documents are found with search_knowledge (permission-aware); no unauthorized references here
            out.put("documentReferences", List.of());
            return out;
        });
    }

    SyncToolSpecification validateLeaveRequestTool(McpToolExecutor executor, LeaveService leave) {
        return executor.specification("validate_leave_request", (actor, job, args) -> {
            LocalDate start = LocalDate.parse(args.path("startDate").asString());
            LocalDate end = LocalDate.parse(args.path("endDate").asString());
            LeaveService.ValidationView v = leave.validate(actor, args.path("leaveType").asString(), start, end);
            Long balanceVersion;
            try {
                balanceVersion = leave.myBalance(actor, start.getYear()).version();
            } catch (ApiException e) {
                balanceVersion = null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("valid", v.valid());
            out.put("workingDays", v.workingDays());
            out.put("violations", v.violations());
            out.put("balanceVersion", balanceVersion);
            return out;
        });
    }

    /**
     * Creates (or, on a retry with the same dates, returns) the one DRAFT of this job. Every number comes from
     * LeaveService; nothing is reserved and no approval is created - that needs the employee's explicit confirm.
     */
    SyncToolSpecification prepareLeaveDraftTool(McpToolExecutor executor, LeaveService leave, BusinessClock clock) {
        return executor.specification("prepare_leave_draft", (actor, job, args) -> {
            LocalDate start = LocalDate.parse(args.path("startDate").asString());
            LocalDate end = LocalDate.parse(args.path("endDate").asString());
            LeaveService.AgentDraft d = leave.createAgentDraft(actor, job.id(), args.path("leaveType").asString(),
                    start, end);
            List<Map<String, Object>> excluded = new ArrayList<>();
            d.weekendDates().forEach(x -> excluded.add(excludedDate(x, "WEEKEND")));
            d.holidayDates().forEach(x -> excluded.add(excludedDate(x, "HOLIDAY")));
            excluded.sort(java.util.Comparator.comparing(m -> (String) m.get("date")));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("draftId", d.draft().id().toString());
            out.put("leaveType", d.draft().leaveType());
            out.put("startDate", d.draft().startDate().toString());
            out.put("endDate", d.draft().endDate().toString());
            out.put("validatedDays", d.draft().workingDays());
            out.put("availableDaysBefore", d.rules().availableBefore());
            out.put("availableDaysAfter", d.rules().availableAfter());
            out.put("excludedDates", excluded);
            out.put("managerDisplayName", d.managerName());
            out.put("balanceVersion", d.balance().version());
            out.put("draftVersion", d.draft().version());
            out.put("requiredConfirmation", true);
            out.put("expiresAt", clock.instant().plus(leave.approvalTtl()).toString());
            return out;
        });
    }

    private static Map<String, Object> excludedDate(LocalDate date, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", date.toString());
        m.put("reason", reason);
        m.put("name", null);
        return m;
    }

    SyncToolSpecification searchKnowledgeTool(McpToolExecutor executor, RetrievalService retrieval, JdbcClient jdbc) {
        return executor.specification("search_knowledge", (actor, job, args) -> {
            int topK = args.has("topK") ? args.path("topK").asInt() : 5;
            UUID kb = args.has("knowledgeBaseId") ? UUID.fromString(args.path("knowledgeBaseId").asString()) : null;
            // same permission-aware retrieval as the chat API (tenant + ACL filters inside RetrievalService)
            List<RetrievedChunk> chunks = retrieval.retrieve(actor, args.path("query").asString()).chunks();
            Set<UUID> kbDocuments = kb == null ? null : Set.copyOf(jdbc.sql(
                            "SELECT id FROM documents WHERE tenant_id = :t AND knowledge_base_id = :kb")
                    .param("t", actor.tenantId()).param("kb", kb).query(UUID.class).list());
            List<Map<String, Object>> outChunks = new ArrayList<>();
            List<Map<String, Object>> citations = new ArrayList<>();
            List<Classification> classes = new ArrayList<>();
            for (RetrievedChunk c : chunks) {
                if (kbDocuments != null && !kbDocuments.contains(c.documentId())) {
                    continue;
                }
                if (outChunks.size() >= topK) {
                    break;
                }
                Map<String, Object> chunk = new LinkedHashMap<>();
                chunk.put("documentVersionId", c.versionId().toString());
                chunk.put("chunkIndex", c.chunkIndex());
                chunk.put("text", c.text());
                chunk.put("score", c.score());
                outChunks.add(chunk);
                Map<String, Object> citation = new LinkedHashMap<>();
                citation.put("documentId", c.documentId().toString());
                citation.put("documentVersionId", c.versionId().toString());
                citation.put("title", c.title().length() > 300 ? c.title().substring(0, 300) : c.title());
                citation.put("chunkIndex", c.chunkIndex());
                citation.put("pageNumber", c.pageNumber());
                citation.put("sectionPath", c.sectionPath() == null || c.sectionPath().length() <= 500
                        ? c.sectionPath() : c.sectionPath().substring(0, 500));
                citation.put("versionNumber", c.versionNumber());
                citation.put("chunkId", c.chunkId().toString());
                citations.add(citation);
                classes.add(c.classification());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chunks", outChunks);
            out.put("citations", citations);
            // no results: PUBLIC (nothing was disclosed); otherwise the highest classification returned
            out.put("classification", classes.isEmpty() ? Classification.PUBLIC.name()
                    : Classification.effective(classes).name());
            return out;
        });
    }
}
