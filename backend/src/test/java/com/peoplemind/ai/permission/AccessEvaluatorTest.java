package com.peoplemind.ai.permission;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.permission.AccessEvaluator.AclMode;
import com.peoplemind.ai.permission.AccessEvaluator.DocumentAcl;
import com.peoplemind.ai.permission.AccessEvaluator.Grant;
import com.peoplemind.ai.permission.AccessEvaluator.KnowledgeBaseAcl;
import com.peoplemind.ai.permission.AccessEvaluator.Permission;
import com.peoplemind.ai.permission.AccessEvaluator.PrincipalType;
import com.peoplemind.ai.permission.AccessEvaluator.Subject;
import com.peoplemind.ai.permission.AccessEvaluator.Visibility;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** ACL rules. */
class AccessEvaluatorTest {

    static final UUID TENANT = UUID.randomUUID();
    static final UUID OTHER_TENANT = UUID.randomUUID();
    static final UUID ROLE_HR = UUID.randomUUID();
    static final UUID GROUP_IT = UUID.randomUUID();
    static final UUID OWNER = UUID.randomUUID();
    final Subject employee = new Subject(TENANT, UUID.randomUUID(), Set.of(), Set.of());
    final Subject hr = new Subject(TENANT, UUID.randomUUID(), Set.of(ROLE_HR), Set.of());
    final Subject itMember = new Subject(TENANT, UUID.randomUUID(), Set.of(), Set.of(GROUP_IT));
    final Subject owner = new Subject(TENANT, OWNER, Set.of(), Set.of());

    KnowledgeBaseAcl kb(Visibility v, Grant... grants) {
        return new KnowledgeBaseAcl(TENANT, OWNER, v, List.of(grants));
    }

    DocumentAcl doc(AclMode mode, Grant... grants) {
        return new DocumentAcl(TENANT, UUID.randomUUID(), OWNER, mode, false, List.of(grants));
    }

    static Grant grant(PrincipalType type, UUID id, Permission p) {
        return new Grant(TENANT, type, id, p);
    }

    @Test
    void hierarchyManageImpliesWriteImpliesRead() {
        assertThat(Permission.MANAGE.implies(Permission.WRITE)).isTrue();
        assertThat(Permission.WRITE.implies(Permission.READ)).isTrue();
        assertThat(Permission.READ.implies(Permission.WRITE)).isFalse();
        assertThat(Permission.WRITE.implies(Permission.MANAGE)).isFalse();
    }

    @Test
    void tenantVisibilityGivesReadOnlyAndOwnerManages() {
        KnowledgeBaseAcl kb = kb(Visibility.TENANT);
        assertThat(AccessEvaluator.effective(employee, kb)).contains(Permission.READ);
        assertThat(AccessEvaluator.allows(AccessEvaluator.effective(employee, kb), Permission.WRITE)).isFalse();
        assertThat(AccessEvaluator.effective(owner, kb)).contains(Permission.MANAGE);
    }

    @Test
    void restrictedKnowledgeBaseNeedsAGrantByUserRoleGroupOrTenant() {
        assertThat(AccessEvaluator.effective(employee, kb(Visibility.RESTRICTED))).isEmpty();
        assertThat(AccessEvaluator.effective(hr, kb(Visibility.RESTRICTED, grant(PrincipalType.ROLE, ROLE_HR, Permission.WRITE))))
                .contains(Permission.WRITE);
        assertThat(AccessEvaluator.effective(itMember, kb(Visibility.RESTRICTED, grant(PrincipalType.GROUP, GROUP_IT, Permission.READ))))
                .contains(Permission.READ);
        assertThat(AccessEvaluator.effective(employee, kb(Visibility.RESTRICTED,
                grant(PrincipalType.USER, employee.userId(), Permission.MANAGE)))).contains(Permission.MANAGE);
        assertThat(AccessEvaluator.effective(employee, kb(Visibility.RESTRICTED,
                grant(PrincipalType.TENANT_MEMBER, TENANT, Permission.READ)))).contains(Permission.READ);
        // the strongest of several matching grants wins
        assertThat(AccessEvaluator.effective(hr, kb(Visibility.TENANT, grant(PrincipalType.ROLE, ROLE_HR, Permission.WRITE))))
                .contains(Permission.WRITE);
    }

    @Test
    void tenantBoundaryAlwaysWins() {
        Subject foreigner = new Subject(OTHER_TENANT, OWNER, Set.of(ROLE_HR), Set.of(GROUP_IT));
        KnowledgeBaseAcl kb = kb(Visibility.TENANT, grant(PrincipalType.ROLE, ROLE_HR, Permission.MANAGE));
        // same user id and role id values, but another tenant: no access at all
        assertThat(AccessEvaluator.effective(foreigner, kb)).isEmpty();
        assertThat(AccessEvaluator.effective(foreigner, kb, doc(AclMode.INHERIT))).isEmpty();
        // a grant row carrying another tenant id is ignored
        KnowledgeBaseAcl poisoned = kb(Visibility.RESTRICTED,
                new Grant(OTHER_TENANT, PrincipalType.USER, employee.userId(), Permission.READ));
        assertThat(AccessEvaluator.effective(employee, poisoned)).isEmpty();
    }

    @Test
    void inheritDocumentUsesKnowledgeBasePermission() {
        KnowledgeBaseAcl kb = kb(Visibility.RESTRICTED, grant(PrincipalType.GROUP, GROUP_IT, Permission.WRITE));
        assertThat(AccessEvaluator.effective(itMember, kb, doc(AclMode.INHERIT))).contains(Permission.WRITE);
        assertThat(AccessEvaluator.effective(employee, kb, doc(AclMode.INHERIT))).isEmpty();
    }

    @Test
    void restrictedDocumentNeedsKnowledgeBaseReadAndExplicitGrant() {
        KnowledgeBaseAcl tenantKb = kb(Visibility.TENANT);
        DocumentAcl restricted = doc(AclMode.RESTRICTED, grant(PrincipalType.ROLE, ROLE_HR, Permission.READ));
        assertThat(AccessEvaluator.effective(hr, tenantKb, restricted)).contains(Permission.READ);
        assertThat(AccessEvaluator.effective(employee, tenantKb, restricted)).isEmpty();
        // a document grant without knowledge-base access is not enough
        KnowledgeBaseAcl closedKb = kb(Visibility.RESTRICTED);
        assertThat(AccessEvaluator.effective(hr, closedKb, restricted)).isEmpty();
        // knowledge-base MANAGE alone does not open a restricted document
        KnowledgeBaseAcl managedKb = kb(Visibility.RESTRICTED, grant(PrincipalType.USER, employee.userId(), Permission.MANAGE));
        assertThat(AccessEvaluator.effective(employee, managedKb, restricted)).isEmpty();
        // the document owner manages it while still able to read the knowledge base
        assertThat(AccessEvaluator.effective(owner, tenantKb, restricted)).contains(Permission.MANAGE);
    }

    @Test
    void deletedDocumentsAreInaccessibleEvenToOwners() {
        DocumentAcl deleted = new DocumentAcl(TENANT, UUID.randomUUID(), OWNER, AclMode.INHERIT, true, List.of());
        assertThat(AccessEvaluator.effective(owner, kb(Visibility.TENANT), deleted)).isEmpty();
    }

    @Test
    void nullInputsFailClosed() {
        assertThat(AccessEvaluator.effective(null, kb(Visibility.TENANT))).isEmpty();
        assertThat(AccessEvaluator.allows(Optional.empty(), Permission.READ)).isFalse();
    }
}
