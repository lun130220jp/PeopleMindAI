package com.peoplemind.ai.observability;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

/**
 * Keeps traces to user-relevant work. Without this every 1 s outbox / ingestion poll, every 2 s worker claim
 * poll, every Prometheus scrape and every health probe becomes its own trace, which buries the request traces in
 * Jaeger and grows its in-memory store without bound. Work started by those loops is still traced: a job run
 * continues the trace of the request that created it ({@code agent_jobs.trace_parent}) and an outbox delivery
 * continues the trace of the request that wrote the event ({@code outbox_events.trace_parent}).
 * Side effect, accepted: no {@code http_server_requests} / {@code tasks_scheduled_execution} timers for these
 * paths; the metrics are recorded independently by {@link AiMetrics}.
 */
@Configuration(proxyBeanMethods = false)
public class ObservationFilterConfig {

    @Bean
    ObservationPredicate skipPollingAndProbes() {
        return (name, context) -> {
            if (context instanceof ScheduledTaskObservationContext) {
                return false;
            }
            if (context instanceof ServerRequestObservationContext server && server.getCarrier() != null) {
                return !isPollOrProbe(server.getCarrier().getRequestURI());
            }
            return true;
        };
    }

    static boolean isPollOrProbe(String uri) {
        return uri != null && (uri.startsWith("/actuator/") || uri.equals("/internal/v1/jobs/claim"));
    }
}
