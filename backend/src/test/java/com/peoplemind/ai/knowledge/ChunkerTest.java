package com.peoplemind.ai.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** chunking: token limits, overlap, section paths, deterministic ids and offsets. */
class ChunkerTest {

    private final TokenCounter tokens = new TokenCounter();
    private final Chunker chunker = new Chunker(tokens, KnowledgeTestLimits.RAG);
    private final DocumentParser parser = new DocumentParser(KnowledgeTestLimits.STORAGE);

    private ParsedDocument md(String text) {
        return parser.parse(DocType.MARKDOWN, text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void longSectionIsSplitWithinTheTokenLimitAndOverlaps() {
        StringBuilder sb = new StringBuilder("# Policy\n\n## Long Section\n\n");
        for (int i = 0; i < 120; i++) {
            sb.append("Sentence number ").append(i).append(" explains one rule of the leave policy in detail. ");
        }
        UUID version = UUID.randomUUID();
        List<Chunker.Chunk> chunks = chunker.chunk(version, md(sb.toString()));
        assertThat(chunks).hasSizeGreaterThan(2);
        for (Chunker.Chunk c : chunks) {
            assertThat(c.tokenCount()).isLessThanOrEqualTo(KnowledgeTestLimits.RAG.chunkTokens());
            assertThat(c.sectionPath()).isEqualTo("Policy > Long Section");
            assertThat(c.id()).isEqualTo(Chunker.chunkId(version, c.index()));
            assertThat(c.contentHash()).hasSize(64);
        }
        // consecutive chunks of one section share overlapping text
        String tailOfFirst = chunks.get(0).text().substring(chunks.get(0).text().length() - 40);
        assertThat(chunks.get(1).text()).contains(tailOfFirst.substring(tailOfFirst.indexOf(' ') + 1, 30));
    }

    @Test
    void chunkIdsAreDeterministicPerVersionAndIndex() {
        UUID v = UUID.randomUUID();
        assertThat(Chunker.chunkId(v, 3)).isEqualTo(Chunker.chunkId(v, 3));
        assertThat(Chunker.chunkId(v, 3)).isNotEqualTo(Chunker.chunkId(v, 4));
        assertThat(Chunker.chunkId(v, 3)).isNotEqualTo(Chunker.chunkId(UUID.randomUUID(), 3));
    }

    @Test
    void headingsBecomeSectionPathsAndTinySectionsAreMerged() {
        String doc = "# Handbook\n\n## Hours\n\nWork starts at 09:00.\n\n## Leave\n\nEach employee has fifteen days of leave per year.";
        List<Chunker.Chunk> chunks = chunker.chunk(UUID.randomUUID(), md(doc));
        assertThat(chunks).isNotEmpty();
        assertThat(String.join("\n", chunks.stream().map(Chunker.Chunk::text).toList()))
                .contains("09:00").contains("fifteen days");
        assertThat(chunks.get(0).sectionPath()).startsWith("Handbook > ");
        chunks.forEach(c -> assertThat(c.charEnd()).isGreaterThan(c.charStart()));
    }

    @Test
    void indexesAreContiguousFromZero() {
        StringBuilder sb = new StringBuilder("# T\n\n");
        for (int s = 0; s < 5; s++) {
            sb.append("## Section ").append(s).append("\n\n");
            for (int i = 0; i < 30; i++) {
                sb.append("Rule ").append(s).append('.').append(i).append(" applies to every permanent employee. ");
            }
            sb.append("\n\n");
        }
        List<Chunker.Chunk> chunks = chunker.chunk(UUID.randomUUID(), md(sb.toString()));
        for (int i = 0; i < chunks.size(); i++) {
            assertThat(chunks.get(i).index()).isEqualTo(i);
        }
    }
}
