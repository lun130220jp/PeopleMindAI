package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.EmbeddingService;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.common.config.RetrievalProperties;
import com.peoplemind.ai.common.config.RetrievalProperties.Strategy;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.observability.AiMetrics;
import com.peoplemind.ai.permission.PermissionService;
import com.peoplemind.ai.rag.AuthorizedCorpus.AuthorizedVersion;
import com.peoplemind.ai.vector.VectorIndex;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Knowledge retrieval. The strategy is a configuration switch (RAG_STRATEGY) so the A/B/C experiment
 * runs the same code path with one stage more or less:
 * <ol>
 *   <li>Authorised corpus from PostgreSQL; an empty corpus calls neither the embedding model, Qdrant nor BM25.</li>
 *   <li>A {@code dense}: Qdrant top-k filtered by tenant and the authorised active version ids.</li>
 *   <li>B {@code hybrid}: dense + Java BM25 over the authorised PostgreSQL chunks, merged by RRF (k = 60).</li>
 *   <li>C {@code hybrid_rerank}: B, then the local cross-encoder reorders the top 20 fused candidates; candidates
 *       below the calibrated score threshold are dropped.</li>
 *   <li>Authorisation recheck of every candidate against PostgreSQL before any text is used (also for BM25
 *       candidates), content-hash de-duplication, final top-k and the context token budget.</li>
 * </ol>
 * Degraded modes: Qdrant or the embedding model unavailable - secure BM25-only retrieval over the
 * PostgreSQL chunks; reranker unavailable - the RRF order is kept. Both are reported in {@link Retrieval#degraded()}.
 * A failing permission / business database is never degraded: the exception propagates and the request fails
 * closed.
 */
@Service
public class RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);
    public static final String DENSE_UNAVAILABLE = "DENSE_UNAVAILABLE";
    public static final String RERANKER_UNAVAILABLE = "RERANKER_UNAVAILABLE";

    private final AuthorizedCorpus corpus;
    private final PermissionService permissions;
    private final EmbeddingService embeddings;
    private final VectorIndex vectors;
    private final LexicalRetriever lexical;
    private final Reranker reranker;
    private final JdbcClient jdbc;
    private final RagProperties rag;
    private final RetrievalProperties props;
    private final AiMetrics metrics;

    public RetrievalService(AuthorizedCorpus corpus, PermissionService permissions, EmbeddingService embeddings,
            VectorIndex vectors, LexicalRetriever lexical, Reranker reranker, JdbcClient jdbc, RagProperties rag,
            RetrievalProperties props, AiMetrics metrics) {
        this.corpus = corpus;
        this.permissions = permissions;
        this.embeddings = embeddings;
        this.vectors = vectors;
        this.lexical = lexical;
        this.reranker = reranker;
        this.jdbc = jdbc;
        this.rag = rag;
        this.props = props;
        this.metrics = metrics;
    }

    /** Receives the stage names of the SSE {@code retrieval_started} event (contract enum). */
    @FunctionalInterface
    public interface Progress {
        Progress NONE = stage -> { };

        void stage(String stage);
    }

    /** Ranking metadata of one rechecked candidate (no text) - used by the evaluation API and the tests. */
    public record Ranked(UUID chunkId, UUID documentId, UUID versionId, int chunkIndex, String title,
            Integer denseRank, Integer lexicalRank, Double fusedScore, Double rerankScore, boolean selected) {
    }

    public record Retrieval(List<RetrievedChunk> chunks, int authorizedCandidates, Strategy strategy,
            List<String> degraded, List<Ranked> ranking, Map<String, Long> timingsMs) {

        static Retrieval empty(Strategy s) {
            return new Retrieval(List.of(), 0, s, List.of(), List.of(), Map.of());
        }
    }

    private record Candidate(UUID chunkId, UUID versionId, double score) {
    }

    public Strategy strategy() {
        return props.strategy();
    }

    public Retrieval retrieve(CurrentUser user, String question) {
        return retrieve(user, question, Progress.NONE);
    }

    public Retrieval retrieve(CurrentUser user, String question, Progress progress) {
        return retrieve(user, question, progress, props.strategy());
    }

    /**
     * Strategy override for the integration tests (all three strategies in one application context). Production
     * callers always use the configured RAG_STRATEGY; the corpus, ACL and tenant filters are identical.
     */
    Retrieval retrieve(CurrentUser user, String question, Progress progress, Strategy strategy) {
        long start = System.nanoTime();
        Map<UUID, AuthorizedVersion> authorized = corpus.activeVersions(user);
        if (authorized.isEmpty()) {
            return Retrieval.empty(strategy);
        }
        List<String> degraded = new ArrayList<>();
        Map<String, Long> timings = new LinkedHashMap<>();

        // dense (all strategies); Qdrant / embedding failures degrade to the secure BM25-only mode
        List<Candidate> dense = null;
        progress.stage("DENSE");
        long t0 = System.nanoTime();
        try {
            float[] query = embeddings.embedQuery(question);
            dense = new ArrayList<>();
            for (VectorIndex.Hit h : vectors.search(user.tenantId(), authorized.keySet(), query, rag.denseTopK())) {
                dense.add(new Candidate(h.chunkId(), h.versionId(), h.score()));
            }
        } catch (VectorIndex.VectorIndexException | ModelUnavailableException e) {
            log.warn("dense retrieval unavailable, using BM25-only mode: {}", e.getClass().getSimpleName());
            degraded.add(DENSE_UNAVAILABLE);
        }
        timings.put("denseMs", ms(t0));

        List<Candidate> lex = null;
        if (strategy != Strategy.DENSE || dense == null) {
            progress.stage("LEXICAL");
            t0 = System.nanoTime();
            lex = new ArrayList<>();
            for (LexicalRetriever.Hit h : lexical.search(user.tenantId(), authorized, question, props.bm25TopK())) {
                lex.add(new Candidate(h.chunkId(), h.versionId(), h.score()));
            }
            timings.put("lexicalMs", ms(t0));
        }

        Map<UUID, Integer> denseRank = ranks(dense);
        Map<UUID, Integer> lexRank = ranks(lex);
        List<Candidate> ordered;
        Map<UUID, Double> fusedScore = new HashMap<>();
        if (strategy != Strategy.DENSE && dense != null) {
            progress.stage("HYBRID");
            ordered = fuse(dense, lex, fusedScore);
        } else if (dense != null) {
            ordered = dense;
        } else {
            ordered = fuse(List.of(), lex, fusedScore);
        }
        if (ordered.isEmpty()) {
            return new Retrieval(List.of(), 0, strategy, List.copyOf(degraded), List.of(), timings);
        }

        List<RetrievedChunk> rechecked = recheck(user, ordered, authorized);
        Map<UUID, Double> rerankScore = new HashMap<>();
        List<RetrievedChunk> finalOrder = rechecked;
        if (strategy == Strategy.HYBRID_RERANK && !rechecked.isEmpty()) {
            progress.stage("RERANK");
            t0 = System.nanoTime();
            finalOrder = rerank(question, rechecked, rerankScore, degraded);
            timings.put("rerankMs", ms(t0));
        }
        List<RetrievedChunk> selected = budget(finalOrder);
        Set<UUID> selectedIds = new HashSet<>();
        selected.forEach(c -> selectedIds.add(c.chunkId()));
        List<Ranked> ranking = new ArrayList<>();
        List<RetrievedChunk> rankingOrder = new ArrayList<>(finalOrder);
        Set<UUID> kept = new HashSet<>();
        finalOrder.forEach(c -> kept.add(c.chunkId()));
        // candidates removed by the threshold (or beyond the rerank window) are still reported after the kept ones
        for (RetrievedChunk c : rechecked) {
            if (!kept.contains(c.chunkId())) {
                rankingOrder.add(rerankScore.containsKey(c.chunkId())
                        ? withScore(c, rerankScore.get(c.chunkId()).floatValue()) : c);
            }
        }
        for (RetrievedChunk c : rankingOrder) {
            ranking.add(new Ranked(c.chunkId(), c.documentId(), c.versionId(), c.chunkIndex(), c.title(),
                    denseRank.get(c.chunkId()), lexRank.get(c.chunkId()), fusedScore.get(c.chunkId()),
                    rerankScore.get(c.chunkId()), selectedIds.contains(c.chunkId())));
        }
        long total = System.nanoTime() - start;
        timings.put("totalMs", total / 1_000_000);
        metrics.retrieval(degraded.isEmpty() ? strategy.name() : "DEGRADED", total);
        return new Retrieval(selected, rechecked.size(), strategy, List.copyOf(degraded), ranking, timings);
    }

    private List<Candidate> fuse(List<Candidate> dense, List<Candidate> lex, Map<UUID, Double> fusedScore) {
        Map<UUID, UUID> versionOf = new HashMap<>();
        List<List<UUID>> rankings = new ArrayList<>();
        for (List<Candidate> list : List.of(dense, lex == null ? List.<Candidate>of() : lex)) {
            List<UUID> ids = new ArrayList<>();
            for (Candidate c : list) {
                versionOf.putIfAbsent(c.chunkId(), c.versionId());
                ids.add(c.chunkId());
            }
            rankings.add(ids);
        }
        List<Candidate> out = new ArrayList<>();
        for (Rrf.Fused f : Rrf.fuse(rankings, props.rrfK())) {
            fusedScore.put(f.id(), f.score());
            out.add(new Candidate(f.id(), versionOf.get(f.id()), f.score()));
        }
        return out;
    }

    private List<RetrievedChunk> rerank(String question, List<RetrievedChunk> rechecked, Map<UUID, Double> scores,
            List<String> degraded) {
        List<RetrievedChunk> candidates = rechecked.size() > props.rerankCandidates()
                ? rechecked.subList(0, props.rerankCandidates()) : rechecked;
        long t0 = System.nanoTime();
        String outcome = "SUCCESS";
        try {
            if (!reranker.available()) {
                log.info("operation=reranker.score status=SKIPPED reason=DISABLED_OR_BACKOFF");
                throw new Reranker.RerankerUnavailableException("RERANKER_UNAVAILABLE");
            }
            List<Reranker.Passage> passages = new ArrayList<>();
            for (RetrievedChunk c : candidates) {
                passages.add(new Reranker.Passage(c.chunkId().toString(),
                        LexicalRetriever.indexText(c.title(), c.sectionPath(), c.text())));
            }
            List<Double> s = reranker.score(question, passages);
            List<RetrievedChunk> out = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                RetrievedChunk c = candidates.get(i);
                scores.put(c.chunkId(), s.get(i));
                out.add(withScore(c, s.get(i).floatValue()));
            }
            out.sort(Comparator.comparingDouble((RetrievedChunk c) -> scores.get(c.chunkId())).reversed()
                    .thenComparing(c -> c.chunkId().toString()));   // textual uuid order (review L1)
            Double threshold = props.rerankScoreThreshold();
            if (threshold != null) {
                out.removeIf(c -> scores.get(c.chunkId()) < threshold);
            }
            return out;
        } catch (Reranker.RerankerUnavailableException e) {
            outcome = "DEGRADED";
            degraded.add(RERANKER_UNAVAILABLE);
            return rechecked;
        } finally {
            metrics.rerank(reranker.modelId(), outcome, System.nanoTime() - t0);
        }
    }

    private static RetrievedChunk withScore(RetrievedChunk c, float score) {
        return new RetrievedChunk(c.chunkId(), c.documentId(), c.versionId(), c.versionNumber(), c.chunkIndex(),
                c.title(), c.sectionPath(), c.pageNumber(), c.language(), c.text(), c.tokenCount(), c.contentHash(),
                score, c.classification());
    }

    private static Map<UUID, Integer> ranks(List<Candidate> list) {
        Map<UUID, Integer> out = new HashMap<>();
        if (list != null) {
            int r = 0;
            for (Candidate c : list) {
                out.putIfAbsent(c.chunkId(), ++r);
            }
        }
        return out;
    }

    /**
     * Authorisation recheck: candidate documents are re-evaluated and chunk text is loaded from PostgreSQL only for
     * chunks that still belong to a READY active version of a readable, non-deleted document. Keeps the input order.
     */
    private List<RetrievedChunk> recheck(CurrentUser user, List<Candidate> ordered,
            Map<UUID, AuthorizedVersion> authorized) {
        Map<UUID, Candidate> byChunk = new LinkedHashMap<>();
        for (Candidate h : ordered) {
            if (h.versionId() != null && authorized.containsKey(h.versionId())) {
                byChunk.putIfAbsent(h.chunkId(), h);
            }
        }
        if (byChunk.isEmpty()) {
            return List.of();
        }
        Set<UUID> docIds = new HashSet<>();
        byChunk.values().forEach(h -> docIds.add(authorized.get(h.versionId()).documentId()));
        Set<UUID> stillReadable = permissions.readableDocuments(user, docIds);

        record Row(UUID chunkId, UUID versionId, int chunkIndex, String text, Integer page, String section,
                String language, int tokens, String hash) {
        }
        Map<UUID, Row> rows = new HashMap<>();
        jdbc.sql("""
                SELECT c.id, c.document_version_id, c.chunk_index, c.text, c.page_number, c.section_path, c.language,
                       c.token_count, c.content_hash
                  FROM document_chunks c
                  JOIN document_versions v ON v.tenant_id = c.tenant_id AND v.id = c.document_version_id
                  JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                 WHERE c.tenant_id = :t AND c.id IN (:ids)
                   AND v.status = 'READY' AND d.active_version_id = v.id AND d.status = 'READY' AND d.deleted_at IS NULL
                """).param("t", user.tenantId()).param("ids", List.copyOf(byChunk.keySet()))
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3),
                        rs.getString(4), (Integer) rs.getObject(5), rs.getString(6), rs.getString(7), rs.getInt(8),
                        rs.getString(9)))
                .list().forEach(r -> rows.put(r.chunkId(), r));
        List<RetrievedChunk> out = new ArrayList<>();
        for (Candidate h : byChunk.values()) {
            Row r = rows.get(h.chunkId());
            AuthorizedVersion v = authorized.get(h.versionId());
            if (r == null || v == null || !h.versionId().equals(r.versionId())
                    || !stillReadable.contains(v.documentId())) {
                continue;
            }
            out.add(new RetrievedChunk(r.chunkId(), v.documentId(), v.versionId(), v.versionNumber(), r.chunkIndex(),
                    v.title(), r.section(), r.page(), r.language(), r.text(), r.tokens(), r.hash(), (float) h.score(),
                    v.classification()));
        }
        return out;
    }

    /** De-duplicates by content hash and keeps the best chunks within final top-k and the token budget. */
    private List<RetrievedChunk> budget(List<RetrievedChunk> ranked) {
        List<RetrievedChunk> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int used = 0;
        for (RetrievedChunk c : ranked) {
            if (out.size() >= rag.finalTopK()) {
                break;
            }
            if (!seen.add(c.contentHash())) {
                continue;
            }
            int cost = c.tokenCount() + PromptBuilder.SOURCE_OVERHEAD_TOKENS;
            if (used + cost > rag.maxContextTokens()) {
                continue;
            }
            used += cost;
            out.add(c);
        }
        return out;
    }

    public static Classification effective(List<RetrievedChunk> chunks, Classification input) {
        List<Classification> parts = new ArrayList<>();
        parts.add(input);
        chunks.forEach(c -> parts.add(c.classification()));
        return Classification.effective(parts);
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
