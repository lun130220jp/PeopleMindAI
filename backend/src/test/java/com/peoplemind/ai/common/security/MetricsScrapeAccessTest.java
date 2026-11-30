package com.peoplemind.ai.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Audit AUD-B1: /actuator/prometheus is no longer open to every workload on the internal network. */
class MetricsScrapeAccessTest {

    static MockHttpServletRequest from(String remoteAddr, String authorization) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/actuator/prometheus");
        r.setRemoteAddr(remoteAddr);
        if (authorization != null) {
            r.addHeader("Authorization", authorization);
        }
        return r;
    }

    @Test
    void loopbackIsAlwaysAllowed() {
        MetricsScrapeAccess access = new MetricsScrapeAccess("");
        assertThat(access.allowed(from("127.0.0.1", null))).isTrue();
        assertThat(access.allowed(from("::1", null))).isTrue();
        assertThat(access.allowed(from("0:0:0:0:0:0:0:1", null))).isTrue();
    }

    @Test
    void withoutATokenEveryOtherCallerIsRefused() {
        MetricsScrapeAccess access = new MetricsScrapeAccess("  ");
        assertThat(access.allowed(from("172.18.0.5", null))).isFalse();
        assertThat(access.allowed(from("172.18.0.5", "Bearer "))).isFalse();
        assertThat(access.allowed(from("172.18.0.5", "Bearer anything"))).isFalse();
    }

    @Test
    void theExactBearerTokenIsRequired() {
        MetricsScrapeAccess access = new MetricsScrapeAccess("scrape-token-value");
        assertThat(access.allowed(from("172.18.0.5", "Bearer scrape-token-value"))).isTrue();
        assertThat(access.allowed(from("172.18.0.5", "bearer scrape-token-value"))).isTrue();
        assertThat(access.allowed(from("172.18.0.5", "Bearer scrape-token-valuE"))).isFalse();
        assertThat(access.allowed(from("172.18.0.5", "Bearer scrape-token-value-longer"))).isFalse();
        assertThat(access.allowed(from("172.18.0.5", "Basic scrape-token-value"))).isFalse();
        assertThat(access.allowed(from("172.18.0.5", "scrape-token-value"))).isFalse();
    }

    @Test
    void forwardedHeadersAndHostNamesNeverCountAsLoopback() {
        MetricsScrapeAccess access = new MetricsScrapeAccess("");
        MockHttpServletRequest forged = from("10.0.0.9", null);
        forged.addHeader("X-Forwarded-For", "127.0.0.1");
        assertThat(access.allowed(forged)).isFalse();
        assertThat(MetricsScrapeAccess.isLoopback("localhost")).isFalse();
        assertThat(MetricsScrapeAccess.isLoopback(null)).isFalse();
        assertThat(MetricsScrapeAccess.isLoopback("")).isFalse();
        assertThat(MetricsScrapeAccess.isLoopback("::ffff:10.0.0.1")).isFalse();
    }
}
