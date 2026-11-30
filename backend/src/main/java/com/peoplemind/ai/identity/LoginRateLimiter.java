package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sliding-window login limiter, checked before any password hashing.
 *
 * <ul>
 * <li> "每 IP + Username 每分鐘 5 次": every attempt, successful or not, counts against the
 *       (client IP, tenant, username) key.</li>
 * <li>: a coarser per-IP bucket across all usernames and tenants stops password spraying and
 *       BCrypt CPU exhaustion from a single address (default 60 / minute, {@code LOGIN_RATE_LIMIT_PER_IP_PER_MINUTE}).</li>
 *   <li>Memory is bounded: when more than {@link #MAX_KEYS} keys are tracked, expired windows are evicted at most
 *       once per second; if the map is still full the limiter fails closed (every attempt is throttled).</li>
 * </ul>
 * In-memory per backend instance; documented in known-limitations for multi-instance deployment.
 */
@Component
public class LoginRateLimiter {

    /** Result of one attempt: {@code retryAfterSeconds == 0} means allowed. */
    public record Decision(long retryAfterSeconds, boolean auditRejection) {
        public boolean allowed() {
            return retryAfterSeconds == 0;
        }
    }

    static final Duration WINDOW = Duration.ofMinutes(1);
    static final int MAX_KEYS = 50_000;
    private static final Duration EVICTION_INTERVAL = Duration.ofSeconds(1);

    private final int limit;
    private final int perIpLimit;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> lastEviction = new AtomicReference<>(Instant.EPOCH);

    public LoginRateLimiter(PeopleMindProperties props, Clock clock) {
        this(props, clock, 60, MAX_KEYS);
    }

    @Autowired
    public LoginRateLimiter(PeopleMindProperties props, Clock clock,
            @Value("${peoplemind.security.login-attempts-per-ip-per-minute:60}") int perIpLimit) {
        this(props, clock, perIpLimit, MAX_KEYS);
    }

    LoginRateLimiter(PeopleMindProperties props, Clock clock, int perIpLimit, int maxKeys) {
        int configured = props.security().loginAttemptsPerMinute();
        this.limit = configured > 0 ? configured : 5;
        this.perIpLimit = perIpLimit > 0 ? perIpLimit : 60;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    /** Records an attempt; returns the seconds to wait if the attempt is over a limit, otherwise 0. */
    public long tryAcquire(String ip, String tenantCode, String username) {
        return acquire(ip, tenantCode, username).retryAfterSeconds();
    }

    /**
     * Records an attempt against the per-IP and the per-(IP, tenant, username) windows. {@code auditRejection}
     * is true only for the first rejection of a window, so a flood of throttled requests writes one audit row per
     * key and minute instead of one per request.
     */
    public Decision acquire(String ip, String tenantCode, String username) {
        Instant now = clock.instant();
        if (windows.size() >= maxKeys && !evictAndCheckCapacity(now)) {
            return new Decision(WINDOW.toSeconds(), false);
        }
        Decision perIp = windows.computeIfAbsent("ip|" + ip, k -> new Window()).acquire(now, perIpLimit);
        if (!perIp.allowed()) {
            return perIp;
        }
        return windows.computeIfAbsent("user|" + ip + "|" + tenantCode + "|" + username, k -> new Window())
                .acquire(now, limit);
    }

    /** @return true if there is room for new keys after evicting expired windows */
    private boolean evictAndCheckCapacity(Instant now) {
        Instant last = lastEviction.get();
        if (Duration.between(last, now).compareTo(EVICTION_INTERVAL) >= 0 && lastEviction.compareAndSet(last, now)) {
            Instant cutoff = now.minus(WINDOW);
            Iterator<Map.Entry<String, Window>> it = windows.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().expired(cutoff)) {
                    it.remove();
                }
            }
        }
        return windows.size() < maxKeys;
    }

    private static final class Window {
        private final Deque<Instant> attempts = new ArrayDeque<>();
        private Instant rejectionAuditedAt;

        synchronized Decision acquire(Instant now, int max) {
            Instant cutoff = now.minus(WINDOW);
            while (!attempts.isEmpty() && !attempts.peekFirst().isAfter(cutoff)) {
                attempts.pollFirst();
            }
            if (attempts.size() >= max) {
                long wait = Duration.between(now, attempts.peekFirst().plus(WINDOW)).toSeconds();
                boolean audit = rejectionAuditedAt == null || !rejectionAuditedAt.isAfter(cutoff);
                if (audit) {
                    rejectionAuditedAt = now;
                }
                return new Decision(Math.max(1, wait + 1), audit);
            }
            attempts.addLast(now);
            return new Decision(0, false);
        }

        synchronized boolean expired(Instant cutoff) {
            return attempts.isEmpty() || !attempts.peekLast().isAfter(cutoff);
        }
    }
}
