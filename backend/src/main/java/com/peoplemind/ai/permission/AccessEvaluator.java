package com.peoplemind.ai.permission;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Pure ACL decision logic, free of I/O so every rule is unit-tested.
 * <ul>
 *   <li>The tenant boundary always wins: a subject never has any permission on another tenant's resource.</li>
 *   <li>Hierarchy: MANAGE implies WRITE implies READ. Owners hold MANAGE.</li>
 *   <li>Knowledge base: TENANT visibility gives every member implicit READ; RESTRICTED needs a grant.</li>
 *   <li>Document INHERIT: the knowledge-base permission applies.</li>
 *   <li>Document RESTRICTED: needs READ on the knowledge base AND an explicit document grant (or ownership).
 *       Knowledge-base MANAGE alone does not open restricted documents.</li>
 *   <li>Deleted documents are inaccessible. The ADMIN role has no implicit content access.</li>
 * </ul>
 */
public final class AccessEvaluator {

    private AccessEvaluator() {
    }

    public enum Permission {
        READ, WRITE, MANAGE;

        public boolean implies(Permission required) {
            return ordinal() >= required.ordinal();
        }
    }

    public enum PrincipalType { USER, ROLE, GROUP, TENANT_MEMBER }

    public enum Visibility { TENANT, RESTRICTED }

    public enum AclMode { INHERIT, RESTRICTED }

    public record Subject(UUID tenantId, UUID userId, Set<UUID> roleIds, Set<UUID> groupIds) {
        public Subject {
            roleIds = Set.copyOf(roleIds);
            groupIds = Set.copyOf(groupIds);
        }
    }

    public record Grant(UUID tenantId, PrincipalType principalType, UUID principalId, Permission permission) {
    }

    public record KnowledgeBaseAcl(UUID tenantId, UUID ownerId, Visibility visibility, List<Grant> grants) {
        public KnowledgeBaseAcl {
            grants = List.copyOf(grants);
        }
    }

    public record DocumentAcl(UUID tenantId, UUID knowledgeBaseId, UUID ownerId, AclMode aclMode, boolean deleted,
            List<Grant> grants) {
        public DocumentAcl {
            grants = List.copyOf(grants);
        }
    }

    public static Optional<Permission> effective(Subject s, KnowledgeBaseAcl kb) {
        if (s == null || kb == null || !s.tenantId().equals(kb.tenantId())) {
            return Optional.empty();
        }
        Permission best = null;
        if (s.userId().equals(kb.ownerId())) {
            best = Permission.MANAGE;
        }
        if (kb.visibility() == Visibility.TENANT) {
            best = max(best, Permission.READ);
        }
        best = max(best, fromGrants(s, kb.tenantId(), kb.grants()));
        return Optional.ofNullable(best);
    }

    public static Optional<Permission> effective(Subject s, KnowledgeBaseAcl kb, DocumentAcl doc) {
        if (s == null || kb == null || doc == null || doc.deleted()
                || !s.tenantId().equals(kb.tenantId()) || !s.tenantId().equals(doc.tenantId())) {
            return Optional.empty();
        }
        Optional<Permission> kbPermission = effective(s, kb);
        if (kbPermission.isEmpty()) {
            return Optional.empty();
        }
        Permission docPermission = s.userId().equals(doc.ownerId()) ? Permission.MANAGE : null;
        docPermission = max(docPermission, fromGrants(s, doc.tenantId(), doc.grants()));
        if (doc.aclMode() == AclMode.INHERIT) {
            return Optional.of(max(kbPermission.get(), docPermission));
        }
        return Optional.ofNullable(docPermission);
    }

    public static boolean allows(Optional<Permission> effective, Permission required) {
        return effective.map(p -> p.implies(required)).orElse(false);
    }

    private static Permission fromGrants(Subject s, UUID resourceTenant, Collection<Grant> grants) {
        Permission best = null;
        for (Grant g : grants) {
            if (!resourceTenant.equals(g.tenantId()) || !matches(s, g)) {
                continue;
            }
            best = max(best, g.permission());
        }
        return best;
    }

    private static boolean matches(Subject s, Grant g) {
        return switch (g.principalType()) {
            case USER -> s.userId().equals(g.principalId());
            case ROLE -> s.roleIds().contains(g.principalId());
            case GROUP -> s.groupIds().contains(g.principalId());
            case TENANT_MEMBER -> s.tenantId().equals(g.principalId());
        };
    }

    private static Permission max(Permission a, Permission b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.implies(b) ? a : b;
    }
}
