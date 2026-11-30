package com.peoplemind.ai.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** admin APIs, RBAC and cross-tenant isolation (Apex admin vs Nova data). */
class AdminTenantIsolationIT extends AbstractIntegrationTest {

    static final String NOVA_TENANT = "3473066c-5cca-5f33-a348-9f6d4df399f5";
    static final String NOVA_JACK = "8f77a7c5-d25f-548c-a11f-a4ba85d61a59";
    static final String ALICE = "72a05947-2763-5139-8cc3-f4bd2382ad63";

    static final String NOVA_TOM = "f5fcbf1f-5b72-59ce-ac81-1d314479551a";

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port);
    }

    static List<String> field(JsonNode items, String name) {
        List<String> out = new ArrayList<>();
        items.forEach(n -> out.add(n.path(name).asString()));
        return out;
    }

    @Test
    void adminSeesOnlyOwnTenantAndTenantIdParameterIsIgnored() {
        String alice = api.token("apex", "alice");
        var users = api.get("/api/v1/users?size=100", alice);
        assertThat(users.status()).isEqualTo(200);
        List<String> names = field(users.json().path("items"), "username");
        assertThat(names).contains("alice", "david", "john").doesNotContain("tom", "jack", "amy");
        assertThat(users.raw()).doesNotContain("password");
        var spoofed = api.get("/api/v1/users?size=100&tenantId=" + NOVA_TENANT, alice);
        assertThat(field(spoofed.json().path("items"), "username")).doesNotContain("tom", "jack", "amy");
    }

    @Test
    void apexAdminCannotModifyNovaUsersOrGroups() {
        String alice = api.token("apex", "alice");
        var roles = api.patch("/api/v1/users/" + NOVA_JACK + "/roles", alice, "{\"roleIds\":[]}");
        assertThat(roles.status()).isEqualTo(404);
        var status = api.patch("/api/v1/users/" + NOVA_JACK + "/status", alice, "{\"enabled\":false}");
        assertThat(status.status()).isEqualTo(404);
        assertThat(status.errorCode()).isEqualTo("RESOURCE_NOT_FOUND");

        String tom = api.token("nova", "tom");
        var novaGroup = api.post("/api/v1/groups", tom, "{\"name\":\"Nova Secret Team\"}");
        assertThat(novaGroup.status()).isEqualTo(201);
        String groupId = novaGroup.json().path("groupId").asString();
        var members = api.put("/api/v1/groups/" + groupId + "/members", alice, "{\"userIds\":[\"" + ALICE + "\"]}");
        assertThat(members.status()).isEqualTo(404);
        assertThat(field(api.get("/api/v1/groups?size=100", alice).json().path("items"), "name"))
                .doesNotContain("Nova Secret Team");
        // Nova admin cannot add an Apex user to a Nova group either
        var foreignMember = api.put("/api/v1/groups/" + groupId + "/members", tom, "{\"userIds\":[\"" + ALICE + "\"]}");
        assertThat(foreignMember.status()).isEqualTo(400);
        assertThat(foreignMember.errorCode()).isEqualTo("UNKNOWN_USER");
        // jack still enabled
        assertThat(api.get("/api/v1/auth/me", api.token("nova", "jack")).status()).isEqualTo(200);
    }

    @Test
    void nonAdminsAreForbiddenFromAdminApis() {
        String david = api.token("apex", "david");
        for (String path : List.of("/api/v1/users", "/api/v1/roles", "/api/v1/groups")) {
            var r = api.get(path, david);
            assertThat(r.status()).as(path).isEqualTo(403);
            assertThat(r.errorCode()).isEqualTo("ACCESS_DENIED");
        }
        assertThat(api.post("/api/v1/users", david, Api.json(Map.of("username", "evil", "displayName", "E",
                "password", "Evil-password-2026", "roles", List.of("ADMIN")))).status()).isEqualTo(403);
    }

    @Test
    void userAndRoleAndGroupLifecycle() {
        String alice = api.token("apex", "alice");
        var roles = api.get("/api/v1/roles", alice);
        assertThat(roles.status()).isEqualTo(200);
        assertThat(field(roles.json(), "code")).containsExactlyInAnyOrder("EMPLOYEE", "MANAGER", "HR", "HR_MANAGER",
                "ADMIN", "REPORT_SCHEDULER");
        String hrRoleId = null;
        String employeeRoleId = null;
        for (JsonNode r : roles.json()) {
            if (r.path("code").asString().equals("HR")) {
                hrRoleId = r.path("id").asString();
            }
            if (r.path("code").asString().equals("EMPLOYEE")) {
                employeeRoleId = r.path("id").asString();
            }
        }
        String uname = "newhire" + UUID.randomUUID().toString().substring(0, 6);
        var weak = api.post("/api/v1/users", alice, Api.json(Map.of("username", uname, "displayName", "New Hire",
                "password", "aaaaaaaaaaaaaaa", "roles", List.of("EMPLOYEE"))));
        assertThat(weak.status()).isEqualTo(400);
        assertThat(weak.errorCode()).isEqualTo("WEAK_PASSWORD");
        var created = api.post("/api/v1/users", alice, Api.json(Map.of("username", uname, "displayName", "New Hire",
                "password", "Strong-pass-2026", "roles", List.of("EMPLOYEE"))));
        assertThat(created.status()).isEqualTo(201);
        String id = created.json().path("userId").asString();
        var duplicate = api.post("/api/v1/users", alice, Api.json(Map.of("username", uname.toUpperCase(),
                "displayName", "Dup", "password", "Strong-pass-2026", "roles", List.of("EMPLOYEE"))));
        // upper-case usernames fail the contract pattern; the lower-case duplicate is a conflict
        assertThat(duplicate.status()).isEqualTo(400);
        var duplicateLower = api.post("/api/v1/users", alice, Api.json(Map.of("username", uname,
                "displayName", "Dup", "password", "Strong-pass-2026", "roles", List.of("EMPLOYEE"))));
        assertThat(duplicateLower.status()).isEqualTo(409);
        assertThat(duplicateLower.errorCode()).isEqualTo("USERNAME_TAKEN");

        var updated = api.patch("/api/v1/users/" + id + "/roles", alice,
                "{\"roleIds\":[\"" + employeeRoleId + "\",\"" + hrRoleId + "\"]}");
        assertThat(updated.status()).isEqualTo(200);
        List<String> newRoles = new ArrayList<>();
        updated.json().path("roles").forEach(v -> newRoles.add(v.asString()));
        assertThat(newRoles).containsExactlyInAnyOrder("EMPLOYEE", "HR");
        var unknownRole = api.patch("/api/v1/users/" + id + "/roles", alice,
                "{\"roleIds\":[\"" + UUID.randomUUID() + "\"]}");
        assertThat(unknownRole.status()).isEqualTo(400);
        assertThat(unknownRole.errorCode()).isEqualTo("UNKNOWN_ROLE");

        var group = api.post("/api/v1/groups", alice, "{\"name\":\"Payroll Project\"}");
        assertThat(group.status()).isEqualTo(201);
        var dupGroup = api.post("/api/v1/groups", alice, "{\"name\":\"payroll project\"}");
        assertThat(dupGroup.status()).isEqualTo(409);
        assertThat(dupGroup.errorCode()).isEqualTo("GROUP_NAME_TAKEN");
        var members = api.put("/api/v1/groups/" + group.json().path("groupId").asString() + "/members", alice,
                "{\"userIds\":[\"" + id + "\",\"" + ALICE + "\"]}");
        assertThat(members.status()).isEqualTo(200);
        assertThat(members.json().path("memberCount").asInt()).isEqualTo(2);
    }

    @Test
    void adminCannotRemoveOwnAdminRoleOrDisableThemselves() {
        String alice = api.token("apex", "alice");
        var self = api.patch("/api/v1/users/" + ALICE + "/roles", alice, "{\"roleIds\":[]}");
        assertThat(self.status()).isIn(400, 422);
        String employeeRoleId = null;
        for (JsonNode r : api.get("/api/v1/roles", alice).json()) {
            if (r.path("code").asString().equals("EMPLOYEE")) {
                employeeRoleId = r.path("id").asString();
            }
        }
        var removal = api.patch("/api/v1/users/" + ALICE + "/roles", alice, "{\"roleIds\":[\"" + employeeRoleId + "\"]}");
        assertThat(removal.status()).isEqualTo(422);
        assertThat(removal.errorCode()).isEqualTo("SELF_ADMIN_REMOVAL");
        var disable = api.patch("/api/v1/users/" + ALICE + "/status", alice, "{\"enabled\":false}");
        assertThat(disable.status()).isEqualTo(422);
        assertThat(disable.errorCode()).isEqualTo("SELF_DISABLE");
        assertThat(api.get("/api/v1/auth/me", alice).status()).isEqualTo(200);
    }

    /** Review /: an admin cannot give themselves HR roles (Tenant Admin alone has no HR data access). */
    @Test
    void adminCannotGrantThemselvesBusinessRoles() {
        String alice = api.token("apex", "alice");
        List<String> ids = new ArrayList<>();
        for (JsonNode r : api.get("/api/v1/roles", alice).json()) {
            if (List.of("EMPLOYEE", "ADMIN", "HR_MANAGER").contains(r.path("code").asString())) {
                ids.add(r.path("id").asString());
            }
        }
        var r = api.patch("/api/v1/users/" + ALICE + "/roles", alice, Api.json(Map.of("roleIds", ids)));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.errorCode()).isEqualTo("SELF_ROLE_ESCALATION");
        assertThat(api.get("/api/v1/hr/leave-requests?scope=all", alice).status()).isEqualTo(403);
    }

    String createAdmin(String admin, String username, String password) {
        var created = api.post("/api/v1/users", admin, Api.json(Map.of("username", username, "displayName", username,
                "password", password, "roles", List.of("EMPLOYEE", "ADMIN"))));
        assertThat(created.status()).isEqualTo(201);
        return created.json().path("userId").asString();
    }

    long enabledAdmins(String tenantId) {
        return jdbc.sql("""
                SELECT count(*) FROM users u
                  JOIN user_roles ur ON ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                  JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id AND r.code = 'ADMIN'
                 WHERE u.tenant_id = :t AND u.enabled
                """).param("t", UUID.fromString(tenantId)).query(Long.class).single();
    }

    /**: two admins disabling each other at the same time must not leave the tenant without an admin. */
    @Test
    void concurrentMutualDisableKeepsAnEnabledAdmin() throws Exception {
        String tom = api.token("nova", "tom");
        String suffix = Long.toString(System.nanoTime(), 36);
        String pw = "Race-admin-pass-2026";
        String a1 = createAdmin(tom, "race-a-" + suffix, pw);
        String a2 = createAdmin(tom, "race-b-" + suffix, pw);
        String t1 = api.login("nova", "race-a-" + suffix, pw).json().path("accessToken").asString();
        String t2 = api.login("nova", "race-b-" + suffix, pw).json().path("accessToken").asString();
        // leave exactly the two new admins enabled
        assertThat(api.patch("/api/v1/users/" + NOVA_TOM + "/status", t1, "{\"enabled\":false}").status()).isEqualTo(200);
        try {
            assertThat(enabledAdmins(NOVA_TENANT)).isEqualTo(2);
            CountDownLatch start = new CountDownLatch(1);
            var c1 = CompletableFuture.supplyAsync(() -> {
                await(start);
                return api.patch("/api/v1/users/" + a2 + "/status", t1, "{\"enabled\":false}");
            });
            var c2 = CompletableFuture.supplyAsync(() -> {
                await(start);
                return api.patch("/api/v1/users/" + a1 + "/status", t2, "{\"enabled\":false}");
            });
            start.countDown();
            List<Api.Response> results = List.of(c1.join(), c2.join());
            List<Integer> statuses = results.stream().map(Api.Response::status).toList();
            // the loser either fails the last-admin check (422) or is already disabled when authenticated (401)
            assertThat(statuses.stream().filter(st -> st == 200).count()).isEqualTo(1);
            assertThat(statuses).allMatch(st -> st == 200 || st == 401 || st == 422);
            assertThat(enabledAdmins(NOVA_TENANT)).isEqualTo(1);
        } finally {
            jdbc.sql("UPDATE users SET enabled = true WHERE tenant_id = :t AND id = :u")
                    .param("t", UUID.fromString(NOVA_TENANT)).param("u", UUID.fromString(NOVA_TOM)).update();
        }
        assertThat(api.get("/api/v1/auth/me", tom).status()).isEqualTo(200);
    }

    static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
