package com.peoplemind.ai.permission;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.permission.AccessEvaluator.AclMode;
import com.peoplemind.ai.permission.AccessEvaluator.DocumentAcl;
import com.peoplemind.ai.permission.AccessEvaluator.Grant;
import com.peoplemind.ai.permission.AccessEvaluator.KnowledgeBaseAcl;
import com.peoplemind.ai.permission.AccessEvaluator.Permission;
import com.peoplemind.ai.permission.AccessEvaluator.PrincipalType;
import com.peoplemind.ai.permission.AccessEvaluator.Subject;
import com.peoplemind.ai.permission.AccessEvaluator.Visibility;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Loads ACL facts from PostgreSQL (always filtered by the caller's tenant) and delegates the decision to
 * {@link AccessEvaluator}. Unreadable resources are reported as 404 so their existence is not disclosed; a
 * readable resource lacking the requested permission gives 403.
 */
@Service
public class PermissionService {

    private final JdbcClient jdbc;

    public PermissionService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static Subject subject(CurrentUser u) {
        return new Subject(u.tenantId(), u.userId(), u.roleIds(), u.groupIds());
    }

    public Optional<Permission> knowledgeBasePermission(CurrentUser user, UUID kbId) {
        return loadKb(user.tenantId(), kbId).flatMap(kb -> AccessEvaluator.effective(subject(user), kb));
    }

    public Optional<Permission> documentPermission(CurrentUser user, UUID documentId) {
        Optional<DocumentAcl> doc = loadDocument(user.tenantId(), documentId);
        if (doc.isEmpty()) {
            return Optional.empty();
        }
        return loadKb(user.tenantId(), doc.get().knowledgeBaseId())
                .flatMap(kb -> AccessEvaluator.effective(subject(user), kb, doc.get()));
    }

    public void requireKnowledgeBase(CurrentUser user, UUID kbId, Permission required) {
        require(knowledgeBasePermission(user, kbId), required);
    }

    public void requireDocument(CurrentUser user, UUID documentId, Permission required) {
        require(documentPermission(user, documentId), required);
    }

    private static void require(Optional<Permission> effective, Permission required) {
        if (effective.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!effective.get().implies(required)) {
            throw ApiException.forbidden();
        }
    }

    /**
     * Bulk READ check for retrieval: returns the subset of the given documents the user
     * may read now. Three queries regardless of the number of documents; deleted documents are never readable.
     */
    public Set<UUID> readableDocuments(CurrentUser user, Collection<UUID> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return Set.of();
        }
        UUID tenant = user.tenantId();
        record Doc(UUID id, DocumentAcl acl) {
        }
        List<Doc> docs = jdbc.sql("""
                SELECT id, tenant_id, knowledge_base_id, owner_id, acl_mode,
                       (deleted_at IS NOT NULL OR status = 'DELETED') AS deleted
                  FROM documents WHERE tenant_id = :t AND id IN (:ids)
                """).param("t", tenant).param("ids", List.copyOf(documentIds))
                .query((rs, n) -> new Doc(rs.getObject("id", UUID.class), new DocumentAcl(
                        rs.getObject("tenant_id", UUID.class), rs.getObject("knowledge_base_id", UUID.class),
                        rs.getObject("owner_id", UUID.class), AclMode.valueOf(rs.getString("acl_mode")),
                        rs.getBoolean("deleted"), List.of())))
                .list();
        if (docs.isEmpty()) {
            return Set.of();
        }
        Set<UUID> kbIds = new HashSet<>();
        docs.forEach(d -> kbIds.add(d.acl().knowledgeBaseId()));
        Map<UUID, KnowledgeBaseAcl> kbs = new HashMap<>();
        jdbc.sql("SELECT id, tenant_id, owner_id, visibility FROM knowledge_bases WHERE tenant_id = :t AND id IN (:ids)")
                .param("t", tenant).param("ids", List.copyOf(kbIds))
                .query((rs, n) -> kbs.put(rs.getObject("id", UUID.class), new KnowledgeBaseAcl(
                        rs.getObject("tenant_id", UUID.class), rs.getObject("owner_id", UUID.class),
                        Visibility.valueOf(rs.getString("visibility")), List.of())))
                .list();
        List<UUID> docIds = docs.stream().map(Doc::id).toList();
        Map<UUID, List<Grant>> grants = new HashMap<>();
        // the resource type is matched explicitly: a grant applies only to the kind of resource
        // it was created for, even though ids are UUIDs and cannot collide in practice
        jdbc.sql("""
                SELECT resource_type, resource_id, tenant_id, principal_type, principal_id, permission FROM access_grants
                 WHERE tenant_id = :t
                   AND ((resource_type = 'KNOWLEDGE_BASE' AND resource_id IN (:kbs))
                        OR (resource_type = 'DOCUMENT' AND resource_id IN (:docs)))
                """).param("t", tenant).param("kbs", List.copyOf(kbIds)).param("docs", docIds)
                .query((rs, n) -> grants.computeIfAbsent(rs.getObject("resource_id", UUID.class), k -> new ArrayList<>())
                        .add(new Grant(rs.getObject("tenant_id", UUID.class),
                                PrincipalType.valueOf(rs.getString("principal_type")),
                                rs.getObject("principal_id", UUID.class), Permission.valueOf(rs.getString("permission")))))
                .list();
        Subject subject = subject(user);
        Set<UUID> readable = new HashSet<>();
        for (Doc d : docs) {
            KnowledgeBaseAcl kb = kbs.get(d.acl().knowledgeBaseId());
            if (kb == null) {
                continue;
            }
            KnowledgeBaseAcl kbAcl = new KnowledgeBaseAcl(kb.tenantId(), kb.ownerId(), kb.visibility(),
                    grants.getOrDefault(d.acl().knowledgeBaseId(), List.of()));
            DocumentAcl docAcl = new DocumentAcl(d.acl().tenantId(), d.acl().knowledgeBaseId(), d.acl().ownerId(),
                    d.acl().aclMode(), d.acl().deleted(), grants.getOrDefault(d.id(), List.of()));
            if (AccessEvaluator.allows(AccessEvaluator.effective(subject, kbAcl, docAcl), Permission.READ)) {
                readable.add(d.id());
            }
        }
        return readable;
    }

    Optional<KnowledgeBaseAcl> loadKb(UUID tenantId, UUID kbId) {
        return jdbc.sql("SELECT tenant_id, owner_id, visibility FROM knowledge_bases WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", kbId)
                .query((rs, n) -> new KnowledgeBaseAcl(rs.getObject("tenant_id", UUID.class),
                        rs.getObject("owner_id", UUID.class), Visibility.valueOf(rs.getString("visibility")),
                        grants(tenantId, "KNOWLEDGE_BASE", kbId)))
                .optional();
    }

    Optional<DocumentAcl> loadDocument(UUID tenantId, UUID documentId) {
        return jdbc.sql("""
                SELECT tenant_id, knowledge_base_id, owner_id, acl_mode, (deleted_at IS NOT NULL OR status = 'DELETED') AS deleted
                  FROM documents WHERE tenant_id = :t AND id = :id
                """)
                .param("t", tenantId).param("id", documentId)
                .query((rs, n) -> new DocumentAcl(rs.getObject("tenant_id", UUID.class),
                        rs.getObject("knowledge_base_id", UUID.class), rs.getObject("owner_id", UUID.class),
                        AclMode.valueOf(rs.getString("acl_mode")), rs.getBoolean("deleted"),
                        grants(tenantId, "DOCUMENT", documentId)))
                .optional();
    }

    private List<Grant> grants(UUID tenantId, String resourceType, UUID resourceId) {
        return jdbc.sql("""
                SELECT tenant_id, principal_type, principal_id, permission FROM access_grants
                 WHERE tenant_id = :t AND resource_type = :rt AND resource_id = :rid
                """)
                .param("t", tenantId).param("rt", resourceType).param("rid", resourceId)
                .query((rs, n) -> new Grant(rs.getObject("tenant_id", UUID.class),
                        PrincipalType.valueOf(rs.getString("principal_type")), rs.getObject("principal_id", UUID.class),
                        Permission.valueOf(rs.getString("permission"))))
                .list();
    }
}
