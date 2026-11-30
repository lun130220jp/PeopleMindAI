package com.peoplemind.ai.identity;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.UserTokenService;
import com.peoplemind.ai.common.security.UserTokenService.IssuedToken;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Username + password + tenant code login. Unknown tenant, unknown user, wrong password and disabled
 * account all return the same generic 401 after a BCrypt comparison of similar cost, so responses do not reveal
 * which part was wrong.
 */
@Service
public class AuthService {

    private final IdentityRepository identities;
    private final PasswordEncoder encoder;
    private final UserTokenService tokens;
    private final LoginRateLimiter rateLimiter;
    private final AuditService audit;
    private final Clock clock;
    private final String dummyHash;

    public AuthService(IdentityRepository identities, PasswordEncoder encoder, UserTokenService tokens,
            LoginRateLimiter rateLimiter, AuditService audit, Clock clock) {
        this.identities = identities;
        this.encoder = encoder;
        this.tokens = tokens;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
        this.clock = clock;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    public LoginResult login(String rawTenantCode, String rawUsername, String password, String clientIp) {
        String tenantCode = rawTenantCode.trim().toLowerCase(Locale.ROOT);
        String username = rawUsername.trim().toLowerCase(Locale.ROOT);
        LoginRateLimiter.Decision decision = rateLimiter.acquire(clientIp, tenantCode, username);
        if (!decision.allowed()) {
            // one audit row per throttled key and window, not per request
            if (decision.auditRejection()) {
                audit.recordIndependent(new AuditEntry(null, null, "ANONYMOUS", "AUTH_LOGIN", "USER", null, "DENIED",
                        "RATE_LIMITED", Map.of("tenantCode", tenantCode, "clientNetwork", networkPrefix(clientIp))));
            }
            throw new RateLimitedException(decision.retryAfterSeconds());
        }
        Optional<IdentityRepository.TenantRow> tenant = identities.findActiveTenant(tenantCode);
        Optional<IdentityRepository.LoginRow> user = tenant.flatMap(t -> identities.findLoginUser(t.id(), username));
        boolean lengthOk = PasswordPolicy.withinBcryptLimit(password);
        // always run one BCrypt comparison so timing is similar for unknown tenants/users
        String hash = user.map(IdentityRepository.LoginRow::passwordHash).orElse(dummyHash);
        boolean matches = encoder.matches(lengthOk ? password : "x", hash) && lengthOk;
        if (user.isEmpty() || !matches || !user.get().enabled()) {
            audit.recordIndependent(new AuditEntry(tenant.map(IdentityRepository.TenantRow::id).orElse(null),
                    user.map(IdentityRepository.LoginRow::id).orElse(null), "ANONYMOUS", "AUTH_LOGIN", "USER",
                    user.map(IdentityRepository.LoginRow::id).orElse(null), "FAILURE", "INVALID_CREDENTIALS",
                    Map.of("tenantCode", tenantCode, "clientNetwork", networkPrefix(clientIp))));
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid tenant, username or password");
        }
        UUID tenantId = tenant.get().id();
        UUID userId = user.get().id();
        IssuedToken token = tokens.issue(userId, tenantId);
        CurrentUser principal = identities.loadPrincipal(userId, tenantId, token.jti(), token.expiresAt())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS",
                        "Invalid tenant, username or password"));
        audit.recordIndependent(AuditEntry.user(tenantId, userId, "AUTH_LOGIN", "USER", userId, "SUCCESS", null,
                Map.of("tokenId", token.jti().toString())));
        return new LoginResult(token, principal);
    }

    @Transactional
    public void logout(CurrentUser user) {
        identities.revoke(user.tokenId(), user.tenantId(), user.userId(), user.tokenExpiresAt());
        audit.record(AuditEntry.user(user.tenantId(), user.userId(), "AUTH_LOGOUT", "USER", user.userId(), "SUCCESS",
                null, Map.of("tokenId", user.tokenId().toString())));
    }

    /** Revocation rows are only needed until the token would have expired anyway. */
    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT5M")
    public void purgeRevocations() {
        identities.purgeExpiredRevocations(clock.instant());
    }

    /**
     * Truncated client network for failed-login audit: IPv4 /24, IPv6 first 3 groups (48). The full
     * address is not stored (personal data minimisation).
     */
    static String networkPrefix(String ip) {
        if (ip == null || ip.isBlank()) {
            return "unknown";
        }
        if (ip.indexOf(':') >= 0) {
            String[] g = ip.split(":", -1);
            return g.length >= 3 ? g[0] + ":" + g[1] + ":" + g[2] + "::/48" : "unknown";
        }
        int last = ip.lastIndexOf('.');
        return last > 0 && ip.chars().filter(c -> c == '.').count() == 3 ? ip.substring(0, last) + ".0/24" : "unknown";
    }

    public record LoginResult(IssuedToken token, CurrentUser user) {
    }

    public static class RateLimitedException extends ApiException {
        private final long retryAfterSeconds;

        public RateLimitedException(long retryAfterSeconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many login attempts; retry later");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
