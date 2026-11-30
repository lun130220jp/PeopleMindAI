package com.peoplemind.ai.common.security;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/**
 * Access rule for {@code /actuator/prometheus} (audit finding AUD-B1). Before the audit the endpoint was open to every
 * workload on the internal network. Now a scrape is allowed only
 *
 * <ul>
 * <li>with {@code Authorization: Bearer <METRICS_SCRAPE_TOKEN>} (Prometheus reads the token from a Compose secret), or
 * </li>
 * <li>from the loopback interface inside the backend container itself (smoke test, operator {@code docker exec}).</li>
 * </ul>
 *
 * An empty token disables the bearer path (fail closed): then only loopback can read metrics. The token is compared
 * as SHA-256 digests with {@link MessageDigest#isEqual}, so the comparison time does not depend on the input.
 */
@Component
public class MetricsScrapeAccess implements AuthorizationManager<RequestAuthorizationContext> {

    private final byte[] tokenDigest;

    public MetricsScrapeAccess(@Value("${peoplemind.metrics.scrape-token:}") String token) {
        this.tokenDigest = token == null || token.isBlank() ? null : sha256(token.trim());
    }

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
            RequestAuthorizationContext context) {
        return new AuthorizationDecision(allowed(context.getRequest()));
    }

    boolean allowed(HttpServletRequest request) {
        if (isLoopback(request.getRemoteAddr())) {
            return true;
        }
        if (tokenDigest == null) {
            return false;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        return MessageDigest.isEqual(tokenDigest, sha256(header.substring(7).trim()));
    }

    static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        // only literal addresses: getRemoteAddr() never returns a host name, and no DNS lookup is attempted
        if (!remoteAddr.matches("^[0-9a-fA-F:.]+$")) {
            return false;
        }
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
