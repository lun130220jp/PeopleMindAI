package com.peoplemind.ai.audit;

import com.peoplemind.ai.common.error.TraceIds;
import com.peoplemind.ai.observability.AiMetrics;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only audit trail. Successful business changes are audited inside the same transaction
 * ({@link #record}); denials and failures are written in an independent transaction ({@link #recordIndependent})
 * so they survive the business rollback. Callers pass only allow-listed attributes: never passwords, tokens,
 * prompts or document text.
 */
@Service
public class AuditService {

    private final JdbcClient jdbc;
    private final TraceIds traceIds;
    private final TransactionTemplate independent;
    private final JsonMapper json = JsonMapper.builder().build();
    private final AiMetrics metrics;

    public AuditService(JdbcClient jdbc, TraceIds traceIds, PlatformTransactionManager txManager, AiMetrics metrics) {
        this.jdbc = jdbc;
        this.traceIds = traceIds;
        this.metrics = metrics;
        this.independent = new TransactionTemplate(txManager);
        this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void record(AuditEntry e) {
        jdbc.sql("""
                INSERT INTO audit_logs (tenant_id, actor_id, actor_type, action, resource_type, resource_id,
                                        result, error_code, trace_id, details)
                VALUES (:tenantId, :actorId, :actorType, :action, :resourceType, :resourceId,
                        :result, :errorCode, :traceId, CAST(:details AS jsonb))
                """)
                .param("tenantId", e.tenantId())
                .param("actorId", e.actorId())
                .param("actorType", e.actorType())
                .param("action", e.action())
                .param("resourceType", e.resourceType())
                .param("resourceId", e.resourceId())
                .param("result", e.result())
                .param("errorCode", e.errorCode())
                .param("traceId", traceIds.current())
                .param("details", json.writeValueAsString(e.details() == null ? Map.of() : e.details()))
                .update();
        // every audited denial is a request a guardrail blocked; failed
        // logins are authentication, not a guardrail, and have their own audit trail
        if ("DENIED".equals(e.result()) && !"AUTH_LOGIN".equals(e.action())) {
            metrics.guardrailDenial(e.action(), e.errorCode());
        }
    }

    public void recordIndependent(AuditEntry e) {
        independent.executeWithoutResult(status -> record(e));
    }

    public record AuditEntry(UUID tenantId, UUID actorId, String actorType, String action, String resourceType,
            UUID resourceId, String result, String errorCode, Map<String, ?> details) {

        public static AuditEntry user(UUID tenantId, UUID actorId, String action, String resourceType, UUID resourceId,
                String result, String errorCode, Map<String, ?> details) {
            return new AuditEntry(tenantId, actorId, "USER", action, resourceType, resourceId, result, errorCode, details);
        }

        public static AuditEntry system(UUID tenantId, String action, String resourceType, UUID resourceId,
                Map<String, ?> details) {
            return new AuditEntry(tenantId, null, "SYSTEM", action, resourceType, resourceId, "SUCCESS", null, details);
        }
    }
}
