package com.peoplemind.ai.common.security;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Authenticated user principal, reloaded from PostgreSQL on every request: the tenant id comes only
 * from the verified token + database, never from request parameters, and role or group changes take effect on
 * the next request.
 */
public record CurrentUser(UUID userId, UUID tenantId, String tenantCode, String username, String displayName,
        UUID employeeId, Set<RoleCode> roles, Set<UUID> roleIds, Set<UUID> groupIds, UUID tokenId,
        Instant tokenExpiresAt) {

    public CurrentUser {
        roles = Set.copyOf(roles);
        roleIds = Set.copyOf(roleIds);
        groupIds = Set.copyOf(groupIds);
    }

    public boolean has(RoleCode role) {
        return roles.contains(role);
    }

    public boolean hasAny(RoleCode... candidates) {
        for (RoleCode c : candidates) {
            if (roles.contains(c)) {
                return true;
            }
        }
        return false;
    }
}
