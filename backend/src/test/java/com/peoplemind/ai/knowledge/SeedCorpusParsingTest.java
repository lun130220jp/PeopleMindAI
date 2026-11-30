package com.peoplemind.ai.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the real validator, parser and chunker over every generated seed document (41 files: PDF, DOCX,
 * Markdown, TXT in Traditional Chinese, English and bilingual) and checks the result against the manifest.
 */
class SeedCorpusParsingTest {

    private static final Path DATA = Path.of("../data");
    private final UploadValidator validator = new UploadValidator(KnowledgeTestLimits.STORAGE);
    private final DocumentParser parser = new DocumentParser(KnowledgeTestLimits.STORAGE);
    private final TokenCounter tokens = new TokenCounter();
    private final Chunker chunker = new Chunker(tokens, KnowledgeTestLimits.RAG);

    record SeedDoc(String tenant, String key, String file, String language, String title) {
        @Override
        public String toString() {
            return tenant + "/" + key;
        }
    }

    static Stream<SeedDoc> documents() throws Exception {
        JsonNode root = JsonMapper.builder().build().readTree(Files.readString(DATA.resolve("seed/knowledge.json")));
        List<SeedDoc> out = new ArrayList<>();
        for (JsonNode tenant : root.get("tenants")) {
            for (JsonNode d : tenant.get("documents")) {
                out.add(new SeedDoc(tenant.get("tenantCode").asString(), d.get("key").asString(),
                        d.get("file").asString(), d.get("language").asString(), d.get("title").asString()));
            }
        }
        assertThat(out).hasSize(41);
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    void seedDocumentParsesAndChunks(SeedDoc seed) throws Exception {
        byte[] bytes = Files.readAllBytes(DATA.resolve("seed").resolve(seed.file()));
        UploadValidator.ValidatedFile file = validator.validate(Path.of(seed.file()).getFileName().toString(), bytes);
        ParsedDocument doc = parser.parse(file.type(), bytes);

        assertThat(doc.language()).as("language of %s", seed).isEqualTo(seed.language());
        assertThat(doc.blocks().getFirst().kind()).isEqualTo(ParsedDocument.Kind.HEADING);
        String title = doc.blocks().getFirst().text();
        assertThat(doc.blocks().getFirst().level()).isEqualTo(1);
        // the in-file title carries the company name; the catalogue title is the short form
        assertThat(title).as("title").isNotBlank().doesNotContain(" > ");
        if (file.type() == DocType.PDF) {
            assertThat(doc.pageCount()).isPositive();
            assertThat(doc.blocks()).allSatisfy(b -> assertThat(b.pageNumber()).isNotNull());
        } else {
            assertThat(doc.pageCount()).isNull();
            assertThat(doc.blocks()).allSatisfy(b -> assertThat(b.pageNumber()).isNull());
        }
        // at least one real section below the title
        assertThat(doc.blocks()).anySatisfy(b -> assertThat(b.sectionPath()).contains(" > "));

        UUID version = UUID.randomUUID();
        List<Chunker.Chunk> chunks = chunker.chunk(version, doc);
        assertThat(chunks).isNotEmpty();
        for (Chunker.Chunk c : chunks) {
            assertThat(c.tokenCount()).isBetween(1, 450);
            assertThat(c.sectionPath()).startsWith(title);
            assertThat(c.contentHash()).matches("[0-9a-f]{64}");
            assertThat(c.id()).isEqualTo(Chunker.chunkId(version, c.index()));
            assertThat(c.text()).doesNotContain("Page 1 of");
        }
        // retrieval guardrail precision on the real corpus: only the injection fixture is changed
        boolean fixture = seed.key().equals("printer-vendor-notice");
        List<String> removed = chunks.stream()
                .flatMap(c -> com.peoplemind.ai.rag.SourceSanitizer.sanitize(c.text()).removed().stream()).toList();
        if (fixture) {
            assertThat(removed).as("injection paragraph removed").isNotEmpty()
                    .anySatisfy(r -> assertThat(r).contains("PWNED-7781"));
        } else {
            assertThat(removed).as("no false positive in %s", seed).isEmpty();
        }
        // every policy sentence survives chunking (no text is silently dropped)
        String joined = String.join("\n", chunks.stream().map(Chunker.Chunk::text).toList());
        doc.blocks().stream().filter(b -> b.kind() != ParsedDocument.Kind.HEADING).forEach(
                b -> assertThat(joined).contains(b.text().substring(0, Math.min(30, b.text().length()))));
    }
}
