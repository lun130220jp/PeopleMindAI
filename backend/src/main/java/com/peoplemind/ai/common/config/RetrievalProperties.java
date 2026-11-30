package com.peoplemind.ai.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * retrieval settings, bound from {@code peoplemind.retrieval}.
 *
 * @param strategy               A/B/C experiment switch: {@code dense}, {@code hybrid} (dense + BM25 + RRF) or
 *                               {@code hybrid_rerank} (hybrid + cross-encoder reranker) - RAG_STRATEGY
 * @param bm25TopK               lexical candidates per query (RAG_BM25_TOP_K)
 * @param rrfK                   Reciprocal Rank Fusion constant (RRF_K, 60)
 * @param rerankCandidates       fused candidates sent to the reranker (20)
 * @param rerankScoreThreshold   minimum reranker score; calibrated on the development split (RAG_SCORE_THRESHOLD,
 * see docs/evaluation/m3-retrieval-benchmark.md). {@code null} disables the filter.
 * @param reranker               reranker endpoint of the agent service
 */
@ConfigurationProperties(prefix = "peoplemind.retrieval")
public record RetrievalProperties(Strategy strategy, int bm25TopK, int rrfK, int rerankCandidates,
        Double rerankScoreThreshold, Reranker reranker) {

    public enum Strategy {
        DENSE, HYBRID, HYBRID_RERANK;

        public String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * @param enabled         RERANKER_ENABLED; when false the hybrid_rerank strategy runs degraded (RRF order)
     * @param baseUrl         agent service base URL (internal network only)
     * @param apiSecret       RERANKER_API_SECRET, independent of the agent's MCP / service credentials
     * @param timeoutSeconds: 30 seconds
     */
    public record Reranker(boolean enabled, String baseUrl, String apiSecret, int timeoutSeconds) {

        @Override
        public String toString() {
            return "Reranker[enabled=" + enabled + ", baseUrl=" + baseUrl + ", timeoutSeconds=" + timeoutSeconds + "]";
        }
    }

    public RetrievalProperties {
        if (strategy == null) {
            strategy = Strategy.HYBRID_RERANK;
        }
        if (bm25TopK <= 0 || rrfK <= 0 || rerankCandidates <= 0) {
            throw new IllegalArgumentException("peoplemind.retrieval top-k / rrf-k / rerank-candidates must be positive");
        }
        if (rerankScoreThreshold != null && !Double.isFinite(rerankScoreThreshold)) {
            throw new IllegalArgumentException("peoplemind.retrieval.rerank-score-threshold must be a finite number");
        }
    }
}
