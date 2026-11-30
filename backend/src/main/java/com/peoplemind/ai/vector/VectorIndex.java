package com.peoplemind.ai.vector;

import static io.qdrant.client.ConditionFactory.matchKeyword;
import static io.qdrant.client.ConditionFactory.matchKeywords;
import static io.qdrant.client.PointIdFactory.id;
import static io.qdrant.client.QueryFactory.nearest;
import static io.qdrant.client.ValueFactory.nullValue;
import static io.qdrant.client.ValueFactory.value;
import static io.qdrant.client.VectorsFactory.vectors;
import static io.qdrant.client.WithPayloadSelectorFactory.include;

import com.google.common.util.concurrent.ListenableFuture;
import com.peoplemind.ai.common.config.RagProperties;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.KeywordIndexParams;
import io.qdrant.client.grpc.Collections.PayloadIndexParams;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.QueryPoints;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The only component that talks to Qdrant (ADR-013: native Java client, not Spring AI's VectorStore abstraction,
 * because every query must carry the tenant AND the PostgreSQL-authorized version list as a mandatory filter).
 * Qdrant is never the ACL source of truth: callers re-check every hit against PostgreSQL.
 */
@Component
public class VectorIndex {

    private static final Logger log = LoggerFactory.getLogger(VectorIndex.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final List<String> KEYWORD_INDEXES = List.of("tenant_id", "knowledge_base_id", "document_id",
            "document_version_id");

    private final QdrantClient client;
    private final RagProperties rag;
    private final io.micrometer.observation.ObservationRegistry observations;
    private volatile boolean ready;

    public VectorIndex(QdrantClient client, RagProperties rag,
            io.micrometer.observation.ObservationRegistry observations) {
        this.client = client;
        this.rag = rag;
        this.observations = observations;
    }

    /**
     * A client span per Qdrant call (the trace reaches Qdrant). Qdrant itself exports no traces, so the
     * span is the client side of the gRPC call; only the operation name is attached - never vectors, filters or
     * payloads.
     */
    private <T> T observed(String operation, java.util.concurrent.Callable<T> call) throws Exception {
        long started = System.nanoTime();
        io.micrometer.observation.Observation obs = io.micrometer.observation.Observation
                .createNotStarted("qdrant.client", observations)
                .contextualName("qdrant " + operation)
                .lowCardinalityKeyValue("db.system", "qdrant")
                .lowCardinalityKeyValue("db.operation", operation)
                .start();
        try (io.micrometer.observation.Observation.Scope ignored = obs.openScope()) {
            log.info("operation=qdrant.{} status=STARTED", operation);
            try {
                T result = call.call();
                log.info("operation=qdrant.{} status=SUCCESS duration_ms={}", operation,
                        (System.nanoTime() - started) / 1_000_000);
                return result;
            } catch (Exception e) {
                log.warn("operation=qdrant.{} status=FAILED duration_ms={} error_type={}", operation,
                        (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
                throw e;
            }
        } catch (Exception e) {
            // the exception type only: client messages can echo request content into the trace
            obs.error(new IllegalStateException("qdrant " + operation + " failed: " + e.getClass().getSimpleName()));
            throw e;
        } finally {
            obs.stop();
        }
    }

    /** One Qdrant point per chunk; the payload never contains ACL decisions, only scoping identifiers. */
    public record ChunkPoint(UUID chunkId, UUID tenantId, UUID knowledgeBaseId, UUID documentId, UUID versionId,
            String classification, Integer pageNumber, String sectionPath, String language, String text,
            String contentHash, float[] vector) {
    }

    public record Hit(UUID chunkId, UUID versionId, float score) {
    }

    /** Creates the collection and its keyword payload indexes once; verifies the vector dimension (fail closed). */
    public synchronized void ensureCollection() {
        if (ready) {
            return;
        }
        String name = rag.collection();
        try {
            observed("ensure_collection", () -> {
                if (!get(client.collectionExistsAsync(name, TIMEOUT))) {
                    get(client.createCollectionAsync(name, VectorParams.newBuilder().setSize(rag.embeddingDimension())
                            .setDistance(Distance.Cosine).build(), TIMEOUT));
                    log.info("created Qdrant collection {} dim={}", name, rag.embeddingDimension());
                }
                CollectionInfo info = get(client.getCollectionInfoAsync(name, TIMEOUT));
                long size = info.getConfig().getParams().getVectorsConfig().getParams().getSize();
                if (size != rag.embeddingDimension()) {
                    throw new VectorIndexException("EMBEDDING_DIMENSION_MISMATCH",
                            "Qdrant collection dimension " + size + " does not match " + rag.embeddingDimension());
                }
                for (String field : KEYWORD_INDEXES) {
                    if (info.getPayloadSchemaMap().containsKey(field)) {
                        continue;
                    }
                    // tenant_id is the multitenancy partition key (Qdrant is_tenant optimisation)
                    PayloadIndexParams params = field.equals("tenant_id")
                            ? PayloadIndexParams.newBuilder()
                                    .setKeywordIndexParams(KeywordIndexParams.newBuilder().setIsTenant(true).build()).build()
                            : null;
                    get(client.createPayloadIndexAsync(name, field, PayloadSchemaType.Keyword, params, true, null, TIMEOUT));
                }
                return null;
            });
            ready = true;
        } catch (VectorIndexException e) {
            throw e;
        } catch (Exception e) {
            failed(e);
            throw new VectorIndexException("VECTOR_STORE_UNAVAILABLE", "Qdrant is unavailable", e);
        }
    }

    public void upsert(List<ChunkPoint> points) {
        if (points.isEmpty()) {
            return;
        }
        ensureCollection();
        List<PointStruct> structs = new ArrayList<>(points.size());
        for (ChunkPoint p : points) {
            if (p.vector().length != rag.embeddingDimension()) {
                throw new VectorIndexException("EMBEDDING_DIMENSION_MISMATCH", "Unexpected embedding dimension");
            }
            Map<String, Value> payload = new HashMap<>();
            payload.put("tenant_id", value(p.tenantId().toString()));
            payload.put("knowledge_base_id", value(p.knowledgeBaseId().toString()));
            payload.put("document_id", value(p.documentId().toString()));
            payload.put("document_version_id", value(p.versionId().toString()));
            payload.put("chunk_id", value(p.chunkId().toString()));
            payload.put("classification", value(p.classification()));
            payload.put("page_number", p.pageNumber() == null ? nullValue() : value(p.pageNumber().longValue()));
            payload.put("section_path", value(p.sectionPath() == null ? "" : p.sectionPath()));
            payload.put("language", value(p.language()));
            payload.put("text", value(p.text()));
            payload.put("content_hash", value(p.contentHash()));
            structs.add(PointStruct.newBuilder().setId(id(p.chunkId())).setVectors(vectors(p.vector()))
                    .putAllPayload(payload).build());
        }
        try {
            observed("upsert", () -> get(client.upsertAsync(rag.collection(), structs, TIMEOUT)));
        } catch (Exception e) {
            failed(e);
            throw new VectorIndexException("VECTOR_STORE_UNAVAILABLE", "Qdrant upsert failed", e);
        }
    }

    /**
     * Dense search restricted to the tenant and the authorized active versions. An empty authorization list
     * never reaches Qdrant (fail closed): it returns no hits.
     */
    public List<Hit> search(UUID tenantId, Collection<UUID> authorizedVersionIds, float[] query, int limit) {
        if (tenantId == null || authorizedVersionIds == null || authorizedVersionIds.isEmpty()) {
            log.info("operation=qdrant.query status=SKIPPED reason=NO_AUTHORIZED_SCOPE");
            return List.of();
        }
        log.info("operation=qdrant.query status=PREPARED authorized_version_count={} limit={} vector_dimension={}",
                authorizedVersionIds.size(), limit, query.length);
        ensureCollection();
        Set<String> allowed = new HashSet<>();
        authorizedVersionIds.forEach(v -> allowed.add(v.toString()));
        Filter filter = Filter.newBuilder()
                .addMust(matchKeyword("tenant_id", tenantId.toString()))
                .addMust(matchKeywords("document_version_id", List.copyOf(allowed)))
                .build();
        try {
            List<ScoredPoint> points = observed("query", () -> get(client.queryAsync(QueryPoints.newBuilder()
                    .setCollectionName(rag.collection()).setQuery(nearest(query)).setFilter(filter).setLimit(limit)
                    .setWithPayload(include(List.of("tenant_id", "document_version_id"))).build(), TIMEOUT)));
            List<Hit> hits = new ArrayList<>(points.size());
            for (ScoredPoint p : points) {
                // defence in depth: a point whose payload does not match the filter is dropped
                Value tenant = p.getPayloadMap().get("tenant_id");
                Value version = p.getPayloadMap().get("document_version_id");
                if (tenant == null || version == null || !tenantId.toString().equals(tenant.getStringValue())
                        || !allowed.contains(version.getStringValue())) {
                    continue;
                }
                hits.add(new Hit(UUID.fromString(p.getId().getUuid()), UUID.fromString(version.getStringValue()),
                        p.getScore()));
            }
            log.info("operation=qdrant.query status=FILTERED returned_count={} accepted_count={} dropped_count={}",
                    points.size(), hits.size(), points.size() - hits.size());
            return hits;
        } catch (Exception e) {
            failed(e);
            throw new VectorIndexException("VECTOR_STORE_UNAVAILABLE", "Qdrant search failed", e);
        }
    }

    /** Removes every point of one version (superseded, failed or deleted). */
    public void deleteVersion(UUID tenantId, UUID versionId) {
        ensureCollection();
        Filter filter = versionFilter(tenantId, versionId);
        try {
            observed("delete", () -> get(client.deleteAsync(rag.collection(), filter, TIMEOUT)));
        } catch (Exception e) {
            failed(e);
            throw new VectorIndexException("VECTOR_STORE_UNAVAILABLE", "Qdrant delete failed", e);
        }
    }

    /** Exact number of points of one version (used by ingestion verification and tests). */
    public long countVersion(UUID tenantId, UUID versionId) {
        ensureCollection();
        Filter filter = versionFilter(tenantId, versionId);
        try {
            return observed("count", () -> get(client.countAsync(rag.collection(), filter, true, TIMEOUT)));
        } catch (Exception e) {
            failed(e);
            throw new VectorIndexException("VECTOR_STORE_UNAVAILABLE", "Qdrant count failed", e);
        }
    }

    private static Filter versionFilter(UUID tenantId, UUID versionId) {
        return Filter.newBuilder()
                .addMust(matchKeyword("tenant_id", tenantId.toString()))
                .addMust(matchKeyword("document_version_id", versionId.toString()))
                .build();
    }

    private static <T> T get(ListenableFuture<T> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(TIMEOUT.toSeconds() + 5, TimeUnit.SECONDS);
    }

    /**
     * After an UNAVAILABLE failure (for example Qdrant restarted and its DNS name was briefly missing) the gRPC
     * channel would wait for its re-resolution back-off before trying again, so the next queries would keep
     * degrading to BM25-only although Qdrant is back. Idling the channel makes the next call re-resolve and
     * reconnect at once. Other failures leave the channel alone.
     */
    private void failed(Exception e) {
        restoreInterrupt(e);
        if (!unavailable(e)) {
            return;
        }
        try {
            client.grpcClient().channel().enterIdle();
        } catch (RuntimeException reset) {
            log.debug("Qdrant channel reset failed: {}", reset.getClass().getSimpleName());
        }
    }

    static boolean unavailable(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 10; depth++, t = t.getCause()) {
            if (t instanceof StatusRuntimeException sre && sre.getStatus().getCode() == Status.Code.UNAVAILABLE) {
                return true;
            }
        }
        return false;
    }

    private static void restoreInterrupt(Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    /** Qdrant failure with a stable, client-safe error code (VECTOR_STORE_UNAVAILABLE, EMBEDDING_DIMENSION_MISMATCH). */
    public static class VectorIndexException extends RuntimeException {

        private final String errorCode;

        public VectorIndexException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public VectorIndexException(String errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
