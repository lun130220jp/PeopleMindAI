package com.peoplemind.ai.mcp.security;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Issues short-lived delegation tokens bound to a job, tenant, actor and scope.
 * The audience differs from user tokens so a delegation token can never be replayed against /api.
 */
@Service
public class DelegationTokenService {

    public static final String MCP_AUDIENCE = "peoplemind-mcp";

    private final JwtEncoder encoder;
    private final PeopleMindProperties props;
    private final Clock clock;

    public DelegationTokenService(JwtEncoder encoder, PeopleMindProperties props, Clock clock) {
        this.encoder = encoder;
        this.props = props;
        this.clock = clock;
    }

    /** Claim carrying the job execution version: a token of an older (fenced-off) execution is useless. */
    public static final String EXECUTION_VERSION_CLAIM = "exv";

    public IssuedToken issue(UUID jobId, UUID tenantId, UUID actorId, List<String> scopes) {
        return issue(jobId, tenantId, actorId, null, scopes);
    }

    public IssuedToken issue(UUID jobId, UUID tenantId, UUID actorId, Long executionVersion, List<String> scopes) {
        Instant now = clock.instant();
        Instant exp = now.plusSeconds(props.security().delegationTokenTtlSeconds());
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .issuer(props.security().issuer())
                .audience(List.of(MCP_AUDIENCE))
                .subject(actorId.toString())
                .issuedAt(now)
                .expiresAt(exp)
                .id(UUID.randomUUID().toString())
                .claim("tenant_id", tenantId.toString())
                .claim("job_id", jobId.toString())
                .claim("scope", String.join(" ", scopes));
        if (executionVersion != null) {
            builder.claim(EXECUTION_VERSION_CLAIM, executionVersion);
        }
        JwtClaimsSet claims = builder.build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        String value = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(value, exp);
    }

    public record IssuedToken(String token, Instant expiresAt) {
    }
}
