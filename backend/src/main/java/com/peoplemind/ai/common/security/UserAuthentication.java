package com.peoplemind.ai.common.security;

import java.util.Collection;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/** Authentication for /api/v1 requests: a verified web JWT plus the freshly loaded {@link CurrentUser}. */
public class UserAuthentication extends AbstractAuthenticationToken {

    private final CurrentUser user;
    private final transient Jwt jwt;

    public UserAuthentication(CurrentUser user, Jwt jwt, Collection<? extends GrantedAuthority> authorities) {
        super(authorities);
        this.user = user;
        this.jwt = jwt;
        setAuthenticated(true);
    }

    @Override
    public CurrentUser getPrincipal() {
        return user;
    }

    @Override
    public Object getCredentials() {
        return jwt;
    }

    @Override
    public String getName() {
        return user.userId().toString();
    }
}
