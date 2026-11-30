package com.peoplemind.ai.admin;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Administration read models and the model policy editor. Everything is scoped to the
 * administrator's own tenant. Audit records expose identifiers, codes and allow-listed details only.
 */
@Service
public class AdminService {

    static final List<String> CLASSIFICATIONS = List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
    static final Set<String> PROVIDERS = Set.of("LOCAL", "LOCAL_OR_CLOUD");
    static final Set<String> FALLBACKS = Set.of("DENY", "CLOUD_IF_ALLOWED");
    static final Set<String> RESULTS = Set.of("SUCCESS", "DENIED", "FAILURE");

    public record AuditLogView(UUID id, UUID actorId, String actorType, String action, String resourceType,
            UUID resourceId, String result, String errorCode, String traceId, OffsetDateTime createdAt) {
    }

    public record AuditSummary(int days, long total, Map<String, Long> byResult, List<ActionCount> topActions) {
    }

    public record ActionCount(String action, String result, long count) {
    }

    public record ModelPolicyView(String classification, String allowedProvider, String fallbackPolicy, long version,
            OffsetDateTime updatedAt) {
    }

    public record ModelPolicyUpdate(String classification, String allowedProvider, String fallbackPolicy,
            Long version) {
    }

    private final JdbcClient jdbc;
    private final AuditService audit;

    public AdminService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditLogView> auditLogs(CurrentUser admin, String action, String result, int page, int size) {
        if (result != null && !RESULTS.contains(result)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "unknown audit result");
        }
        if (action != null && !action.matches("^[A-Z_]{2,64}$")) {
            throw ApiException.badRequest("VALIDATION_FAILED", "invalid audit action");
        }
        StringBuilder filter = new StringBuilder(" WHERE tenant_id = :t");
        if (action != null) {
            filter.append(" AND action = :a");
        }
        if (result != null) {
            filter.append(" AND result = :r");
        }
        var query = jdbc.sql("""
                SELECT id, actor_id, actor_type, action, resource_type, resource_id, result, error_code, trace_id,
                       created_at FROM audit_logs""" + filter + """
                 ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset
                """).param("t", admin.tenantId()).param("size", size).param("offset", (long) page * size);
        var count = jdbc.sql("SELECT count(*) FROM audit_logs" + filter).param("t", admin.tenantId());
        if (action != null) {
            query = query.param("a", action);
            count = count.param("a", action);
        }
        if (result != null) {
            query = query.param("r", result);
            count = count.param("r", result);
        }
        List<AuditLogView> items = query.query((rs, n) -> new AuditLogView(rs.getObject("id", UUID.class),
                rs.getObject("actor_id", UUID.class), rs.getString("actor_type"), rs.getString("action"),
                rs.getString("resource_type"), rs.getObject("resource_id", UUID.class), rs.getString("result"),
                rs.getString("error_code"), rs.getString("trace_id"), rs.getObject("created_at", OffsetDateTime.class)))
                .list();
        return new PageResponse<>(items, page, size, count.query(Long.class).single());
    }

    @Transactional(readOnly = true)
    public AuditSummary auditSummary(CurrentUser admin, int days) {
        int window = Math.max(1, Math.min(days, 90));
        Map<String, Long> byResult = new java.util.TreeMap<>();
        for (String r : RESULTS) {
            byResult.put(r, 0L);
        }
        jdbc.sql("""
                SELECT result, count(*) AS c FROM audit_logs
                 WHERE tenant_id = :t AND created_at >= now() - make_interval(days => :d) GROUP BY result
                """).param("t", admin.tenantId()).param("d", window)
                .query((rs, n) -> Map.entry(rs.getString("result"), rs.getLong("c"))).list()
                .forEach(e -> byResult.put(e.getKey(), e.getValue()));
        List<ActionCount> top = jdbc.sql("""
                SELECT action, result, count(*) AS c FROM audit_logs
                 WHERE tenant_id = :t AND created_at >= now() - make_interval(days => :d)
                 GROUP BY action, result ORDER BY c DESC, action, result LIMIT 15
                """).param("t", admin.tenantId()).param("d", window)
                .query((rs, n) -> new ActionCount(rs.getString("action"), rs.getString("result"), rs.getLong("c")))
                .list();
        long total = byResult.values().stream().mapToLong(Long::longValue).sum();
        return new AuditSummary(window, total, byResult, top);
    }

    @Transactional(readOnly = true)
    public List<ModelPolicyView> modelPolicies(CurrentUser admin) {
        Map<String, ModelPolicyView> rows = new java.util.HashMap<>();
        jdbc.sql("""
                SELECT classification, allowed_provider, fallback_policy, version, updated_at FROM model_policies
                 WHERE tenant_id = :t
                """).param("t", admin.tenantId())
                .query((rs, n) -> new ModelPolicyView(rs.getString("classification"), rs.getString("allowed_provider"),
                        rs.getString("fallback_policy"), rs.getLong("version"),
                        rs.getObject("updated_at", OffsetDateTime.class)))
                .list().forEach(v -> rows.put(v.classification(), v));
        List<ModelPolicyView> out = new ArrayList<>();
        for (String c : CLASSIFICATIONS) {
            // a missing row is the fail-closed default the model router applies (local only, no fallback)
            out.add(rows.getOrDefault(c, new ModelPolicyView(c, "LOCAL", "DENY", -1, null)));
        }
        return out;
    }

    /**
     * Replaces policy rows with optimistic locking. Only PUBLIC may ever allow the cloud model; the
     * database check constraint enforces the same rule, so a bypass of this method still fails closed.
     */
    @Transactional
    public List<ModelPolicyView> updateModelPolicies(CurrentUser admin, List<ModelPolicyUpdate> updates) {
        if (updates == null || updates.isEmpty() || updates.size() > CLASSIFICATIONS.size()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "between 1 and 4 policies are required");
        }
        Set<String> seen = new HashSet<>();
        List<ApiException.Violation> violations = new ArrayList<>();
        for (int i = 0; i < updates.size(); i++) {
            ModelPolicyUpdate u = updates.get(i);
            String at = "[" + i + "]";
            if (u == null || !CLASSIFICATIONS.contains(u.classification()) || !seen.add(u.classification())) {
                violations.add(new ApiException.Violation(at + ".classification", "INVALID"));
                continue;
            }
            if (!PROVIDERS.contains(u.allowedProvider())) {
                violations.add(new ApiException.Violation(at + ".allowedProvider", "INVALID"));
            }
            if (!FALLBACKS.contains(u.fallbackPolicy())) {
                violations.add(new ApiException.Violation(at + ".fallbackPolicy", "INVALID"));
            }
            if (u.version() == null) {
                violations.add(new ApiException.Violation(at + ".version", "REQUIRED"));
            }
        }
        if (!violations.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "invalid model policy", violations);
        }
        for (ModelPolicyUpdate u : updates) {
            if (!"PUBLIC".equals(u.classification())
                    && (!"LOCAL".equals(u.allowedProvider()) || !"DENY".equals(u.fallbackPolicy()))) {
                audit.recordIndependent(AuditEntry.user(admin.tenantId(), admin.userId(), "MODEL_POLICY_UPDATE",
                        "MODEL_POLICY", null, "DENIED", "LOCAL_ONLY_CLASSIFICATION",
                        Map.of("classification", u.classification())));
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "LOCAL_ONLY_CLASSIFICATION",
                        "Only PUBLIC data may be sent to a cloud model");
            }
        }
        for (ModelPolicyUpdate u : updates) {
            int changed;
            if (u.version() < 0) {
                // no row yet: create it (a concurrent insert hits the unique key and is a conflict)
                changed = jdbc.sql("""
                        INSERT INTO model_policies (tenant_id, classification, allowed_provider, fallback_policy, updated_by)
                        VALUES (:t, :c, :p, :f, :u) ON CONFLICT (tenant_id, classification) DO NOTHING
                        """).param("t", admin.tenantId()).param("c", u.classification()).param("p", u.allowedProvider())
                        .param("f", u.fallbackPolicy()).param("u", admin.userId()).update();
            } else {
                changed = jdbc.sql("""
                        UPDATE model_policies SET allowed_provider = :p, fallback_policy = :f, updated_by = :u,
                               updated_at = now(), version = version + 1
                         WHERE tenant_id = :t AND classification = :c AND version = :v
                        """).param("t", admin.tenantId()).param("c", u.classification()).param("p", u.allowedProvider())
                        .param("f", u.fallbackPolicy()).param("u", admin.userId()).param("v", u.version()).update();
            }
            if (changed == 0) {
                throw ApiException.versionConflict();
            }
            audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "MODEL_POLICY_UPDATE", "MODEL_POLICY", null,
                    "SUCCESS", null, Map.of("classification", u.classification(), "allowedProvider",
                            u.allowedProvider(), "fallbackPolicy", u.fallbackPolicy())));
        }
        return modelPolicies(admin);
    }
}
