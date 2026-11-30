package com.peoplemind.ai.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Okapi BM25 over one request's corpus: k1 = 1.2, b = 0.75 and
 * idf = ln(1 + (N - df + 0.5) / (df + 0.5)). Document frequencies and the average length are computed only from
 * the documents passed in, which are the chunks the current user is authorised to read in the current tenant, so
 * statistics never leak information about other tenants or restricted documents. Equal scores are ordered by
 * chunk id so the ranking is reproducible.
 */
public final class Bm25 {

    public static final double K1 = 1.2;
    public static final double B = 0.75;

    public record Doc(UUID id, List<String> tokens) {
    }

    public record Scored(UUID id, double score) {
    }

    private Bm25() {
    }

    public static List<Scored> rank(List<String> queryTokens, List<Doc> docs, int topK) {
        if (docs.isEmpty() || queryTokens.isEmpty() || topK <= 0) {
            return List.of();
        }
        Set<String> terms = new LinkedHashSet<>(queryTokens);
        int n = docs.size();
        double totalLength = 0;
        List<Map<String, Integer>> tfs = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();
        for (Doc d : docs) {
            totalLength += d.tokens().size();
            Map<String, Integer> tf = new HashMap<>();
            for (String t : d.tokens()) {
                if (terms.contains(t)) {
                    tf.merge(t, 1, Integer::sum);
                }
            }
            tf.keySet().forEach(t -> df.merge(t, 1, Integer::sum));
            tfs.add(tf);
        }
        double avgdl = totalLength / n;
        List<Scored> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Integer> tf = tfs.get(i);
            if (tf.isEmpty()) {
                continue;
            }
            double len = docs.get(i).tokens().size();
            double score = 0;
            for (Map.Entry<String, Integer> e : tf.entrySet()) {
                int dfi = df.get(e.getKey());
                double idf = Math.log(1 + (n - dfi + 0.5) / (dfi + 0.5));
                double f = e.getValue();
                score += idf * f * (K1 + 1) / (f + K1 * (1 - B + B * len / (avgdl == 0 ? 1 : avgdl)));
            }
            out.add(new Scored(docs.get(i).id(), score));
        }
        // ties: textual uuid order, as PostgreSQL and Python sort them (UUID.compareTo is signed; review L1)
        out.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparing(s -> s.id().toString()));
        return out.size() > topK ? List.copyOf(out.subList(0, topK)) : out;
    }
}
