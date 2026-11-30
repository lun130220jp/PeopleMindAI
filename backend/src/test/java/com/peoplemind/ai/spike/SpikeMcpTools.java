package com.peoplemind.ai.spike;

import java.util.Map;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

/**
 * spike only (profile "spike"): proves that an MCP STATELESS tool executed on the
 * servlet request thread can read the delegation identity from Spring Security, rather than
 * trusting any identity field sent in the tool arguments.
 */
@Component
@Profile("spike")
public class SpikeMcpTools {

    @McpTool(name = "spike_whoami", description = "Spike: echo the delegation identity bound to this call")
    public Map<String, Object> whoami(
            @McpToolParam(description = "free text echoed back", required = false) String note,
            @McpToolParam(description = "deliberately spoofable tenant id; MUST be ignored", required = false)
            String tenantId) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwt)) {
            throw new IllegalStateException("no delegation identity on MCP thread");
        }
        return Map.of(
                "thread", Thread.currentThread().toString(),
                "actor_id", jwt.getToken().getSubject(),
                "tenant_id", jwt.getToken().getClaimAsString("tenant_id"),
                "job_id", jwt.getToken().getClaimAsString("job_id"),
                "scope", jwt.getToken().getClaimAsString("scope"),
                "ignored_argument_tenant_id", String.valueOf(tenantId),
                "note", String.valueOf(note));
    }
}
