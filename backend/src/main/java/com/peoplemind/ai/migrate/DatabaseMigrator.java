package com.peoplemind.ai.migrate;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * One-shot schema migration. Runs as the Compose service {@code backend-migrate}
 * with the schema-owner role {@code DB_MIGRATION_USER} and exits. The long-running backend never receives the
 * owner credentials and runs with {@code spring.flyway.enabled=false}, so a compromised backend process cannot
 * alter the schema or the append-only audit log.
 *
 * <p>Started from the backend image through Spring Boot's {@code PropertiesLauncher} with
 * {@code -Dloader.main=com.peoplemind.ai.migrate.DatabaseMigrator}; no Spring context is created. The Flyway
 * settings mirror {@code spring.flyway.*} in application.yml (locations and the {@code app_role} placeholder).
 */
public final class DatabaseMigrator {

    private DatabaseMigrator() {
    }

    public static void main(String[] args) {
        String host = env("DB_HOST", "localhost");
        String port = env("DB_PORT", "5432");
        String db = required("DB_NAME");
        String user = required("DB_MIGRATION_USER");
        String password = required("DB_MIGRATION_PASSWORD");
        String appRole = required("DB_USER");
        if (!appRole.matches("[a-z_][a-z0-9_]{0,62}")) {
            fail("DB_USER is not a plain PostgreSQL role name");
        }
        Flyway flyway = Flyway.configure()
                .dataSource("jdbc:postgresql://" + host + ":" + port + "/" + db, user, password)
                .locations("classpath:db/migration")
                .placeholders(Map.of("app_role", appRole))
                .load();
        MigrateResult result = flyway.migrate();
        if (!result.success) {
            fail("migration failed");
        }
        System.out.printf("[migrate] schema %s: %d migration(s) applied, current version %s%n", db,
                result.migrationsExecuted, flyway.info().current() == null ? "none" : flyway.info().current().getVersion());
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String required(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            fail(name + " is required");
        }
        return v;
    }

    private static void fail(String message) {
        System.err.println("[migrate] " + message);
        System.exit(1);
    }
}
