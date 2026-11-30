package com.peoplemind.ai.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates internal service callers (Python worker, n8n) with independent random secrets
 * sent as {@code Authorization: Service <secret>}. Comparison is constant-time. Each secret maps
 * to exactly one service principal with a fixed, minimal authority.
 */
public class ServiceCredentialFilter extends OncePerRequestFilter {

    public static final String SCHEME = "Service ";

    private final Map<String, String> secretToPrincipal;

    /** Minimum secret length (generate-secrets.sh produces 64 hex chars). */
    public static final int MIN_SECRET_LENGTH = 32;

    private ServiceCredentialFilter(Map<String, String> secretToPrincipal) {
        this.secretToPrincipal = Map.copyOf(secretToPrincipal);
    }

    /**
     * Builds the filter from principal → secret. A blank secret disables that principal. Fails fast on short
     * secrets or on two principals sharing one secret (which would silently merge their identities).
     */
    public static ServiceCredentialFilter fromPrincipalSecrets(Map<String, String> principalToSecret) {
        Map<String, String> bySecret = new java.util.HashMap<>();
        for (var e : principalToSecret.entrySet()) {
            String secret = e.getValue();
            if (secret == null || secret.isBlank()) {
                continue;
            }
            if (secret.length() < MIN_SECRET_LENGTH) {
                throw new IllegalStateException("Service secret for " + e.getKey() + " is shorter than "
                        + MIN_SECRET_LENGTH + " characters");
            }
            if (bySecret.putIfAbsent(secret, e.getKey()) != null) {
                throw new IllegalStateException("Service principals must use different secrets: "
                        + bySecret.get(secret) + " and " + e.getKey());
            }
        }
        return new ServiceCredentialFilter(bySecret);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith(SCHEME)) {
            String presented = header.substring(SCHEME.length()).trim();
            String principal = match(presented);
            if (principal != null) {
                var auth = new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + principal)));
                SecurityContextHolder.getContext().setAuthentication(auth);
            }
        }
        chain.doFilter(request, response);
    }

    private String match(String presented) {
        byte[] p = presented.getBytes(StandardCharsets.UTF_8);
        String found = null;
        for (var e : secretToPrincipal.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) {
                continue;
            }
            // evaluate every entry to keep timing independent of which secret matched
            if (MessageDigest.isEqual(p, e.getKey().getBytes(StandardCharsets.UTF_8))) {
                found = e.getValue();
            }
        }
        return found;
    }
}
