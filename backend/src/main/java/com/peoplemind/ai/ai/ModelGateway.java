package com.peoplemind.ai.ai;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.observability.AiMetrics;
import com.peoplemind.ai.observability.ModelPrices;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Single entry point for chat generation. Loads the tenant model policy, applies the
 * static routing table and records usage metadata in {@code ai_invocations} - never prompt or answer text.
 */
@Service
public class ModelGateway {

    private final LocalGenerator local;
    private final CloudGenerator cloud;
    private final JdbcClient jdbc;
    private final AiMetrics metrics;
    private final ModelPrices prices;

    public ModelGateway(LocalGenerator local, CloudGenerator cloud, JdbcClient jdbc, AiMetrics metrics,
            ModelPrices prices) {
        this.local = local;
        this.cloud = cloud;
        this.jdbc = jdbc;
        this.metrics = metrics;
        this.prices = prices;
    }

    /** Routing decision for an effective classification; throws 403 / 503 when no model may be used. */
    public ChatGenerator route(UUID tenantId, Classification effective, ModelRouter.Preference preference) {
        ModelRouter.Decision d = decide(tenantId, effective, preference);
        if (!d.allowed()) {
            throw new ApiException(d.status(), d.errorCode(), d.safeMessage());
        }
        return d.provider() == ModelRouter.Provider.CLOUD ? cloud : local;
    }

    public ModelRouter.Decision decide(UUID tenantId, Classification effective, ModelRouter.Preference preference) {
        ModelRouter.Policy policy = policy(tenantId, effective);
        // the local health probe is only needed when it can change the outcome
        boolean localAvailable = preference == ModelRouter.Preference.CLOUD || local.available();
        return ModelRouter.decide(effective, preference, policy, localAvailable, cloud.configured());
    }

    ModelRouter.Policy policy(UUID tenantId, Classification c) {
        return jdbc.sql("""
                SELECT allowed_provider, fallback_policy FROM model_policies WHERE tenant_id = :t AND classification = :c
                """).param("t", tenantId).param("c", c.name())
                .query((rs, n) -> new ModelRouter.Policy("LOCAL_OR_CLOUD".equals(rs.getString(1)),
                        "CLOUD_IF_ALLOWED".equals(rs.getString(2))))
                .optional().orElse(ModelRouter.Policy.LOCAL_ONLY);
    }

    /** Usage metadata only: ids, model, token counts, duration and status. */
    public void recordInvocation(UUID tenantId, UUID userId, UUID jobId, String traceId, String operation,
            ChatGenerator generator, Integer inputTokens, Integer outputTokens, long durationMs, String status,
            String errorCode) {
        recordInvocation(tenantId, userId, jobId, traceId, operation, generator.provider().name(), generator.modelId(),
                inputTokens, outputTokens, durationMs, status, errorCode);
    }

    public void recordInvocation(UUID tenantId, UUID userId, UUID jobId, String traceId, String operation,
            String provider, String modelId, Integer inputTokens, Integer outputTokens, long durationMs, String status,
            String errorCode) {
        // a DENIED call never reached a model: it has no cost and is not a model call in the latency metric
        ModelPrices.Cost cost = "DENIED".equals(status) ? new ModelPrices.Cost(null, "UNAVAILABLE")
                : prices.cost(provider, modelId, inputTokens, outputTokens);
        jdbc.sql("""
                INSERT INTO ai_invocations (tenant_id, user_id, job_id, trace_id, operation, provider, model_id,
                                            input_tokens, output_tokens, duration_ms, estimated_cost, cost_status,
                                            status, error_code)
                VALUES (:t, :u, :j, :tr, :op, :p, :m, :in, :out, :d, :c, :cs, :s, :e)
                """).param("t", tenantId).param("u", userId).param("j", jobId).param("tr", traceId)
                .param("op", operation).param("p", provider).param("m", modelId)
                .param("in", inputTokens).param("out", outputTokens)
                .param("d", (int) Math.min(Integer.MAX_VALUE, durationMs))
                .param("c", cost.usd()).param("cs", cost.status()).param("s", status).param("e", errorCode).update();
        if (!"DENIED".equals(status)) {
            metrics.llmCall(modelId, operation, status, errorCode, durationMs, inputTokens, outputTokens,
                    cost.usd() == null ? null : cost.usd().doubleValue());
        }
    }
}
