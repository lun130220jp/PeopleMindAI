package com.peoplemind.ai.outbox;

import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;

/** Test-only access to the package-private traceparent parser of {@link OutboxDispatcher}. */
public final class OutboxDispatcherTestAccess {

    private OutboxDispatcherTestAccess() {
    }

    public static TraceContext parent(Tracer tracer, String traceParent) {
        return OutboxDispatcher.parent(tracer, traceParent);
    }
}
