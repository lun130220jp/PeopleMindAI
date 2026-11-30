package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.ai.ChatGenerator.Generation;
import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.LocalGenerator;
import com.peoplemind.ai.ai.ModelGateway;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.common.config.MemoryProperties;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.support.LogCapture;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StubQueryRewriterLoggingTest {
    private final LocalGenerator stub = mock(LocalGenerator.class);
    private final ModelGateway gateway = mock(ModelGateway.class);
    private final MemoryProperties props = new MemoryProperties(6, 1200, true, 300, 160);
    private final ConversationMemory.Memory memory = new ConversationMemory.Memory(
            List.of(new ConversationMemory.Turn("PRIVATE_MEMORY", "PRIVATE_ANSWER")), Classification.INTERNAL, 10, 0);
    private final CurrentUser user = new CurrentUser(UUID.randomUUID(), UUID.randomUUID(), "t", "u", "d",
            null, Set.of(), Set.of(), Set.of(), null, null);

    @Test
    void acceptedRejectedAndUnavailableRewritesLogDecisionsWithoutAnyContent() {
        when(stub.available()).thenReturn(true);
        when(stub.generate(any())).thenReturn(new Generation("{\"query\":\"PRIVATE_REWRITE\"}", 10, 5),
                new Generation("{\"query\":\"<PRIVATE_INVALID>\"}", 10, 5));
        var rewriter = new QueryRewriter(stub, gateway, props);
        try (var logs = new LogCapture(QueryRewriter.class)) {
            assertThat(rewriter.rewrite(user, "trace", "PRIVATE_QUESTION", memory).status())
                    .isEqualTo(QueryRewriter.Status.REWRITTEN);
            assertThat(rewriter.rewrite(user, "trace", "PRIVATE_QUESTION", memory).status())
                    .isEqualTo(QueryRewriter.Status.FALLBACK);
            when(stub.generate(any())).thenThrow(new ModelUnavailableException("MODEL_TIMEOUT", "PRIVATE_EXCEPTION"));
            rewriter.rewrite(user, "trace", "PRIVATE_QUESTION", memory);
            assertThat(logs.messages()).contains("status=STARTED", "status=REWRITTEN", "REWRITE_REJECTED",
                    "MODEL_TIMEOUT", "duration_ms=").doesNotContain("PRIVATE_");
            assertThat(logs.events()).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
        }
    }

    @Test
    void emptyMemoryAndUnavailableModelExplainSkippedCalls() {
        var rewriter = new QueryRewriter(stub, gateway, props);
        try (var logs = new LogCapture(QueryRewriter.class)) {
            rewriter.rewrite(user, "trace", "PRIVATE_QUESTION", ConversationMemory.Memory.EMPTY);
            rewriter.rewrite(user, "trace", "PRIVATE_QUESTION", memory);
            assertThat(logs.messages()).contains("reason=EMPTY_MEMORY", "reason=MODEL_UNAVAILABLE")
                    .doesNotContain("PRIVATE_", "status=STARTED");
        }
    }
}
