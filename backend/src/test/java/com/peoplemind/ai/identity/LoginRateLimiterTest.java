package com.peoplemind.ai.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class LoginRateLimiterTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-24T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    static PeopleMindProperties props(int limit) {
        return new PeopleMindProperties("Asia/Hong_Kong", false, null,
                new PeopleMindProperties.Security(null, null, "peoplemind", "peoplemind-web", 1800, 300, null, null,
                        null, limit, List.of(), 12),
                new PeopleMindProperties.Ai(false, 120, 60), null);
    }

    @Test
    void fivePerMinutePerIpAndUsernameThenSlidingWindowReopens() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props(5), clock);
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("10.0.0.1", "apex", "david")).isZero();
        }
        long wait = limiter.tryAcquire("10.0.0.1", "apex", "david");
        assertThat(wait).isBetween(1L, 61L);
        // other usernames or other IPs are separate keys
        assertThat(limiter.tryAcquire("10.0.0.1", "apex", "peter")).isZero();
        assertThat(limiter.tryAcquire("10.0.0.2", "apex", "david")).isZero();
        assertThat(limiter.tryAcquire("10.0.0.1", "nova", "david")).isZero();
        clock.now = clock.now.plus(Duration.ofSeconds(61));
        assertThat(limiter.tryAcquire("10.0.0.1", "apex", "david")).isZero();
    }

    /**: one IP spraying many usernames is throttled by the aggregate per-IP bucket. */
    @Test
    void perIpBucketThrottlesPasswordSprayingAcrossUsernames() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props(5), clock, 20, 1000);
        for (int i = 0; i < 20; i++) {
            assertThat(limiter.tryAcquire("10.0.0.9", "apex", "user" + i)).isZero();
        }
        assertThat(limiter.tryAcquire("10.0.0.9", "apex", "fresh-user")).isPositive();
        assertThat(limiter.tryAcquire("10.0.0.9", "nova", "another")).isPositive();
        // another address is unaffected
        assertThat(limiter.tryAcquire("10.0.0.10", "apex", "fresh-user")).isZero();
        clock.now = clock.now.plus(Duration.ofSeconds(61));
        assertThat(limiter.tryAcquire("10.0.0.9", "apex", "fresh-user")).isZero();
    }

    /** Only the first rejection per key and window is audited. */
    @Test
    void rejectionsAreAuditedOncePerWindow() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props(2), clock, 100, 1000);
        assertThat(limiter.acquire("10.0.0.1", "apex", "david").allowed()).isTrue();
        assertThat(limiter.acquire("10.0.0.1", "apex", "david").allowed()).isTrue();
        LoginRateLimiter.Decision first = limiter.acquire("10.0.0.1", "apex", "david");
        assertThat(first.allowed()).isFalse();
        assertThat(first.auditRejection()).isTrue();
        LoginRateLimiter.Decision second = limiter.acquire("10.0.0.1", "apex", "david");
        assertThat(second.allowed()).isFalse();
        assertThat(second.auditRejection()).isFalse();
        clock.now = clock.now.plus(Duration.ofSeconds(61));
        assertThat(limiter.acquire("10.0.0.1", "apex", "david").allowed()).isTrue();
    }

    /** Bounded memory: when the key table is full of live windows, new keys fail closed. */
    @Test
    void fullKeyTableFailsClosedAndRecoversAfterTheWindow() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(props(5), clock, 1000, 10);
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("10.0.1." + i, "apex", "u")).isZero(); // 2 keys each (ip + user)
        }
        assertThat(limiter.tryAcquire("10.0.2.1", "apex", "u")).isPositive();
        clock.now = clock.now.plus(Duration.ofSeconds(61));
        assertThat(limiter.tryAcquire("10.0.2.1", "apex", "u")).isZero();
    }
}
