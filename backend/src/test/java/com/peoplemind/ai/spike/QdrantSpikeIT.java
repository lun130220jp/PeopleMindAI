package com.peoplemind.ai.spike;

import static io.qdrant.client.ConditionFactory.matchKeyword;
import static io.qdrant.client.ConditionFactory.matchKeywords;
import static io.qdrant.client.PointIdFactory.id;
import static io.qdrant.client.QueryFactory.nearest;
import static io.qdrant.client.ValueFactory.value;
import static io.qdrant.client.VectorsFactory.vectors;
import static io.qdrant.client.WithPayloadSelectorFactory.enable;
import static org.assertj.core.api.Assertions.assertThat;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.QueryPoints;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.qdrant.QdrantContainer;

/**
 * spike: Qdrant v1.20.2 + Java client 1.20.0 - collection with the measured
 * 1024 dimension, keyword payload indexes, and tenant + authorized-version filtering.
 */
class QdrantSpikeIT {

    static final int DIM = 1024;
    static final String COLLECTION = "spike_chunks";
    static final QdrantContainer QDRANT = new QdrantContainer("qdrant/qdrant:v1.20.2");
    static QdrantClient client;

    static final String TENANT_A = UUID.randomUUID().toString();
    static final String TENANT_B = UUID.randomUUID().toString();
    static final String A_V1 = UUID.randomUUID().toString();
    static final String A_V2_RESTRICTED = UUID.randomUUID().toString();
    static final String B_V1 = UUID.randomUUID().toString();

    @BeforeAll
    static void setUp() throws Exception {
        QDRANT.start();
        client = new QdrantClient(QdrantGrpcClient.newBuilder(QDRANT.getHost(), QDRANT.getGrpcPort(), false).build());
        client.createCollectionAsync(COLLECTION,
                VectorParams.newBuilder().setSize(DIM).setDistance(Distance.Cosine).build()).get();
        for (String field : List.of("tenant_id", "document_id", "document_version_id", "knowledge_base_id")) {
            client.createPayloadIndexAsync(COLLECTION, field, PayloadSchemaType.Keyword, null, true, null, null).get();
        }
        // identical vectors: only the filter can separate them
        float[] v = new float[DIM];
        v[0] = 1f;
        client.upsertAsync(COLLECTION, List.of(point(TENANT_A, A_V1, v), point(TENANT_A, A_V2_RESTRICTED, v),
                point(TENANT_B, B_V1, v))).get();
    }

    static PointStruct point(String tenant, String version, float[] v) {
        return PointStruct.newBuilder().setId(id(UUID.randomUUID())).setVectors(vectors(v))
                .putAllPayload(Map.of("tenant_id", value(tenant), "document_version_id", value(version),
                        "document_id", value(UUID.randomUUID().toString()), "knowledge_base_id", value("kb")))
                .build();
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
        QDRANT.stop();
    }

    List<ScoredPoint> search(Filter filter) throws Exception {
        float[] q = new float[DIM];
        q[0] = 1f;
        return client.queryAsync(QueryPoints.newBuilder().setCollectionName(COLLECTION).setQuery(nearest(q))
                .setFilter(filter).setLimit(10).setWithPayload(enable(true)).build()).get();
    }

    @Test
    void collectionHasMeasuredDimension() throws Exception {
        var info = client.getCollectionInfoAsync(COLLECTION).get();
        assertThat(info.getConfig().getParams().getVectorsConfig().getParams().getSize()).isEqualTo(DIM);
        assertThat(info.getPayloadSchemaMap()).containsKeys("tenant_id", "document_version_id");
    }

    @Test
    void tenantAndAuthorizedVersionFilterReturnsOnlyAuthorizedChunk() throws Exception {
        var hits = search(Filter.newBuilder().addMust(matchKeyword("tenant_id", TENANT_A))
                .addMust(matchKeywords("document_version_id", List.of(A_V1))).build());
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).getPayloadMap().get("document_version_id").getStringValue()).isEqualTo(A_V1);
    }

    @Test
    void otherTenantVersionIdCannotBeReachedEvenIfListedAsAuthorized() throws Exception {
        // defence in depth: even if a bug put B's version into A's authorized list, tenant filter blocks it
        var hits = search(Filter.newBuilder().addMust(matchKeyword("tenant_id", TENANT_A))
                .addMust(matchKeywords("document_version_id", List.of(A_V1, B_V1))).build());
        assertThat(hits).extracting(h -> h.getPayloadMap().get("tenant_id").getStringValue()).containsOnly(TENANT_A);
    }

    @Test
    void emptyAuthorizedListMustNotBeSentAsNoFilter() throws Exception {
        // Documents the fail-closed rule: an empty keyword list matches nothing in Qdrant 1.20.2.
        var hits = search(Filter.newBuilder().addMust(matchKeyword("tenant_id", TENANT_A))
                .addMust(matchKeywords("document_version_id", List.of())).build());
        System.out.println("SPIKE qdrant empty-authorized-list hits=" + hits.size());
        assertThat(hits).isEmpty();
    }
}
