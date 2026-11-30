package com.peoplemind.ai.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * / L16: the application connects with a DML-only runtime role. Audit logs are append-only and the
 * runtime role cannot run DDL; Flyway (owner role) applied every migration successfully.
 */
class DatabaseRolesIT extends AbstractIntegrationTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void applicationUsesTheRuntimeRoleNotTheOwner() {
        assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("peoplemind_app");
        assertThat(jdbc.sql("SELECT rolsuper OR rolcreaterole OR rolcreatedb FROM pg_roles WHERE rolname = current_user")
                .query(Boolean.class).single()).isFalse();
    }

    @Autowired
    org.flywaydb.core.Flyway flyway;

    @Test
    void allMigrationsAppliedCleanlyByTheOwnerRole() {
        var applied = flyway.info().applied();
        assertThat(java.util.Arrays.stream(applied).map(m -> m.getVersion().getVersion() + ":" + m.getState().isApplied()
                + ":" + m.getState().isFailed()).toList()).containsExactly("001:true:false", "002:true:false",
                "003:true:false", "004:true:false", "005:true:false", "006:true:false", "007:true:false",
                "008:true:false", "009:true:false", "010:true:false", "011:true:false", "012:true:false",
                "013:true:false", "014:true:false", "015:true:false", "016:true:false", "017:true:false");
        assertThat(flyway.info().pending()).isEmpty();
        // the runtime role cannot even read (or rewrite) the migration history
        assertThatThrownBy(() -> jdbc.sql("SELECT count(*) FROM flyway_schema_history").query(Integer.class).single())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void leavePoliciesCannotExceedTheAgentContractCap() {
        // V013: the agent contracts allow at most 10 working days per request
        assertThatThrownBy(() -> jdbc.sql("UPDATE leave_policies SET max_days_per_request = 11").update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_leave_policies_max");
        assertThat(jdbc.sql("SELECT max(max_days_per_request) FROM leave_policies").query(Integer.class).single())
                .isLessThanOrEqualTo(10);
    }

    @Test
    void auditLogsAreAppendOnlyForTheRuntimeRole() {
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'DEMO_SEED'").query(Integer.class).single())
                .isEqualTo(1);
        assertThatThrownBy(() -> jdbc.sql("UPDATE audit_logs SET action = 'TAMPERED'").update())
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM audit_logs").update()).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE audit_logs").update()).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("SELECT purge_expired_audit_logs(30)").query(Integer.class).single())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void runtimeRoleCannotRunDdl() {
        assertThatThrownBy(() -> jdbc.sql("CREATE TABLE evil (id int)").update()).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("DROP TABLE leave_requests").update()).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("ALTER TABLE users ADD COLUMN x int").update())
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM flyway_schema_history").update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void passwordsAreStoredAsBcryptHashesOnly() {
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE password_hash NOT LIKE '$2%'").query(Integer.class).single())
                .isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM users").query(Integer.class).single()).isGreaterThanOrEqualTo(10);
    }
}
