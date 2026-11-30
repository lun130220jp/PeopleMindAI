package com.peoplemind.ai.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The AI metrics of under their exact Prometheus names (Micrometer appends {@code _total} to counters and
 * {@code _seconds} to timers). Only the low-cardinality labels the spec allows are used: {@code model},
 * {@code operation}, {@code status}, {@code error_code}. Every label value is normalised here, so a caller can never
 * put a user id, document id, job id or query text into a label: operations and statuses must look like enum
 * constants, error codes are upper-case codes, model ids are cut to a short safe form. Anything else becomes
 * {@code OTHER}.
 */
@Component
public class AiMetrics {

    /**
     * One structured operation record per AI event (operation, duration, status, error code;
     * timestamp, service name, level and trace id come from the JSON log format). The values are the same
     * normalised label values as the metrics, so a log line can never carry a prompt, a query or an identifier.
     */
    private static final Logger ops = LoggerFactory.getLogger("peoplemind.ai.operations");

    static final String OTHER = "OTHER";
    static final String NONE = "NONE";
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern MODEL = Pattern.compile("[a-z0-9][a-z0-9._:/-]{0,79}");
    // a model id is configuration, but bound it anyway: one label value per configured model
    private static final int MAX_MODELS = 16;
    // latency buckets for p50 / p95 panels: CPU models answer in seconds to minutes
    private static final Duration[] SLO = {Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
        Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
        Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofSeconds(30), Duration.ofSeconds(60),
        Duration.ofSeconds(120), Duration.ofSeconds(300), Duration.ofSeconds(600)};

    private final MeterRegistry registry;
    private final Set<String> models = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public AiMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * {@code ai_requests_total} + {@code ai_request_duration_seconds}: one finished AI request. A chat question
     * passes its end-to-end latency; an agent job passes {@code null}: its wall-clock time includes the human
     * approval wait, which records separately, so only its active run time is measured
     * ({@link #agentJobRun}).
     */
    public void aiRequest(String operation, String status, String errorCode, Long durationNanos) {
        Counter.builder("ai.requests").description("AI requests")
                .tag("operation", code(operation)).tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).increment();
        if (durationNanos != null) {
            timer("ai.request.duration", "End-to-end AI request latency", operation, status)
                    .record(Math.max(0, durationNanos), TimeUnit.NANOSECONDS);
        }
        log("ai_request", code(operation), code(status), error(errorCode),
                durationNanos == null ? null : durationNanos / 1_000_000);
    }

    /**
     * {@code llm_call_duration_seconds}, {@code llm_input_tokens_total}, {@code llm_output_tokens_total} and
     * {@code llm_estimated_cost_usd_total} for one model call. Missing token counts add nothing.
     */
    public void llmCall(String model, String operation, String status, String errorCode, long durationMs,
            Integer inputTokens, Integer outputTokens, Double costUsd) {
        String m = model(model);
        String op = code(operation);
        Timer.builder("llm.call.duration").description("Model call latency").serviceLevelObjectives(SLO)
                .tag("model", m).tag("operation", op).tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
        if (inputTokens != null && inputTokens > 0) {
            Counter.builder("llm.input.tokens").description("Model input tokens").baseUnit("tokens")
                    .tag("model", m).tag("operation", op).register(registry).increment(inputTokens);
        }
        if (outputTokens != null && outputTokens > 0) {
            Counter.builder("llm.output.tokens").description("Model output tokens").baseUnit("tokens")
                    .tag("model", m).tag("operation", op).register(registry).increment(outputTokens);
        }
        // registered even at 0 so the cost panel shows the local model's API cost of 0 instead of "no data"
        Counter cost = Counter.builder("llm.estimated.cost.usd").description("Estimated API cost in USD")
                .tag("model", m).tag("operation", op).register(registry);
        if (costUsd != null && costUsd > 0) {
            cost.increment(costUsd);
        }
        log("llm_call", op, code(status), error(errorCode), durationMs, "model", m);
    }

    /** {@code rag_retrieval_duration_seconds}; status is the strategy outcome (e.g. HYBRID, DEGRADED). */
    public void retrieval(String status, long durationNanos) {
        timer("rag.retrieval.duration", "Knowledge retrieval latency", "RETRIEVAL", status)
                .record(Math.max(0, durationNanos), TimeUnit.NANOSECONDS);
    }

    /** {@code rag_rerank_duration_seconds}; status SUCCESS / DEGRADED. */
    public void rerank(String model, String status, long durationNanos) {
        Timer.builder("rag.rerank.duration").description("Reranker latency").serviceLevelObjectives(SLO)
                .tag("model", model(model)).tag("operation", "RERANK").tag("status", code(status))
                .register(registry).record(Math.max(0, durationNanos), TimeUnit.NANOSECONDS);
    }

    /** {@code agent_jobs_total}: a job reached a terminal state (operation = job type). */
    public void agentJob(String jobType, String status, String errorCode) {
        Counter.builder("agent.jobs").description("Agent jobs by terminal status")
                .tag("operation", code(jobType)).tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).increment();
        log("agent_job", code(jobType), code(status), error(errorCode), null);
    }

    /**
     * {@code agent_job_duration_seconds}: active execution time of one run (claim until complete / suspend / fail),
     * so the time a job waits for a human decision is never counted.
     */
    public void agentJobRun(String jobType, String status, long durationNanos) {
        timer("agent.job.duration", "Active agent execution time per run", jobType, status)
                .record(Math.max(0, durationNanos), TimeUnit.NANOSECONDS);
        log("agent_job_run", code(jobType), code(status), NONE, durationNanos / 1_000_000);
    }

    /** {@code agent_tool_calls_total}: an MCP / business tool call (operation = tool name). */
    public void toolCall(String tool, String status, String errorCode) {
        Counter.builder("agent.tool.calls").description("MCP / business tool calls")
                .tag("operation", code(tool == null ? null : tool.toUpperCase(Locale.ROOT)))
                .tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).increment();
        log("agent_tool_call", code(tool == null ? null : tool.toUpperCase(Locale.ROOT)), code(status),
                error(errorCode), null);
    }

    /** {@code guardrail_denials_total}: a request blocked by a guardrail (operation = the audited action). */
    public void guardrailDenial(String operation, String errorCode) {
        Counter.builder("guardrail.denials").description("Requests blocked by a guardrail")
                .tag("operation", code(operation)).tag("error_code", error(errorCode))
                .register(registry).increment();
        log("guardrail_denial", code(operation), "DENIED", error(errorCode), null);
    }

    /** {@code job_recovery_total}: the lease-recovery sweep changed a job (status = new state). */
    public void jobRecovery(String jobType, String status, String errorCode) {
        Counter.builder("job.recovery").description("Agent jobs changed by lease recovery")
                .tag("operation", code(jobType)).tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).increment();
        log("job_recovery", code(jobType), code(status), error(errorCode), null);
    }

    /** {@code workflow_delivery_failures_total}: a failed n8n delivery attempt (operation = event type). */
    public void workflowDeliveryFailure(String eventType, String status, String errorCode) {
        Counter.builder("workflow.delivery.failures").description("Failed n8n webhook deliveries")
                .tag("operation", code(eventType)).tag("status", code(status)).tag("error_code", error(errorCode))
                .register(registry).increment();
        log("workflow_delivery_failure", code(eventType), code(status), error(errorCode), null);
    }

    private static void log(String event, String operation, String status, String errorCode, Long durationMs) {
        log(event, operation, status, errorCode, durationMs, null, null);
    }

    private static void log(String event, String operation, String status, String errorCode, Long durationMs,
            String extraKey, String extraValue) {
        if (!ops.isInfoEnabled()) {
            return;
        }
        var b = ops.atInfo().addKeyValue("event", event).addKeyValue("operation", operation)
                .addKeyValue("status", status).addKeyValue("error_code", errorCode);
        if (durationMs != null) {
            b = b.addKeyValue("duration_ms", Math.max(0, durationMs));
        }
        if (extraKey != null) {
            b = b.addKeyValue(extraKey, extraValue);
        }
        b.log("{} operation={} status={} error_code={}", event, operation, status, errorCode);
    }

    private Timer timer(String name, String description, String operation, String status) {
        return Timer.builder(name).description(description).serviceLevelObjectives(SLO)
                .tag("operation", code(operation)).tag("status", code(status)).register(registry);
    }

    static String code(String value) {
        return value != null && CODE.matcher(value).matches() ? value : OTHER;
    }

    static String error(String value) {
        if (value == null || value.isBlank()) {
            return NONE;
        }
        return code(value);
    }

    String model(String value) {
        if (value == null) {
            return "unknown";
        }
        String v = value.toLowerCase(Locale.ROOT);
        if (!MODEL.matcher(v).matches()) {
            return OTHER;
        }
        if (models.contains(v)) {
            return v;
        }
        if (models.size() >= MAX_MODELS) {
            return OTHER;
        }
        models.add(v);
        return v;
    }
}
