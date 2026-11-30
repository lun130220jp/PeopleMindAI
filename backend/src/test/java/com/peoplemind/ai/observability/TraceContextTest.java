package com.peoplemind.ai.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.common.error.TraceIds;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** the W3C traceparent stored with jobs / outbox events (V016) is well-formed or absent, never invented. */
class TraceContextTest {

    private static ObjectProvider<Tracer> provider(Tracer tracer) {
        StaticListableBeanFactory f = new StaticListableBeanFactory();
        if (tracer != null) {
            f.addBean("tracer", tracer);
        }
        return f.getBeanProvider(Tracer.class);
    }

    private static Tracer tracerWith(String traceId, String spanId, Boolean sampled) {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        TraceContext ctx = mock(TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(ctx);
        when(ctx.traceId()).thenReturn(traceId);
        when(ctx.spanId()).thenReturn(spanId);
        when(ctx.sampled()).thenReturn(sampled);
        return tracer;
    }

    @Test
    void currentParentIsTheW3cTraceparentOfTheActiveSpan() {
        TraceIds ids = new TraceIds(provider(tracerWith("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7",
                true)));
        assertThat(ids.currentParent()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        assertThat(ids.current()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @Test
    void unsampledSpanKeepsItsFlag() {
        TraceIds ids = new TraceIds(provider(tracerWith("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7",
                false)));
        assertThat(ids.currentParent()).endsWith("-00");
    }

    @Test
    void noTracerNoSpanOrMalformedIdsGiveNoParent() {
        assertThat(new TraceIds(provider(null)).currentParent()).isNull();
        Tracer noSpan = mock(Tracer.class);
        assertThat(new TraceIds(provider(noSpan)).currentParent()).isNull();
        assertThat(new TraceIds(provider(tracerWith("XYZ", "00f067aa0ba902b7", true))).currentParent()).isNull();
        assertThat(new TraceIds(provider(tracerWith("4bf92f3577b34da6a3ce929d0e0e4736", "", true)))
                .currentParent()).isNull();
        // the random fallback trace id is for Problem Details only and is never stored as a parent
        assertThat(new TraceIds(provider(null)).current()).matches("[0-9a-f]{32}");
    }

    @Test
    void storedTraceparentIsParsedOnlyWhenWellFormed() {
        Tracer tracer = mock(Tracer.class);
        TraceContext.Builder builder = mock(TraceContext.Builder.class, org.mockito.Answers.RETURNS_SELF);
        TraceContext built = mock(TraceContext.class);
        when(tracer.traceContextBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(built);
        assertThat(com.peoplemind.ai.outbox.OutboxDispatcherTestAccess.parent(tracer,
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")).isSameAs(built);
        org.mockito.Mockito.verify(builder).traceId("4bf92f3577b34da6a3ce929d0e0e4736");
        org.mockito.Mockito.verify(builder).spanId("00f067aa0ba902b7");
        org.mockito.Mockito.verify(builder).sampled(true);
        for (String bad : new String[] {null, "", "00-short-00f067aa0ba902b7-01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01", "00-4bf92f3577b34da6a3ce929d0e0e4736-x-01"}) {
            assertThat(com.peoplemind.ai.outbox.OutboxDispatcherTestAccess.parent(tracer, bad)).as(bad).isNull();
        }
    }
}
