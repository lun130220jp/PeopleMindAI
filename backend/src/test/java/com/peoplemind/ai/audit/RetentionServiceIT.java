package com.peoplemind.ai.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Audit AUD-D5 /: audit logs and AI usage metadata are removed after 90 days, newer rows are kept. */
class RetentionServiceIT extends AbstractIntegrationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    RetentionService retention;
    @Autowired
    AuditService audit;

    UUID apex() {
        return jdbc.sql("SELECT id FROM tenants WHERE code = 'apex'").query(UUID.class).single();
    }

    UUID auditRow(UUID tenant, int ageDays) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO audit_logs (id, tenant_id, actor_type, action, result, created_at)
                VALUES (:id, :t, 'SYSTEM', 'IT_RETENTION_PROBE', 'SUCCESS', now() - make_interval(days => :age))
                """).param("id", id).param("t", tenant).param("age", ageDays).update();
        return id;
    }

    UUID invocationRow(UUID tenant, int ageDays) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO ai_invocations (id, tenant_id, operation, provider, model_id, duration_ms, cost_status,
                                            status, created_at)
                VALUES (:id, :t, 'CHAT', 'LOCAL', 'it-retention', 10, 'NOT_MEASURED', 'SUCCESS',
                        now() - make_interval(days => :age))
                """).param("id", id).param("t", tenant).param("age", ageDays).update();
        return id;
    }

    boolean exists(String table, UUID id) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE id = :id").param("id", id).query(Long.class)
                .single() == 1;
    }

    @Test
    void purgeRemovesOnlyRowsOlderThanTheRetentionWindowAndAuditsTheRun() {
        UUID tenant = apex();
        UUID oldAudit = auditRow(tenant, 120);
        UUID keptAudit = auditRow(tenant, 60);
        UUID oldInvocation = invocationRow(tenant, 120);
        UUID keptInvocation = invocationRow(tenant, 60);

        Map<String, Integer> removed = retention.purge();

        assertThat(removed.get("audit_logs")).isGreaterThanOrEqualTo(1);
        assertThat(removed.get("ai_invocations")).isGreaterThanOrEqualTo(1);
        assertThat(exists("audit_logs", oldAudit)).isFalse();
        assertThat(exists("audit_logs", keptAudit)).isTrue();
        assertThat(exists("ai_invocations", oldInvocation)).isFalse();
        assertThat(exists("ai_invocations", keptInvocation)).isTrue();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_logs WHERE action = 'RETENTION_PURGE' AND actor_type = 'SYSTEM'
                   AND (details ->> 'audit_logs')::int >= 1 AND (details ->> 'auditDays')::int = 90
                """).query(Long.class).single()).isPositive();

        // a second run has nothing left to remove (idempotent)
        Map<String, Integer> again = retention.purge();
        assertThat(again.get("ai_invocations")).isZero();
    }

    @Test
    void theRuntimeRoleStillCannotDeleteAuditRowsDirectlyOrShortenTheWindow() {
        UUID recent = auditRow(apex(), 1);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM audit_logs WHERE id = :id").param("id", recent).update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.sql("SELECT purge_expired_audit_logs(30)").query(Integer.class).single())
                .rootCause().hasMessageContaining("at least 90 days");
        assertThatThrownBy(() -> new RetentionService(jdbc, audit, 30, 90))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new RetentionService(jdbc, audit, 90, 0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(exists("audit_logs", recent)).isTrue();
    }
}
