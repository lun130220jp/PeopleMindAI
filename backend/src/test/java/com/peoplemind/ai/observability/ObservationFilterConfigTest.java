package com.peoplemind.ai.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ObservationFilterConfigTest {

    private final ObservationPredicate predicate = new ObservationFilterConfig().skipPollingAndProbes();

    private boolean traced(String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        return predicate.test("http.server.requests",
                new ServerRequestObservationContext(req, new MockHttpServletResponse()));
    }

    @Test
    void probesScrapesAndClaimPollsAreNotObserved() {
        assertThat(traced("/actuator/prometheus")).isFalse();
        assertThat(traced("/actuator/health/readiness")).isFalse();
        assertThat(traced("/internal/v1/jobs/claim")).isFalse();
    }

    @Test
    void businessRequestsAndOtherObservationsAreObserved() {
        assertThat(traced("/api/v1/chat")).isTrue();
        assertThat(traced("/api/v1/agent-jobs")).isTrue();
        assertThat(traced("/internal/v1/jobs/0b5f3c7e-6a1d-4f7b-9a43-2f2a5d0d8c11/heartbeat")).isTrue();
        assertThat(traced("/internal/v1/workflow/notifications")).isTrue();
        assertThat(traced("/mcp")).isTrue();
        assertThat(predicate.test("mcp.tool", new Observation.Context())).isTrue();
    }
}
