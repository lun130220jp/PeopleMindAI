package com.peoplemind.ai.common.security;

import com.peoplemind.ai.identity.IdentityRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Component;

/**
 * Turns a cryptographically valid web token into a {@link UserAuthentication}. Fails closed (401) when the token
 * was revoked by logout, the user was disabled or deleted, or the tenant is no longer ACTIVE. Roles and groups are
 * read from PostgreSQL, not from the token.
 */
@Component
public class UserJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private final IdentityRepository identities;

    public UserJwtAuthenticationConverter(IdentityRepository identities) {
        this.identities = identities;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        UUID userId;
        UUID tenantId;
        UUID jti;
        try {
            userId = UUID.fromString(jwt.getSubject());
            tenantId = UUID.fromString(jwt.getClaimAsString("tenant_id"));
            jti = UUID.fromString(jwt.getId());
        } catch (RuntimeException e) {
            throw new InvalidBearerTokenException("Malformed token claims");
        }
        if (identities.isRevoked(jti)) {
            throw new InvalidBearerTokenException("Token revoked");
        }
        CurrentUser user = identities.loadPrincipal(userId, tenantId, jti, jwt.getExpiresAt())
                .orElseThrow(() -> new InvalidBearerTokenException("Account not active"));
        List<GrantedAuthority> authorities = user.roles().stream()
                .map(r -> (GrantedAuthority) new SimpleGrantedAuthority(r.authority())).toList();
        return new UserAuthentication(user, jwt, authorities);
    }
}
