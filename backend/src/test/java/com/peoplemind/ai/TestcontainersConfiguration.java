package com.peoplemind.ai;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.qdrant.QdrantContainer;

/**
 * Pinned infrastructure containers for tests and {@link TestPeopleMindApplication}. Image tags match
 * compose.yaml (never {@code latest}). Ollama is not started here: tests that need a real model are tagged
 * {@code live-ai} and use the Compose Ollama service.
 *
 * <p>PostgreSQL mirrors production roles (L16): Flyway migrates as the container owner, while the application
 * datasource uses the DML-only {@code peoplemind_app} role created by {@code db/test-roles.sql}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    public static final String POSTGRES_IMAGE = "postgres:17.12-alpine";
    public static final String QDRANT_IMAGE = "qdrant/qdrant:v1.20.2";
    /** TEST-ONLY password of the runtime role inside the throw-away container. */
    public static final String APP_ROLE = "peoplemind_app";
    public static final String APP_ROLE_TEST_PASSWORD = "test-only-app-role-password";

    @Bean
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(POSTGRES_IMAGE).withDatabaseName("peoplemind")
                .withInitScript("db/test-roles.sql");
    }

    @Bean
    DynamicPropertyRegistrar postgresProperties(PostgreSQLContainer postgres) {
        return registry -> {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", () -> APP_ROLE);
            registry.add("spring.datasource.password", () -> APP_ROLE_TEST_PASSWORD);
            // Flyway is enabled statically in src/test/resources/application.properties
            registry.add("spring.flyway.url", postgres::getJdbcUrl);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
            registry.add("spring.flyway.placeholders.app_role", () -> APP_ROLE);
        };
    }

    @Bean
    @ServiceConnection
    QdrantContainer qdrantContainer() {
        return new QdrantContainer(QDRANT_IMAGE);
    }
}
