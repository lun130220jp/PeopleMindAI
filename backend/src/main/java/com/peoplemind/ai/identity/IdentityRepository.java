package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Identity queries. Every query carries an explicit tenant predicate. */
@Repository
public class IdentityRepository {

    private final JdbcClient jdbc;

    public IdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<TenantRow> findActiveTenant(String code) {
        return jdbc.sql("SELECT id, code FROM tenants WHERE code = :code AND status = 'ACTIVE'")
                .param("code", code)
                .query((rs, n) -> new TenantRow(rs.getObject("id", UUID.class), rs.getString("code")))
                .optional();
    }

    public Optional<LoginRow> findLoginUser(UUID tenantId, String username) {
        return jdbc.sql("""
                SELECT id, password_hash, enabled FROM users
                 WHERE tenant_id = :t AND username = :u AND principal_type = 'HUMAN'
                """)
                .param("t", tenantId).param("u", username)
                .query((rs, n) -> new LoginRow(rs.getObject("id", UUID.class), rs.getString("password_hash"),
                        rs.getBoolean("enabled")))
                .optional();
    }

    /** Reloads the principal; empty when the user is disabled/deleted or the tenant is not ACTIVE. */
    public Optional<CurrentUser> loadPrincipal(UUID userId, UUID tenantId, UUID jti, Instant expiresAt) {
        Optional<BaseRow> base = jdbc.sql("""
                SELECT u.id, u.tenant_id, t.code, u.username, u.display_name, e.id AS employee_id
                  FROM users u
                  JOIN tenants t ON t.id = u.tenant_id AND t.status = 'ACTIVE'
                  LEFT JOIN employees e ON e.tenant_id = u.tenant_id AND e.user_id = u.id
                 WHERE u.id = :id AND u.tenant_id = :t AND u.enabled
                """)
                .param("id", userId).param("t", tenantId)
                .query((rs, n) -> new BaseRow(rs.getString("code"), rs.getString("username"), rs.getString("display_name"),
                        rs.getObject("employee_id", UUID.class)))
                .optional();
        if (base.isEmpty()) {
            return Optional.empty();
        }
        Set<RoleCode> roles = new HashSet<>();
        Set<UUID> roleIds = new HashSet<>();
        jdbc.sql("""
                SELECT r.id, r.code FROM user_roles ur JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id
                 WHERE ur.tenant_id = :t AND ur.user_id = :u
                """)
                .param("t", tenantId).param("u", userId)
                .query(rs -> {
                    roleIds.add(rs.getObject("id", UUID.class));
                    roles.add(RoleCode.valueOf(rs.getString("code")));
                });
        Set<UUID> groupIds = new HashSet<>(jdbc.sql(
                        "SELECT group_id FROM group_members WHERE tenant_id = :t AND user_id = :u")
                .param("t", tenantId).param("u", userId)
                .query(UUID.class).list());
        BaseRow b = base.get();
        return Optional.of(new CurrentUser(userId, tenantId, b.tenantCode(), b.username(), b.displayName(),
                b.employeeId(), roles, roleIds, groupIds, jti, expiresAt));
    }

    public boolean isRevoked(UUID jti) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM revoked_tokens WHERE jti = :jti)")
                .param("jti", jti).query(Boolean.class).single();
    }

    public void revoke(UUID jti, UUID tenantId, UUID userId, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO revoked_tokens (jti, tenant_id, user_id, expires_at) VALUES (:jti, :t, :u, :exp)
                ON CONFLICT (jti) DO NOTHING
                """)
                .param("jti", jti).param("t", tenantId).param("u", userId)
                .param("exp", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .update();
    }

    public int purgeExpiredRevocations(Instant now) {
        return jdbc.sql("DELETE FROM revoked_tokens WHERE expires_at < :now")
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).update();
    }

    public record TenantRow(UUID id, String code) {
    }

    public record LoginRow(UUID id, String passwordHash, boolean enabled) {
    }

    private record BaseRow(String tenantCode, String username, String displayName, UUID employeeId) {
    }
}
