package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** BM25 rules (tokenizer, k1 / b, DF from the given corpus only, deterministic ties) and RRF. */
class LexicalRetrievalTest {

    static UUID id(int n) {
        return UUID.fromString(String.format("00000000-0000-0000-0000-%012d", n));
    }

    @Test
    void policyIdsDatesAndNumbersStayWholeTokens() {
        List<String> t = LexicalTokenizer.tokenize("See HR-POL-001 on 2026-01-01, max HKD 2,000 or 1.5 days.");
        assertThat(t).contains("hr-pol-001", "2026-01-01", "2000", "1.5", "hkd", "see", "days");
        // the parts of an identifier are indexed too, so "POL 001" still matches
        assertThat(t).contains("hr", "pol", "001");
        assertThat(t).doesNotContain("2,000", "HR-POL-001");
    }

    @Test
    void chineseUsesUnigramsAndBigramsAndChineseDatesAreNormalised() {
        assertThat(LexicalTokenizer.tokenize("年假政策")).containsExactly("年", "年假", "假", "假政", "政", "政策", "策");
        assertThat(LexicalTokenizer.tokenize("2026年1月1日")).containsExactly("2026-01-01");
        assertThat(LexicalTokenizer.tokenize("入職滿三年：18 日")).contains("入職", "滿三", "18", "日");
    }

    @Test
    void englishIsLowerCasedAndHyphenatedWordsAreSplit() {
        assertThat(LexicalTokenizer.tokenize("Multi-Factor Authentication P1"))
                .containsExactly("multi", "factor", "authentication", "p1");
        assertThat(LexicalTokenizer.tokenize("ＨＲ－ＰＯＬ－００１")).contains("hr-pol-001");   // NFKC full-width
        assertThat(LexicalTokenizer.tokenize("")).isEmpty();
        assertThat(LexicalTokenizer.tokenize(null)).isEmpty();
    }

    @Test
    void policyIdQueryFindsThePolicyChunkFirst() {
        List<Bm25.Doc> docs = List.of(
                new Bm25.Doc(id(1), LexicalTokenizer.tokenize("Sick leave is governed by HR-POL-002.")),
                new Bm25.Doc(id(2), LexicalTokenizer.tokenize("Annual Leave Policy HR-POL-001 basic entitlement 15 days")),
                new Bm25.Doc(id(3), LexicalTokenizer.tokenize("Remote work policy HR-POL-003")));
        List<Bm25.Scored> r = Bm25.rank(LexicalTokenizer.tokenize("HR-POL-001"), docs, 20);
        assertThat(r.getFirst().id()).isEqualTo(id(2));
    }

    @Test
    void scoreMatchesTheOkapiFormulaWithK1AndB() {
        List<Bm25.Doc> docs = List.of(new Bm25.Doc(id(1), List.of("a", "b", "a")),
                new Bm25.Doc(id(2), List.of("b", "c")));
        List<Bm25.Scored> r = Bm25.rank(List.of("a"), docs, 10);
        double n = 2;
        double df = 1;
        double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
        double avgdl = 2.5;
        double expected = idf * 2 * (1.2 + 1) / (2 + 1.2 * (1 - 0.75 + 0.75 * 3 / avgdl));
        assertThat(r).hasSize(1);
        assertThat(r.getFirst().score()).isCloseTo(expected, within(1e-12));
    }

    @Test
    void documentFrequencyComesOnlyFromTheGivenCorpus() {
        // the same document scores differently when another (e.g. unauthorised) document is part of the corpus:
        // the retriever must therefore only ever be given the user's authorised chunks
        Bm25.Doc target = new Bm25.Doc(id(1), List.of("canary", "x"));
        double alone = Bm25.rank(List.of("canary"), List.of(target, new Bm25.Doc(id(2), List.of("y"))), 5)
                .getFirst().score();
        double withOther = Bm25.rank(List.of("canary"), List.of(target, new Bm25.Doc(id(2), List.of("canary"))), 5)
                .getFirst().score();
        assertThat(alone).isGreaterThan(withOther);
    }

    @Test
    void tiesAreOrderedByChunkIdAndTopKIsApplied() {
        List<Bm25.Doc> docs = new ArrayList<>();
        for (int i = 30; i >= 1; i--) {
            docs.add(new Bm25.Doc(id(i), List.of("same", "text")));
        }
        List<Bm25.Scored> r = Bm25.rank(List.of("same"), docs, 20);
        assertThat(r).hasSize(20);
        assertThat(r.getFirst().id()).isEqualTo(id(1));
        assertThat(r.getLast().id()).isEqualTo(id(20));
        assertThat(Bm25.rank(List.of("absent"), docs, 20)).isEmpty();
        assertThat(Bm25.rank(List.of(), docs, 20)).isEmpty();
    }

    @Test
    void tiesUseTextualUuidOrderLikePostgresNotTheSignedJavaCompare() {
        // UUID.compareTo compares signed longs, so "f..." would sort before "0..."; text order puts "0..." first
        UUID high = UUID.fromString("ffffffff-0000-0000-0000-000000000001");
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000000002");
        assertThat(high.compareTo(low)).isNegative();
        List<Bm25.Scored> r = Bm25.rank(List.of("same"), List.of(new Bm25.Doc(high, List.of("same")),
                new Bm25.Doc(low, List.of("same"))), 5);
        assertThat(r).extracting(Bm25.Scored::id).containsExactly(low, high);
        // dense [high, low] and lexical [low, high]: equal RRF scores, so text order decides
        assertThat(Rrf.fuse(List.of(List.of(high, low), List.of(low, high)), 60)).extracting(Rrf.Fused::id)
                .containsExactly(low, high);
    }

    @Test
    void rrfSumsReciprocalRanksStartingAtOneAndIgnoresMissingDocuments() {
        // dense: 1, 2, 3   lexical: 3, 4
        List<Rrf.Fused> f = Rrf.fuse(List.of(List.of(id(1), id(2), id(3)), List.of(id(3), id(4))), 60);
        // id2 (dense rank 2) and id4 (lexical rank 2) tie at 1/62 and are ordered by chunk id
        assertThat(f).extracting(Rrf.Fused::id).containsExactly(id(3), id(1), id(2), id(4));
        assertThat(f.getFirst().score()).isCloseTo(1.0 / 63 + 1.0 / 61, within(1e-12));
        assertThat(f.get(1).score()).isCloseTo(1.0 / 61, within(1e-12));
        assertThat(f.get(2).score()).isCloseTo(1.0 / 62, within(1e-12));
        assertThat(f.get(3).score()).isCloseTo(1.0 / 62, within(1e-12));
    }

    @Test
    void rrfDeduplicatesWithinOneRankingAndBreaksTiesByChunkId() {
        List<Rrf.Fused> f = Rrf.fuse(List.of(List.of(id(5), id(5), id(6)), List.of(id(6), id(5))), 60);
        // id5: 1/61 + 1/62, id6: 1/62 + 1/61 -> tie, ordered by id
        assertThat(f).extracting(Rrf.Fused::id).containsExactly(id(5), id(6));
        assertThat(f.getFirst().score()).isCloseTo(f.get(1).score(), within(1e-15));
        assertThat(Rrf.fuse(List.of(List.of(), List.of()), 60)).isEmpty();
    }
}
