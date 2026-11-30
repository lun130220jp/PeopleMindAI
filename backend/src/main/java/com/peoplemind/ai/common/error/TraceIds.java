package com.peoplemind.ai.common.error;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Current trace id for Problem Details and audit records; falls back to a random id when tracing is off. */
@Component
public class TraceIds {

    private static final java.util.regex.Pattern TRACE = java.util.regex.Pattern.compile("[0-9a-f]{32}");
    private static final java.util.regex.Pattern SPAN = java.util.regex.Pattern.compile("[0-9a-f]{16}");

    private final ObjectProvider<Tracer> tracer;

    public TraceIds(ObjectProvider<Tracer> tracer) {
        this.tracer = tracer;
    }

    /**
     * W3C traceparent of the current span ({@code 00-<trace>-<span>-<flags>}), stored with asynchronous work (jobs,
     * outbox events) so the later hop continues this trace; null when no real span is active.
     */
    public String currentParent() {
        Tracer t = tracer.getIfAvailable();
        if (t == null) {
            return null;
        }
        Span span = t.currentSpan();
        if (span == null) {
            return null;
        }
        String trace = span.context().traceId();
        String id = span.context().spanId();
        if (trace == null || id == null || !TRACE.matcher(trace).matches() || !SPAN.matcher(id).matches()) {
            return null;
        }
        return "00-" + trace + "-" + id + "-" + (Boolean.FALSE.equals(span.context().sampled()) ? "00" : "01");
    }

    public String current() {
        Tracer t = tracer.getIfAvailable();
        if (t != null) {
            Span span = t.currentSpan();
            if (span != null && span.context().traceId() != null && !span.context().traceId().isBlank()) {
                return span.context().traceId();
            }
        }
        byte[] bytes = new byte[16];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
