package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The report view never reveals the ids of documents the viewer cannot read. */
class ReportViewSourceRefsTest {

    private static final String READABLE = "11111111-1111-4111-8111-111111111111";
    private static final String HIDDEN = "22222222-2222-4222-8222-222222222222";

    @Test
    void summarySourceRefsAreFilteredByTheViewersVisibleSources() {
        JsonNode summary = CanonicalJson.MAPPER.valueToTree(Map.of("headline", "{{headcount.current}}",
                "sourceRefs", List.of(
                        Map.of("documentId", READABLE, "documentVersionId", READABLE, "chunkIndex", 0),
                        Map.of("documentId", HIDDEN, "documentVersionId", HIDDEN, "chunkIndex", 2))));
        Map<String, Object> snapshotSource = new HashMap<>();
        snapshotSource.put("sourceType", "METRIC_SNAPSHOT");
        snapshotSource.put("documentId", null);
        List<Map<String, Object>> visible = List.of(snapshotSource,
                Map.of("sourceType", "DOCUMENT_CHUNK", "documentId", READABLE));

        JsonNode view = ReportService.withVisibleSourceRefs(summary, visible);

        assertThat(view.path("sourceRefs")).hasSize(1);
        assertThat(view.path("sourceRefs").get(0).path("documentId").asString()).isEqualTo(READABLE);
        assertThat(view.toString()).doesNotContain(HIDDEN);
        assertThat(view.path("headline").asString()).isEqualTo("{{headcount.current}}");
        assertThat(summary.path("sourceRefs")).hasSize(2); // the stored summary itself is not modified
    }
}
