package com.peoplemind.ai.mcp.tools;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.job.AgentEventService;
import com.peoplemind.ai.job.AgentJobRepository;
import com.peoplemind.ai.job.AgentJobRepository.JobRow;
import com.peoplemind.ai.job.AgentProperties;
import com.peoplemind.ai.mcp.security.DelegationTokenService;
import com.peoplemind.ai.mcp.tools.McpToolCatalog.ToolContract;
import com.peoplemind.ai.observability.AiMetrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Runs one MCP tool call through the fixed authorization pipeline. Identity and permissions come
 * only from the signed delegation token plus a fresh database lookup - never from the tool arguments:
 * <ol>
 *   <li>delegation token claims (sub, tenant_id, job_id, exv, scope) - Spring Security already checked signature,
 *       audience, expiry and the {@code mcp:tools} scope;</li>
 *   <li>tool-specific scope ({@code hr:read}, {@code knowledge:read}, ...);</li>
 *   <li>arguments: no identity / permission field anywhere, then the contract input schema
 *       (additionalProperties false);</li>
 *   <li>the token's execution must still be RUNNING with an unexpired lease (a token of a finished, cancelled or
 *       superseded execution is useless);</li>
 *   <li>per-run tool budget (12 calls);</li>
 *   <li>the actor is re-loaded (disabled users and removed roles take effect immediately);</li>
 *   <li>the business service applies its normal ACL; the output is validated against the contract.</li>
 * </ol>
 * Errors are returned as MCP tool errors ({@code isError}) with a safe JSON body {@code {"errorCode": ...}}.
 */
@Component
public class McpToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(McpToolExecutor.class);

    /** A tool implementation; receives the re-loaded actor and the schema-validated arguments. */
    @FunctionalInterface
    public interface Handler {
        Object handle(CurrentUser actor, JobRow job, JsonNode arguments);
    }

    private final com.peoplemind.ai.job.JobReconciliation reconciliation;
    private final McpToolCatalog catalog;
    private final ContractSchemas schemas;
    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final IdentityRepository identities;
    private final AuditService audit;
    private final AgentProperties props;
    private final AiMetrics metrics;
    private final ObservationRegistry observations;

    public McpToolExecutor(McpToolCatalog catalog, ContractSchemas schemas, AgentJobRepository jobs,
            AgentEventService events, IdentityRepository identities, AuditService audit, AgentProperties props,
            com.peoplemind.ai.job.JobReconciliation reconciliation, AiMetrics metrics,
            ObservationRegistry observations) {
        this.metrics = metrics;
        this.observations = observations;
        this.reconciliation = reconciliation;
        this.catalog = catalog;
        this.schemas = schemas;
        this.jobs = jobs;
        this.events = events;
        this.identities = identities;
        this.audit = audit;
        this.props = props;
    }

    /** Builds the MCP tool specification for a contract tool; the name must exist in mcp-tools.json. */
    public SyncToolSpecification specification(String name, Handler handler) {
        ToolContract contract = catalog.tool(name)
                .orElseThrow(() -> new IllegalStateException("tool not in contract: " + name));
        if (catalog.forbiddenTools().contains(McpToolCatalog.normalize(name))) {
            throw new IllegalStateException("forbidden tool: " + name);
        }
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name(contract.name())
                .description(contract.description())
                .inputSchema(contract.publishedInputSchema())
                .outputSchema(contract.publishedOutputSchema())
                .annotations(new McpSchema.ToolAnnotations(null, "READ".equals(contract.category()), false, true,
                        false, null))
                .build();
        return SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((context, request) -> traced(contract, handler, request.arguments()))
                .build();
    }

    record Delegation(UUID actorId, UUID tenantId, UUID jobId, Long executionVersion, Set<String> scopes) {
    }

    /**
     * One span per tool call (child of the MCP HTTP request span, which continues the agent worker's trace via the
     * W3C traceparent header). Only the contract tool name and the outcome are attached - never arguments or output.
     */
    CallToolResult traced(ToolContract contract, Handler handler, Map<String, Object> rawArguments) {
        Observation obs = Observation.createNotStarted("mcp.tool", observations)
                .contextualName("mcp.tool " + contract.name())
                .lowCardinalityKeyValue("tool", contract.name());
        return obs.observe(() -> {
            long started = System.nanoTime();
            log.info("operation=mcp.tool status=STARTED tool={}", contract.name());
            try {
                CallToolResult r = execute(contract, handler, rawArguments);
                String outcome = Boolean.TRUE.equals(r.isError()) ? "ERROR" : "SUCCESS";
                obs.lowCardinalityKeyValue("outcome", outcome);
                log.info("operation=mcp.tool status={} tool={} duration_ms={}", outcome, contract.name(),
                        (System.nanoTime() - started) / 1_000_000);
                return r;
            } catch (RuntimeException e) {
                log.warn("operation=mcp.tool status=FAILED tool={} duration_ms={} error_type={}", contract.name(),
                        (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
                throw e;
            }
        });
    }

    CallToolResult execute(ToolContract contract, Handler handler, Map<String, Object> rawArguments) {
        Optional<Delegation> delegation = delegation();
        if (delegation.isEmpty()) {
            // cannot happen behind the MCP filter chain; fail closed anyway
            metrics.toolCall(contract.name(), "DENIED", "UNAUTHENTICATED");
            log.info("operation=mcp.tool status=DENIED tool={} error_code=UNAUTHENTICATED", contract.name());
            return error("UNAUTHENTICATED");
        }
        Delegation d = delegation.get();
        log.info("operation=mcp.tool status=BOUND tool={} job_id={} execution_version={}",
                contract.name(), d.jobId(), d.executionVersion());
        if (!d.scopes().contains(contract.requiredScope())) {
            return deny(d, contract, "SCOPE_DENIED");
        }
        JsonNode args = schemas.mapper().valueToTree(rawArguments == null ? Map.of() : rawArguments);
        if (catalog.findForbiddenField(args).isPresent()) {
            return deny(d, contract, "IDENTITY_FIELD_REJECTED");
        }
        if (!contract.input().validate(args).isEmpty()) {
            return deny(d, contract, "INVALID_ARGUMENTS");
        }
        if (d.executionVersion() == null) {
            return deny(d, contract, "JOB_NOT_RUNNING");
        }
        Optional<JobRow> job = jobs.findRunningExecution(d.tenantId(), d.jobId(), d.actorId(), d.executionVersion());
        if (job.isEmpty()) {
            return deny(d, contract, "JOB_NOT_RUNNING");
        }
        if (!jobs.consumeBudget(d.jobId(), d.executionVersion(), "tool_call_count", props.maxToolCallsPerRun())) {
            if (jobs.failRunning(d.jobId(), d.executionVersion(), "TOOL_LIMIT_EXCEEDED")
                    && reconciliation.reconcileFailedJob(d.tenantId(), d.jobId(), true)
                            == com.peoplemind.ai.hr.AgentLeaveService.Reconciled.NONE) {
                events.append(d.tenantId(), d.jobId(), "error", Map.of("errorCode", "TOOL_LIMIT_EXCEEDED",
                        "safeMessage", "The request needed too many steps and was stopped"));
                events.append(d.tenantId(), d.jobId(), "completed", completed(d.jobId(), "FAILED"));
            }
            return deny(d, contract, "TOOL_LIMIT_EXCEEDED");
        }
        Optional<CurrentUser> actor = identities.loadPrincipal(d.actorId(), d.tenantId(), d.jobId(), null);
        if (actor.isEmpty()) {
            if (jobs.failRunning(d.jobId(), d.executionVersion(), "ACTOR_NOT_AUTHORIZED")) {
                // a disabled actor's job is never revived, but its unsubmitted draft is still cancelled
                reconciliation.reconcileFailedJob(d.tenantId(), d.jobId(), false);
                events.append(d.tenantId(), d.jobId(), "error", Map.of("errorCode", "ACTOR_NOT_AUTHORIZED",
                        "safeMessage", "The account is no longer allowed to run this request"));
                events.append(d.tenantId(), d.jobId(), "completed", completed(d.jobId(), "FAILED"));
            }
            return deny(d, contract, "ACTOR_NOT_AUTHORIZED");
        }
        events.append(d.tenantId(), d.jobId(), "tool_started", Map.of("safeToolName", contract.name()));
        long t0 = System.nanoTime();
        String errorCode = null;
        CallToolResult result;
        try {
            Object output = handler.handle(actor.get(), job.get(), args);
            JsonNode outNode = schemas.mapper().valueToTree(output);
            if (!contract.output().validate(outNode).isEmpty()) {
                // a server bug: never hand an off-contract result to the agent (fail closed)
                log.error("operation=mcp.tool status=FAILED tool={} error_code=TOOL_OUTPUT_INVALID", contract.name());
                errorCode = "TOOL_OUTPUT_INVALID";
                result = error(errorCode);
            } else {
                result = CallToolResult.builder()
                        .structuredContent(schemas.mapper().convertValue(outNode, Map.class))
                        .addTextContent(schemas.mapper().writeValueAsString(outNode))
                        .isError(false)
                        .build();
            }
        } catch (ApiException e) {
            errorCode = e.status() == HttpStatus.NOT_FOUND ? "NOT_FOUND" : e.errorCode();
            result = error(errorCode);
        } catch (RuntimeException e) {
            log.error("mcp tool {} failed: {}", contract.name(), e.getClass().getSimpleName());
            errorCode = "TOOL_FAILED";
            result = error(errorCode);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        events.append(d.tenantId(), d.jobId(), "tool_completed", Map.of("success", errorCode == null,
                "durationMs", ms));
        audit.record(new AuditEntry(d.tenantId(), d.actorId(), "AGENT", "MCP_TOOL_CALL", "AGENT_JOB", d.jobId(),
                errorCode == null ? "SUCCESS" : "FAILURE", errorCode, Map.of("tool", contract.name(),
                        "executionVersion", d.executionVersion(), "durationMs", ms)));
        metrics.toolCall(contract.name(), errorCode == null ? "SUCCESS" : "FAILED", errorCode);
        return result;
    }

    private CallToolResult deny(Delegation d, ToolContract contract, String code) {
        log.info("operation=mcp.tool status=DENIED tool={} job_id={} error_code={}",
                contract.name(), d.jobId(), code);
        metrics.toolCall(contract.name(), "DENIED", code);
        audit.record(new AuditEntry(d.tenantId(), d.actorId(), "AGENT", "MCP_TOOL_CALL", "AGENT_JOB", d.jobId(),
                "DENIED", code, Map.of("tool", contract.name())));
        return error(code);
    }

    private CallToolResult error(String code) {
        return CallToolResult.builder()
                .addTextContent(schemas.mapper().writeValueAsString(Map.of("errorCode", code)))
                .isError(true)
                .build();
    }

    private static Map<String, Object> completed(UUID jobId, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("resultRef", "agent-job:" + jobId);
        m.put("jobId", jobId.toString());
        m.put("outcome", outcome);
        return m;
    }

    static Optional<Delegation> delegation() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken token)) {
            return Optional.empty();
        }
        return fromJwt(token.getToken());
    }

    static Optional<Delegation> fromJwt(Jwt jwt) {
        try {
            UUID actor = UUID.fromString(jwt.getSubject());
            UUID tenant = UUID.fromString(jwt.getClaimAsString("tenant_id"));
            UUID job = UUID.fromString(jwt.getClaimAsString("job_id"));
            Object exv = jwt.getClaims().get(DelegationTokenService.EXECUTION_VERSION_CLAIM);
            Long executionVersion = exv instanceof Number n ? n.longValue() : null;
            String scope = jwt.getClaimAsString("scope");
            Set<String> scopes = scope == null ? Set.of() : Set.copyOf(Arrays.asList(scope.trim().split("\\s+")));
            return Optional.of(new Delegation(actor, tenant, job, executionVersion, scopes));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    List<ToolContract> contracts() {
        return catalog.all();
    }
}
