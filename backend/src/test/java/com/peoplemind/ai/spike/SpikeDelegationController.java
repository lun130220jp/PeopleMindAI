package com.peoplemind.ai.spike;

import com.peoplemind.ai.mcp.security.DelegationTokenService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** spike only: lets the Python spike obtain a delegation token with its service secret. */
@RestController
@Profile("spike")
public class SpikeDelegationController {

    private final DelegationTokenService tokens;

    public SpikeDelegationController(DelegationTokenService tokens) {
        this.tokens = tokens;
    }

    @PostMapping("/internal/v1/jobs/spike-delegation-token")
    @PreAuthorize("hasRole('AGENT_SERVICE')")
    public Map<String, Object> issue(@RequestBody Map<String, String> body) {
        var t = tokens.issue(UUID.randomUUID(), UUID.fromString(body.get("tenant_id")),
                UUID.fromString(body.get("actor_id")), List.of("mcp:tools"));
        return Map.of("token", t.token(), "expires_at", t.expiresAt().toString());
    }
}
