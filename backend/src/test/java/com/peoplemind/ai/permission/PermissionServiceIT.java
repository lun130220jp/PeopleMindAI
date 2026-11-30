package com.peoplemind.ai.permission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.permission.AccessEvaluator.Permission;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** against the real schema: ACL rows are read with tenant filters; no access is a 404, too little is 403. */
class PermissionServiceIT extends AbstractIntegrationTest {

    static final UUID APEX = UUID.fromString("a4bad9cb-5465-5512-8406-0a09541ccc0a");
    static final UUID NOVA = UUID.fromString("3473066c-5cca-5f33-a348-9f6d4df399f5");
    static final UUID ALICE = UUID.fromString("72a05947-2763-5139-8cc3-f4bd2382ad63");
    static final UUID DAVID = UUID.fromString("da43111d-ae07-5e38-a1af-5c369be88f22");
    static final UUID MARY = UUID.fromString("df0305d9-43b8-5c27-a185-cb0c23f5fabf");
    static final UUID TOM = UUID.fromString("f5fcbf1f-5b72-59ce-ac81-1d314479551a");

    @Autowired
    PermissionService permissions;
    @Autowired
    IdentityRepository identity;
    @Autowired
    JdbcClient jdbc;

    UUID hrKb;
    UUID hrDoc;
    UUID restrictedDoc;
    UUID tenantKb;

    CurrentUser user(UUID tenant, UUID id) {
        return identity.loadPrincipal(id, tenant, UUID.randomUUID(), Instant.now().plusSeconds(600)).orElseThrow();
    }

    UUID kb(UUID tenant, UUID owner, String visibility) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO knowledge_bases (id, tenant_id, name, owner_id, visibility) VALUES (:id, :t, :n, :o, :v)")
                .param("id", id).param("t", tenant).param("n", "kb-" + id).param("o", owner).param("v", visibility)
                .update();
        return id;
    }

    UUID doc(UUID tenant, UUID kb, UUID owner, String aclMode) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO documents (id, tenant_id, knowledge_base_id, owner_id, title, acl_mode) "
                + "VALUES (:id, :t, :kb, :o, 'doc', :m)")
                .param("id", id).param("t", tenant).param("kb", kb).param("o", owner).param("m", aclMode).update();
        return id;
    }

    void grant(UUID tenant, String resourceType, UUID resource, String principalType, UUID principal, String permission) {
        jdbc.sql("INSERT INTO access_grants (tenant_id, resource_type, resource_id, principal_type, principal_id, permission) "
                + "VALUES (:t, :rt, :r, :pt, :p, :perm)")
                .param("t", tenant).param("rt", resourceType).param("r", resource).param("pt", principalType)
                .param("p", principal).param("perm", permission).update();
    }

    UUID roleId(UUID tenant, String code) {
        return jdbc.sql("SELECT id FROM roles WHERE tenant_id = :t AND code = :c").param("t", tenant).param("c", code)
                .query(UUID.class).single();
    }

    @BeforeEach
    void data() {
        hrKb = kb(APEX, ALICE, "RESTRICTED");
        grant(APEX, "KNOWLEDGE_BASE", hrKb, "ROLE", roleId(APEX, "HR"), "WRITE");
        hrDoc = doc(APEX, hrKb, ALICE, "INHERIT");
        tenantKb = kb(APEX, ALICE, "TENANT");
        restrictedDoc = doc(APEX, tenantKb, ALICE, "RESTRICTED");
        grant(APEX, "DOCUMENT", restrictedDoc, "USER", MARY, "READ");
    }

    @Test
    void roleGrantOpensRestrictedKnowledgeBaseAndInheritingDocuments() {
        CurrentUser mary = user(APEX, MARY);
        assertThat(permissions.knowledgeBasePermission(mary, hrKb)).contains(Permission.WRITE);
        assertThat(permissions.documentPermission(mary, hrDoc)).contains(Permission.WRITE);
        permissions.requireDocument(mary, hrDoc, Permission.READ);
        assertThatThrownBy(() -> permissions.requireKnowledgeBase(mary, hrKb, Permission.MANAGE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void noAccessIsIndistinguishableFromNotFound() {
        CurrentUser david = user(APEX, DAVID);
        assertThat(permissions.knowledgeBasePermission(david, hrKb)).isEmpty();
        assertThatThrownBy(() -> permissions.requireDocument(david, hrDoc, Permission.READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> permissions.requireDocument(david, UUID.randomUUID(), Permission.READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        // tenant-wide KB: David reads it but not the restricted document inside
        assertThat(permissions.knowledgeBasePermission(david, tenantKb)).contains(Permission.READ);
        assertThat(permissions.documentPermission(david, restrictedDoc)).isEmpty();
        assertThat(permissions.documentPermission(user(APEX, MARY), restrictedDoc)).contains(Permission.READ);
    }

    @Test
    void crossTenantAccessIsAlwaysNotFound() {
        CurrentUser tom = user(NOVA, TOM);
        assertThat(permissions.knowledgeBasePermission(tom, tenantKb)).isEmpty();
        assertThatThrownBy(() -> permissions.requireKnowledgeBase(tom, hrKb, Permission.READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        // a Nova grant row naming the Apex KB is refused by the same-tenant trigger (defence in depth)
        assertThatThrownBy(() -> grant(NOVA, "KNOWLEDGE_BASE", tenantKb, "USER", TOM, "MANAGE"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("does not belong to tenant");
        assertThat(permissions.knowledgeBasePermission(tom, tenantKb)).isEmpty();
    }

    @Test
    void groupGrantsAndSoftDeletedDocuments() {
        UUID group = UUID.randomUUID();
        jdbc.sql("INSERT INTO groups (id, tenant_id, name) VALUES (:id, :t, :n)").param("id", group).param("t", APEX)
                .param("n", "g-" + group).update();
        jdbc.sql("INSERT INTO group_members (tenant_id, group_id, user_id) VALUES (:t, :g, :u)").param("t", APEX)
                .param("g", group).param("u", DAVID).update();
        UUID kb = kb(APEX, ALICE, "RESTRICTED");
        grant(APEX, "KNOWLEDGE_BASE", kb, "GROUP", group, "READ");
        UUID d = doc(APEX, kb, ALICE, "INHERIT");
        CurrentUser david = user(APEX, DAVID);
        assertThat(permissions.documentPermission(david, d)).contains(Permission.READ);
        jdbc.sql("UPDATE documents SET deleted_at = now(), status = 'DELETED' WHERE id = :id").param("id", d).update();
        assertThat(permissions.documentPermission(david, d)).isEmpty();
        assertThat(permissions.documentPermission(user(APEX, ALICE), d)).isEmpty();
    }
}
