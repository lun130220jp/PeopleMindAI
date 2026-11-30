package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.permission.PermissionService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The PostgreSQL-authorised search corpus of one user: READY active versions of
 * non-deleted documents the user can READ right now. Computed per request - never cached - so a revoked grant,
 * a removed group membership or a deleted document takes effect on the next question.
 */
@Component
public class AuthorizedCorpus {

    private final JdbcClient jdbc;
    private final PermissionService permissions;

    public AuthorizedCorpus(JdbcClient jdbc, PermissionService permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    public record AuthorizedVersion(UUID documentId, UUID versionId, UUID knowledgeBaseId, String title,
            int versionNumber, Classification classification) {
    }

    /** Authorised active versions keyed by version id. */
    public Map<UUID, AuthorizedVersion> activeVersions(CurrentUser user) {
        List<AuthorizedVersion> candidates = jdbc.sql("""
                SELECT d.id AS document_id, v.id AS version_id, d.knowledge_base_id, d.title, v.version_number,
                       v.classification
                  FROM documents d
                  JOIN document_versions v ON v.tenant_id = d.tenant_id AND v.id = d.active_version_id
                 WHERE d.tenant_id = :t AND d.status = 'READY' AND d.deleted_at IS NULL AND v.status = 'READY'
                """).param("t", user.tenantId())
                .query((rs, n) -> new AuthorizedVersion(rs.getObject("document_id", UUID.class),
                        rs.getObject("version_id", UUID.class), rs.getObject("knowledge_base_id", UUID.class),
                        rs.getString("title"), rs.getInt("version_number"),
                        Classification.valueOf(rs.getString("classification"))))
                .list();
        Set<UUID> readable = permissions.readableDocuments(user,
                candidates.stream().map(AuthorizedVersion::documentId).toList());
        Map<UUID, AuthorizedVersion> out = new LinkedHashMap<>();
        for (AuthorizedVersion v : candidates) {
            if (readable.contains(v.documentId())) {
                out.put(v.versionId(), v);
            }
        }
        return out;
    }
}
