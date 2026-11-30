package com.peoplemind.ai.identity;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant administration of users and roles. Every statement is scoped to the caller's tenant; a user
 * id from another tenant behaves exactly like a nonexistent id (404).
 */
@Service
public class UserAdminService {

    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final AuditService audit;

    public UserAdminService(JdbcClient jdbc, PasswordEncoder encoder, AuditService audit) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResponse<UserView> list(CurrentUser admin, int page, int size) {
        long total = jdbc.sql("SELECT count(*) FROM users WHERE tenant_id = :t").param("t", admin.tenantId())
                .query(Long.class).single();
        List<UserView> items = jdbc.sql("""
                SELECT id, username, display_name, enabled FROM users WHERE tenant_id = :t
                 ORDER BY username LIMIT :limit OFFSET :offset
                """)
                .param("t", admin.tenantId()).param("limit", size).param("offset", (long) page * size)
                .query((rs, n) -> new UserView(rs.getObject("id", UUID.class), rs.getString("username"),
                        rs.getString("display_name"), rs.getBoolean("enabled"), List.of()))
                .list();
        Map<UUID, List<String>> roles = rolesFor(admin.tenantId(), items.stream().map(UserView::id).toList());
        return new PageResponse<>(items.stream()
                .map(u -> u.withRoles(roles.getOrDefault(u.id(), List.of()))).toList(), page, size, total);
    }

    @Transactional
    public UUID create(CurrentUser admin, String rawUsername, String password, String displayName, List<RoleCode> roleCodes) {
        String username = rawUsername.toLowerCase(Locale.ROOT);
        if (roleCodes.contains(RoleCode.REPORT_SCHEDULER)) {
            throw serviceRoleReserved();
        }
        // the name of the per-tenant report service principal: a human account with it would block the schedule
        if (com.peoplemind.ai.report.ReportService.SCHEDULER_USERNAME.equals(username)) {
            throw new ApiException(HttpStatus.CONFLICT, "USERNAME_RESERVED", "This username is reserved");
        }
        if (!PasswordPolicy.acceptable(password)) {
            throw ApiException.badRequest("WEAK_PASSWORD",
                    "Password must be 12+ characters with letters and digits and at most 72 bytes");
        }
        UUID id;
        try {
            id = jdbc.sql("""
                    INSERT INTO users (tenant_id, username, password_hash, display_name)
                    VALUES (:t, :u, :h, :d) RETURNING id
                    """)
                    .param("t", admin.tenantId()).param("u", username).param("h", encoder.encode(password))
                    .param("d", displayName == null || displayName.isBlank() ? username : displayName.trim())
                    .query(UUID.class).single();
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN", "Username already exists in this tenant");
        }
        Set<RoleCode> codes = new LinkedHashSet<>(roleCodes);
        for (RoleCode code : codes) {
            jdbc.sql("""
                    INSERT INTO user_roles (tenant_id, user_id, role_id)
                    SELECT :t, :u, r.id FROM roles r WHERE r.tenant_id = :t AND r.code = :code
                    """)
                    .param("t", admin.tenantId()).param("u", id).param("code", code.name()).update();
        }
        bumpPermissionVersion(admin.tenantId());
        audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "USER_CREATE", "USER", id, "SUCCESS", null,
                Map.of("username", username, "roles", codes.stream().map(Enum::name).sorted().toList())));
        return id;
    }

    @Transactional
    public UserView replaceRoles(CurrentUser admin, UUID userId, List<UUID> roleIds) {
        lockTenant(admin.tenantId());
        lockUser(admin.tenantId(), userId);
        Set<UUID> requested = new LinkedHashSet<>(roleIds);
        Map<UUID, String> valid = new HashMap<>();
        if (!requested.isEmpty()) {
            jdbc.sql("SELECT id, code FROM roles WHERE tenant_id = :t AND id IN (:ids)")
                    .param("t", admin.tenantId()).param("ids", requested)
                    .query(rs -> {
                        valid.put(rs.getObject("id", UUID.class), rs.getString("code"));
                    });
        }
        if (valid.size() != requested.size()) {
            // role ids from another tenant are indistinguishable from unknown ids
            throw ApiException.badRequest("UNKNOWN_ROLE", "One or more roles do not exist");
        }
        if (valid.containsValue(RoleCode.REPORT_SCHEDULER.name()) || isServicePrincipal(admin.tenantId(), userId)) {
            // the Report Scheduler is a system principal (ADR-018): a human never receives its role and
            // its own role set is fixed - an admin can only disable it
            throw serviceRoleReserved();
        }
        boolean keepsAdmin = valid.containsValue(RoleCode.ADMIN.name());
        if (userId.equals(admin.userId()) && !keepsAdmin) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SELF_ADMIN_REMOVAL",
                    "Administrators cannot remove their own ADMIN role");
        }
        List<String> before = rolesFor(admin.tenantId(), List.of(userId)).getOrDefault(userId, List.of());
        if (userId.equals(admin.userId()) && !before.containsAll(valid.values())) {
            // Tenant Admin alone does not grant access to private HR data; another admin must grant it
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SELF_ROLE_ESCALATION",
                    "Administrators cannot grant additional roles to themselves");
        }
        jdbc.sql("DELETE FROM user_roles WHERE tenant_id = :t AND user_id = :u")
                .param("t", admin.tenantId()).param("u", userId).update();
        for (UUID roleId : requested) {
            jdbc.sql("INSERT INTO user_roles (tenant_id, user_id, role_id) VALUES (:t, :u, :r)")
                    .param("t", admin.tenantId()).param("u", userId).param("r", roleId).update();
        }
        if (!keepsAdmin) {
            ensureAnotherEnabledAdmin(admin.tenantId());
        }
        touchUser(admin.tenantId(), userId);
        bumpPermissionVersion(admin.tenantId());
        List<String> after = valid.values().stream().sorted().toList();
        audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "USER_ROLES_UPDATE", "USER", userId, "SUCCESS",
                null, Map.of("before", before, "after", after)));
        return get(admin.tenantId(), userId);
    }

    @Transactional
    public UserView setEnabled(CurrentUser admin, UUID userId, boolean enabled) {
        lockTenant(admin.tenantId());
        lockUser(admin.tenantId(), userId);
        if (userId.equals(admin.userId()) && !enabled) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SELF_DISABLE", "Administrators cannot disable themselves");
        }
        jdbc.sql("UPDATE users SET enabled = :e, version = version + 1, updated_at = now() WHERE tenant_id = :t AND id = :u")
                .param("e", enabled).param("t", admin.tenantId()).param("u", userId).update();
        if (!enabled) {
            ensureAnotherEnabledAdmin(admin.tenantId());
        }
        bumpPermissionVersion(admin.tenantId());
        audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), enabled ? "USER_ENABLE" : "USER_DISABLE", "USER",
                userId, "SUCCESS", null, Map.of()));
        return get(admin.tenantId(), userId);
    }

    @Transactional(readOnly = true)
    public List<RoleView> roles(CurrentUser admin) {
        return jdbc.sql("SELECT id, code, name FROM roles WHERE tenant_id = :t ORDER BY code")
                .param("t", admin.tenantId())
                .query((rs, n) -> new RoleView(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name")))
                .list();
    }

    private UserView get(UUID tenantId, UUID userId) {
        UserView u = jdbc.sql("SELECT id, username, display_name, enabled FROM users WHERE tenant_id = :t AND id = :u")
                .param("t", tenantId).param("u", userId)
                .query((rs, n) -> new UserView(rs.getObject("id", UUID.class), rs.getString("username"),
                        rs.getString("display_name"), rs.getBoolean("enabled"), List.of()))
                .optional().orElseThrow(ApiException::notFound);
        return u.withRoles(rolesFor(tenantId, List.of(userId)).getOrDefault(userId, List.of()));
    }

    /**
     * Serialises administrator-membership changes per tenant (lock order: tenant, then user) so two admins demoting
     * or disabling each other concurrently cannot both pass the last-admin check.
     */
    private void lockTenant(UUID tenantId) {
        jdbc.sql("SELECT id FROM tenants WHERE id = :t FOR UPDATE").param("t", tenantId).query(UUID.class).single();
    }

    private boolean isServicePrincipal(UUID tenantId, UUID userId) {
        return jdbc.sql("SELECT principal_type = 'SERVICE' FROM users WHERE tenant_id = :t AND id = :u")
                .param("t", tenantId).param("u", userId).query(Boolean.class).optional().orElse(false);
    }

    private static ApiException serviceRoleReserved() {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SERVICE_ROLE_RESERVED",
                "The Report Scheduler role belongs to the system scheduler principal only");
    }

    private void lockUser(UUID tenantId, UUID userId) {
        jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND id = :u FOR UPDATE")
                .param("t", tenantId).param("u", userId).query(UUID.class).optional()
                .orElseThrow(ApiException::notFound);
    }

    private void touchUser(UUID tenantId, UUID userId) {
        jdbc.sql("UPDATE users SET version = version + 1, updated_at = now() WHERE tenant_id = :t AND id = :u")
                .param("t", tenantId).param("u", userId).update();
    }

    /** A tenant must always keep at least one enabled administrator. */
    private void ensureAnotherEnabledAdmin(UUID tenantId) {
        long admins = jdbc.sql("""
                SELECT count(*) FROM users u
                  JOIN user_roles ur ON ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                  JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id AND r.code = 'ADMIN'
                 WHERE u.tenant_id = :t AND u.enabled
                """).param("t", tenantId).query(Long.class).single();
        if (admins == 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "LAST_ADMIN", "The tenant must keep an enabled administrator");
        }
    }

    private void bumpPermissionVersion(UUID tenantId) {
        jdbc.sql("UPDATE tenants SET permission_version = permission_version + 1, updated_at = now() WHERE id = :t")
                .param("t", tenantId).update();
    }

    private Map<UUID, List<String>> rolesFor(UUID tenantId, List<UUID> userIds) {
        Map<UUID, List<String>> result = new HashMap<>();
        if (userIds.isEmpty()) {
            return result;
        }
        jdbc.sql("""
                SELECT ur.user_id, r.code FROM user_roles ur
                  JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id
                 WHERE ur.tenant_id = :t AND ur.user_id IN (:ids) ORDER BY r.code
                """)
                .param("t", tenantId).param("ids", userIds)
                .query(rs -> {
                    result.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new ArrayList<>())
                            .add(rs.getString("code"));
                });
        return result;
    }

    public record UserView(UUID id, String username, String displayName, boolean enabled, List<String> roles) {
        UserView withRoles(List<String> r) {
            return new UserView(id, username, displayName, enabled, List.copyOf(r));
        }
    }

    public record RoleView(UUID id, String code, String name) {
    }
}
