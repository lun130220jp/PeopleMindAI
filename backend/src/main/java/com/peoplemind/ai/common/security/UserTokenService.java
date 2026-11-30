package com.peoplemind.ai.common.security;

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
 * Issues short-lived RS256 user access tokens. Claims are deliberately minimal: roles and groups are
 * NOT embedded; they are reloaded from PostgreSQL per request so revocation and role changes apply immediately.
 */
@Service
public class UserTokenService {

    public static final String KEY_ID = "peoplemind-rs256-1";
    private final JwtEncoder encoder;
    private final PeopleMindProperties props;
    private final Clock clock;

    public UserTokenService(JwtEncoder encoder, PeopleMindProperties props, Clock clock) {
        this.encoder = encoder;
        this.props = props;
        this.clock = clock;
    }

    public IssuedToken issue(UUID userId, UUID tenantId) {
        Instant now = clock.instant();
        long ttl = props.security().tokenTtlSeconds();
        UUID jti = UUID.randomUUID();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.security().issuer())
                .subject(userId.toString())
                .audience(List.of(props.security().audience()))
                .issuedAt(now)
                .expiresAt(now.plusSeconds(ttl))
                .id(jti.toString())
                .claim("tenant_id", tenantId.toString())
                .build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(KEY_ID).type("JWT").build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, ttl, jti, now.plusSeconds(ttl));
    }

    public record IssuedToken(String value, long expiresIn, UUID jti, Instant expiresAt) {
    }
}
