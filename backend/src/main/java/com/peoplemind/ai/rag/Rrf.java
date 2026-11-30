package com.peoplemind.ai.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Reciprocal Rank Fusion: score(d) = sum over retrievers of 1 / (k + rank), ranks start at 1 and a
 * retriever that did not return d contributes nothing. Duplicates inside one ranking count once (best rank).
 * Ties are ordered by chunk id.
 */
public final class Rrf {

    public record Fused(UUID id, double score) {
    }

    private Rrf() {
    }

    public static List<Fused> fuse(List<List<UUID>> rankings, int k) {
        Map<UUID, Double> scores = new LinkedHashMap<>();
        for (List<UUID> ranking : rankings) {
            Set<UUID> seen = new HashSet<>();
            int rank = 0;
            for (UUID id : ranking) {
                if (!seen.add(id)) {
                    continue;
                }
                rank++;
                scores.merge(id, 1.0 / (k + rank), Double::sum);
            }
        }
        List<Fused> out = new ArrayList<>();
        scores.forEach((id, s) -> out.add(new Fused(id, s)));
        // ties: textual uuid order, as PostgreSQL and Python sort them (UUID.compareTo is signed; review L1)
        out.sort(Comparator.comparingDouble(Fused::score).reversed().thenComparing(f -> f.id().toString()));
        return out;
    }
}
