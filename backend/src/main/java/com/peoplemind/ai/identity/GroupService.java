package com.peoplemind.ai.identity;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant groups used as ACL principals. */
@Service
public class GroupService {

    private final JdbcClient jdbc;
    private final AuditService audit;

    public GroupService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResponse<GroupView> list(CurrentUser admin, int page, int size) {
        long total = jdbc.sql("SELECT count(*) FROM groups WHERE tenant_id = :t").param("t", admin.tenantId())
                .query(Long.class).single();
        List<GroupView> items = jdbc.sql("""
                SELECT g.id, g.name, (SELECT count(*) FROM group_members m WHERE m.tenant_id = g.tenant_id AND m.group_id = g.id) AS members
                  FROM groups g WHERE g.tenant_id = :t ORDER BY lower(g.name) LIMIT :limit OFFSET :offset
                """)
                .param("t", admin.tenantId()).param("limit", size).param("offset", (long) page * size)
                .query((rs, n) -> new GroupView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("members")))
                .list();
        return new PageResponse<>(items, page, size, total);
    }

    @Transactional
    public UUID create(CurrentUser admin, String name) {
        try {
            UUID id = jdbc.sql("INSERT INTO groups (tenant_id, name) VALUES (:t, :n) RETURNING id")
                    .param("t", admin.tenantId()).param("n", name.trim()).query(UUID.class).single();
            audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "GROUP_CREATE", "GROUP", id, "SUCCESS", null,
                    Map.of("name", name.trim())));
            return id;
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "GROUP_NAME_TAKEN", "A group with this name already exists");
        }
    }

    @Transactional
    public GroupView replaceMembers(CurrentUser admin, UUID groupId, List<UUID> userIds) {
        jdbc.sql("SELECT id FROM groups WHERE tenant_id = :t AND id = :g FOR UPDATE")
                .param("t", admin.tenantId()).param("g", groupId).query(UUID.class).optional()
                .orElseThrow(ApiException::notFound);
        Set<UUID> requested = new LinkedHashSet<>(userIds);
        if (!requested.isEmpty()) {
            long found = jdbc.sql("SELECT count(*) FROM users WHERE tenant_id = :t AND id IN (:ids)")
                    .param("t", admin.tenantId()).param("ids", requested).query(Long.class).single();
            if (found != requested.size()) {
                // users of other tenants are treated as unknown ids
                throw ApiException.badRequest("UNKNOWN_USER", "One or more users do not exist");
            }
        }
        jdbc.sql("DELETE FROM group_members WHERE tenant_id = :t AND group_id = :g")
                .param("t", admin.tenantId()).param("g", groupId).update();
        for (UUID userId : requested) {
            jdbc.sql("INSERT INTO group_members (tenant_id, group_id, user_id) VALUES (:t, :g, :u)")
                    .param("t", admin.tenantId()).param("g", groupId).param("u", userId).update();
        }
        jdbc.sql("UPDATE groups SET version = version + 1, updated_at = now() WHERE tenant_id = :t AND id = :g")
                .param("t", admin.tenantId()).param("g", groupId).update();
        jdbc.sql("UPDATE tenants SET permission_version = permission_version + 1, updated_at = now() WHERE id = :t")
                .param("t", admin.tenantId()).update();
        audit.record(AuditEntry.user(admin.tenantId(), admin.userId(), "GROUP_MEMBERS_REPLACE", "GROUP", groupId,
                "SUCCESS", null, Map.of("memberCount", requested.size())));
        return jdbc.sql("""
                SELECT g.id, g.name, (SELECT count(*) FROM group_members m WHERE m.tenant_id = g.tenant_id AND m.group_id = g.id) AS members
                  FROM groups g WHERE g.tenant_id = :t AND g.id = :g
                """)
                .param("t", admin.tenantId()).param("g", groupId)
                .query((rs, n) -> new GroupView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("members")))
                .single();
    }

    public record GroupView(UUID id, String name, int memberCount) {
    }
}
