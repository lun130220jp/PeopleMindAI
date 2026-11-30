package com.peoplemind.ai.job;

import com.networknt.schema.Schema;
import com.peoplemind.ai.ai.ChatGenerator;
import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.ModelGateway;
import com.peoplemind.ai.ai.ModelRouter;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.error.TraceIds;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.job.AgentJobRepository.JobRow;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Internal Model Gateway endpoint for the agent worker: the Python agent never holds a model
 * key or talks to a model server directly. Each call is bound to a running, fenced execution, counted against the
 * per-run model budget, routed by the same classification policy as chat (agent jobs process HR data, so they are
 * CONFIDENTIAL and therefore local-only), and the output must validate against the requested JSON schema before
 * it is returned - invalid model JSON never reaches the worker's business logic, let alone the business API.
 */
@Service
public class AgentModelService {

    private static final Logger log = LoggerFactory.getLogger(AgentModelService.class);

    // REPORT_WRITING is only accepted for REPORT_AGENT jobs: it writes the placeholder narrative of a report
    static final Set<String> PURPOSES = Set.of("INTENT_ROUTING", "PARAMETER_EXTRACTION", "STRUCTURED_REPAIR",
            "REPORT_WRITING", "TOOL_SELECTION");

    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final ModelGateway gateway;
    private final ContractSchemas schemas;
    private final AgentProperties props;
    private final TraceIds traceIds;

    public AgentModelService(AgentJobRepository jobs, AgentEventService events, ModelGateway gateway,
            ContractSchemas schemas, AgentProperties props, TraceIds traceIds) {
        this.jobs = jobs;
        this.events = events;
        this.gateway = gateway;
        this.schemas = schemas;
        this.props = props;
        this.traceIds = traceIds;
    }

    public record GenerateRequest(UUID jobId, UUID leaseToken, Long executionVersion, String purpose, String system,
            String user, JsonNode responseSchema, Integer maxOutputTokens) {
    }

    public Map<String, Object> generate(GenerateRequest req) {
        if (req == null || req.jobId() == null || req.leaseToken() == null || req.executionVersion() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "jobId, leaseToken and executionVersion are required");
        }
        if (req.purpose() == null || !PURPOSES.contains(req.purpose())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "purpose is not supported");
        }
        String system = req.system() == null ? "" : req.system();
        String user = req.user() == null ? "" : req.user();
        if (user.isBlank() || system.length() + user.length() > props.maxModelPromptChars()) {
            throw ApiException.badRequest("PROMPT_TOO_LARGE", "prompt is empty or exceeds the gateway limit");
        }
        int maxTokens = req.maxOutputTokens() == null ? 256 : req.maxOutputTokens();
        if (maxTokens < 1 || maxTokens > props.maxModelOutputTokens()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "maxOutputTokens out of range");
        }
        if (req.responseSchema() == null || !req.responseSchema().isObject()) {
            // free text is not allowed for agents: every model output is structured
            throw ApiException.badRequest("RESPONSE_SCHEMA_REQUIRED", "responseSchema is required");
        }
        String schemaText = schemas.mapper().writeValueAsString(req.responseSchema());
        if (schemaText.getBytes(StandardCharsets.UTF_8).length > props.maxResponseSchemaBytes()) {
            throw ApiException.badRequest("RESPONSE_SCHEMA_TOO_LARGE", "responseSchema exceeds the gateway limit");
        }
        Schema schema;
        try {
            schema = schemas.compileUntrusted(req.responseSchema());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("RESPONSE_SCHEMA_INVALID", "responseSchema is not an allowed JSON schema");
        }
        JobRow job = jobs.findFenced(req.jobId(), req.leaseToken(), req.executionVersion())
                .orElseThrow(JobLeaseService::leaseLost);
        if ("REPORT_WRITING".equals(req.purpose()) && job.jobType() != JobType.REPORT_AGENT) {
            throw ApiException.badRequest("VALIDATION_FAILED", "purpose is not supported for this job");
        }
        if ("TOOL_SELECTION".equals(req.purpose()) && job.jobType() != JobType.HR_AGENT) {
            throw ApiException.badRequest("VALIDATION_FAILED", "purpose is not supported for this job");
        }
        if (!jobs.consumeBudget(job.id(), job.executionVersion(), "model_call_count", props.maxModelCallsPerRun())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "MODEL_CALL_LIMIT_EXCEEDED",
                    "The model call budget of this run is exhausted");
        }
        // agent jobs handle personal HR data: CONFIDENTIAL -> local model only; throws 403 / 503
        ChatGenerator generator = gateway.route(job.tenantId(), Classification.CONFIDENTIAL,
                ModelRouter.Preference.AUTO);
        String operation = "AGENT_" + req.purpose();
        String trace = traceIds.current();
        long t0 = System.nanoTime();
        log.info("operation=agent.model status=STARTED job_id={} execution_version={} purpose={} max_output_tokens={}",
                job.id(), job.executionVersion(), req.purpose(), maxTokens);
        ChatGenerator.Generation g;
        try {
            g = generator.generate(new ChatGenerator.GenerationRequest(system, user, schemaText, maxTokens));
        } catch (ModelUnavailableException e) {
            log.warn("operation=agent.model status=FAILED job_id={} purpose={} duration_ms={} error_code={}",
                    job.id(), req.purpose(), elapsed(t0), e.errorCode());
            gateway.recordInvocation(job.tenantId(), job.actorId(), job.id(), trace, operation, generator, null, null,
                    elapsed(t0), "FAILED", e.errorCode());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_UNAVAILABLE",
                    "The AI model is temporarily unavailable");
        }
        long ms = elapsed(t0);
        JsonNode output;
        try {
            output = schemas.mapper().readTree(g.text());
        } catch (RuntimeException e) {
            output = null;
        }
        boolean valid;
        try {
            valid = output != null && schema.validate(output).isEmpty();
        } catch (StackOverflowError | RuntimeException e) {
            // defence in depth behind SchemaGuard's acyclic-$ref rule: never a 500 with a deep stack
            valid = false;
        }
        if (!valid) {
            log.warn("operation=agent.model status=FAILED job_id={} purpose={} duration_ms={} error_code=STRUCTURED_OUTPUT_INVALID",
                    job.id(), req.purpose(), elapsed(t0));
            gateway.recordInvocation(job.tenantId(), job.actorId(), job.id(), trace, operation, generator,
                    g.inputTokens(), g.outputTokens(), ms, "FAILED", "STRUCTURED_OUTPUT_INVALID");
            // the invalid text is not echoed back (it may contain anything)
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID",
                    "The model output does not match the requested schema");
        }
        gateway.recordInvocation(job.tenantId(), job.actorId(), job.id(), trace, operation, generator,
                g.inputTokens(), g.outputTokens(), ms, "SUCCESS", null);
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("modelId", generator.modelId());
        usage.put("provider", generator.provider().name());
        int in = g.inputTokens() == null ? 0 : g.inputTokens();
        int out = g.outputTokens() == null ? 0 : g.outputTokens();
        usage.put("tokenCount", in + out);
        usage.put("inputTokens", in);
        usage.put("outputTokens", out);
        usage.put("durationMs", ms);
        events.append(job.tenantId(), job.id(), "usage", usage);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("output", output);
        response.put("modelId", generator.modelId());
        response.put("provider", generator.provider().name());
        response.put("inputTokens", in);
        response.put("outputTokens", out);
        response.put("durationMs", ms);
        log.info("operation=agent.model status=SUCCESS job_id={} purpose={} duration_ms={} input_tokens={} output_tokens={}",
                job.id(), req.purpose(), elapsed(t0), in, out);
        return response;
    }

    private static long elapsed(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
