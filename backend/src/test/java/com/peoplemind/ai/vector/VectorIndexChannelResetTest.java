package com.peoplemind.ai.vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.support.LogCapture;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

/**
 * TEST-ONLY Mockito doubles for the Qdrant client: after an UNAVAILABLE failure the gRPC channel is idled so the
 * next call re-resolves DNS at once instead of waiting for the back-off.
 */
class VectorIndexChannelResetTest {

    static final RagProperties RAG = new RagProperties("peoplemind_chunks_v1", 1024, 20, 5, 3500, 2000, 400, 80, 50,
            2, 768, "q", 16);

    final ManagedChannel channel = mock(ManagedChannel.class);
    final QdrantClient client = mock(QdrantClient.class);

    VectorIndex index(Status status) {
        QdrantGrpcClient grpc = mock(QdrantGrpcClient.class);
        when(grpc.channel()).thenReturn(channel);
        when(client.grpcClient()).thenReturn(grpc);
        when(client.collectionExistsAsync(anyString(), any(Duration.class)))
                .thenReturn(Futures.immediateFailedFuture(status.asRuntimeException()));
        return new VectorIndex(client, RAG, io.micrometer.observation.ObservationRegistry.NOOP);
    }

    @Test
    void unavailableFailureIdlesTheChannelSoTheNextCallReResolves() {
        VectorIndex index = index(Status.UNAVAILABLE.withDescription("Unable to resolve host qdrant"));
        assertThatThrownBy(() -> index.countVersion(UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(VectorIndex.VectorIndexException.class)
                .hasMessage("Qdrant is unavailable");
        verify(channel).enterIdle();
    }

    @Test
    void otherFailuresLeaveTheChannelAlone() {
        VectorIndex index = index(Status.PERMISSION_DENIED);
        assertThatThrownBy(() -> index.countVersion(UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(VectorIndex.VectorIndexException.class);
        verify(channel, never()).enterIdle();
    }

    @Test
    void unavailableIsFoundInsideTheFutureWrapper() {
        assertThat(VectorIndex.unavailable(new ExecutionException(Status.UNAVAILABLE.asRuntimeException()))).isTrue();
        assertThat(VectorIndex.unavailable(new ExecutionException(Status.NOT_FOUND.asRuntimeException()))).isFalse();
        assertThat(VectorIndex.unavailable(new RuntimeException("no cause"))).isFalse();
    }

    @Test
    void logsScopeSkipAndFailureWithoutQueryOrExceptionContent() {
        VectorIndex index = index(Status.PERMISSION_DENIED.withDescription("PRIVATE_QDRANT_PAYLOAD"));
        try (var logs = new LogCapture(VectorIndex.class)) {
            assertThat(index.search(UUID.randomUUID(), List.of(), new float[] {123.456f}, 20)).isEmpty();
            assertThatThrownBy(() -> index.countVersion(UUID.randomUUID(), UUID.randomUUID()))
                    .isInstanceOf(VectorIndex.VectorIndexException.class);
            assertThat(logs.messages()).contains("NO_AUTHORIZED_SCOPE", "operation=qdrant.ensure_collection",
                    "status=FAILED", "duration_ms=").doesNotContain("PRIVATE_QDRANT_PAYLOAD", "123.456");
            assertThat(logs.events()).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
        }
    }
}
