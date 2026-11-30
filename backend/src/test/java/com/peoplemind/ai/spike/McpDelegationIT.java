package com.peoplemind.ai.spike;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.mcp.security.DelegationTokenService;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

/**
 * Spike 0.4 as an automated test: a delegation token reaches the MCP endpoint, the tool sees the
 * token identity, and a tenant id passed as a tool argument is ignored. Uses test-only spike beans.
 */
@ActiveProfiles("spike")
class McpDelegationIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    DelegationTokenService tokens;

    record Result(int status, String body) {
    }

    Result post(String authorization, String json) {
        var spec = RestClient.create("http://localhost:" + port).post().uri("/internal/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM);
        if (authorization != null) {
            spec = spec.header("Authorization", authorization);
        }
        return spec.body(json).exchange((req, res) -> new Result(res.getStatusCode().value(),
                new String(res.getBody().readAllBytes())));
    }

    @Test
    void delegationTokenBindsTenantAndIgnoresSpoofedArgument() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        String token = tokens.issue(UUID.randomUUID(), tenant, actor, List.of("mcp:tools")).token();
        Result r = post("Bearer " + token, """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"spike_whoami","arguments":{"note":"hi","tenantId":"00000000-0000-0000-0000-000000000666"}}}
                """);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains(tenant.toString()).contains(actor.toString());
        // the spoofed id is only echoed in the "ignored" field, never used as the identity
        assertThat(r.body()).contains("ignored_argument_tenant_id");
        assertThat(r.body().replace("00000000-0000-0000-0000-000000000666", "")).contains(tenant.toString());
    }

    @Test
    void tokenWithoutMcpScopeIsForbidden() {
        String token = tokens.issue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of("other")).token();
        Result r = post("Bearer " + token, """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""");
        assertThat(r.status()).isEqualTo(403);
    }
}
