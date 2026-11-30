package com.peoplemind.ai.rag;

import java.util.List;

/**
 * Cross-encoder reranker: scores (query, passage) pairs. Implementations must return one finite score
 * per passage, in input order, or throw {@link RerankerUnavailableException}; the caller then keeps the RRF order
 * and marks the answer degraded.
 */
public interface Reranker {

    record Passage(String id, String text) {
    }

    String modelId();

    /** True when the reranker is configured and not inside its failure back-off window. */
    boolean available();

    List<Double> score(String query, List<Passage> passages);

    class RerankerUnavailableException extends RuntimeException {

        private final String reason;

        public RerankerUnavailableException(String reason) {
            super(reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
