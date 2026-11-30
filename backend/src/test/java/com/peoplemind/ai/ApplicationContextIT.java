package com.peoplemind.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.TestSecrets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;

/**
 * baseline: the full context starts on real PostgreSQL + Qdrant and the security chains behave as designed.
 * {@code @AutoConfigureMetrics} keeps the Prometheus registry (Spring Boot tests disable exporters by default).
 */
@AutoConfigureMetrics
class ApplicationContextIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;

    RestClient client() {
        return RestClient.builder().baseUrl("http://localhost:" + port).build();
    }

    HttpStatus status(String method, String path, String authorization) {
        var spec = client().method(org.springframework.http.HttpMethod.valueOf(method)).uri(path);
        if (authorization != null) {
            spec = spec.header("Authorization", authorization);
        }
        return spec.exchange((req, res) -> HttpStatus.valueOf(res.getStatusCode().value()));
    }

    @Test
    void healthIsPublic() {
        assertThat(status("GET", "/actuator/health", null)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void internalServiceApiRequiresCredential() {
        assertThat(status("POST", "/internal/v1/anything", null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status("POST", "/internal/v1/anything", "Service wrong-secret")).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void mcpEndpointRejectsServiceSecretAndMissingToken() {
        assertThat(status("POST", "/internal/mcp", null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        // the static agent secret is not a delegation token
        assertThat(status("POST", "/internal/mcp", "Bearer " + TestSecrets.AGENT_SERVICE_SECRET))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void prometheusMetricsAreExposedForTheInternalScraper() {
        assertThat(status("GET", "/actuator/prometheus", null)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void eachServicePrincipalOnlyReachesItsOwnEndpointFamily() {
        String agent = "Service " + TestSecrets.AGENT_SERVICE_SECRET;
        String n8n = "Service " + TestSecrets.N8N_SERVICE_SECRET;
        // n8n may not use agent endpoints (job claim, model generate)
        assertThat(status("POST", "/internal/v1/jobs/claim", n8n)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status("POST", "/internal/v1/model/generate", n8n)).isEqualTo(HttpStatus.FORBIDDEN);
        // the agent may not use workflow endpoints (notification delivery, finalization)
        assertThat(status("POST", "/internal/v1/workflow/notifications", agent)).isEqualTo(HttpStatus.FORBIDDEN);
        // unknown internal families are denied for everyone
        assertThat(status("POST", "/internal/v1/anything", agent)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status("POST", "/internal/v1/anything", n8n)).isEqualTo(HttpStatus.FORBIDDEN);
        // the right principal passes authorization: since the claim handler exists (204 = nothing to claim,
        // 200 = a queued job of another IT was claimed); since the notification handler exists and rejects the
        // empty body (400 = past authorization, not 401/403)
        assertThat(status("POST", "/internal/v1/jobs/claim", agent)).isIn(HttpStatus.OK, HttpStatus.NO_CONTENT);
        assertThat(status("POST", "/internal/v1/workflow/notifications", n8n)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void unknownPathsAreDenied() {
        assertThat(status("GET", "/actuator/env", null)).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        assertThat(status("GET", "/random", null)).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
    }
}
