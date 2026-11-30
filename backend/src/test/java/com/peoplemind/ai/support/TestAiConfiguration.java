package com.peoplemind.ai.support;

import com.peoplemind.ai.ai.ChatGenerator;
import com.peoplemind.ai.ai.EmbeddingService;
import com.peoplemind.ai.ai.LocalGenerator;
import com.peoplemind.ai.ai.ModelRouter;
import com.peoplemind.ai.ai.ModelUnavailableException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * TEST-ONLY model doubles (mocks are allowed only in labelled tests). They replace Ollama in the
 * automated integration suite so that tests are deterministic and need no 3 GB model; the real models are
 * exercised by the {@code -Plive-ai} tests and {@code scripts/rag-live-check.sh}.
 * <ul>
 *   <li>{@link HashingEmbeddingService}: feature-hashed bag of words / CJK bigrams, L2-normalised, 1024 dims.</li>
 *   <li>{@link ScriptedLocalGenerator}: replies with a queued script, or by default quotes the first sentence of
 *       source S1 as a structured answer citing S1.</li>
 *   <li>{@link OverlapReranker}: scores a passage by the share of query tokens it contains (replaces the
 *       cross-encoder of the agent service; the real model is covered by the agent-service tests and
 *       scripts/benchmark.sh).</li>
 * </ul>
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestAiConfiguration {

    @Bean
    @Primary
    StubChatIntentRouter stubChatIntentRouter(com.peoplemind.ai.ai.ModelGateway gateway) {
        return new StubChatIntentRouter(gateway);
    }

    /** TEST-ONLY router so RAG fixtures keep testing RAG independently of intent classification. */
    public static final class StubChatIntentRouter extends com.peoplemind.ai.rag.ChatIntentRouter {
        public volatile Intent intent = Intent.KNOWLEDGE_QA;
        public volatile boolean realDecision;

        public StubChatIntentRouter(com.peoplemind.ai.ai.ModelGateway gateway) { super(gateway); }

        @Override
        public Intent route(com.peoplemind.ai.common.security.CurrentUser user, String message, String traceId) {
            return intent;
        }

        @Override
        public Decision decide(com.peoplemind.ai.common.security.CurrentUser user, String message, String traceId, String context) {
            if (realDecision || intent == Intent.LEAVE_BALANCE || intent == Intent.LEAVE_STATUS) {
                return super.decide(user, message, traceId, context);
            }
            return new Decision(intent, null, false, null);
        }
    }

    @Bean
    @Primary
    HashingEmbeddingService testEmbeddingService() {
        return new HashingEmbeddingService(1024);
    }

    @Bean
    @Primary
    ScriptedLocalGenerator testLocalGenerator() {
        return new ScriptedLocalGenerator();
    }

    @Bean
    @Primary
    OverlapReranker testReranker() {
        return new OverlapReranker();
    }

    /** TEST-ONLY deterministic reranker; records every call (query and passage ids only). */
    public static final class OverlapReranker implements com.peoplemind.ai.rag.Reranker {

        public volatile boolean failing;
        /** When set, score() waits (max 30 s) until it is released - used to hold a request in flight. */
        public volatile java.util.concurrent.CountDownLatch hold;
        public final List<String> queries = java.util.Collections.synchronizedList(new ArrayList<>());
        public final List<List<String>> passageIds = java.util.Collections.synchronizedList(new ArrayList<>());
        public final List<List<String>> passageTexts = java.util.Collections.synchronizedList(new ArrayList<>());

        public void reset() {
            failing = false;
            hold = null;
            queries.clear();
            passageIds.clear();
            passageTexts.clear();
        }

        @Override
        public String modelId() {
            return "test-overlap-reranker";
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public List<Double> score(String query, List<Passage> passages) {
            queries.add(query);
            passageIds.add(passages.stream().map(Passage::id).toList());
            passageTexts.add(passages.stream().map(Passage::text).toList());
            java.util.concurrent.CountDownLatch h = hold;
            if (h != null) {
                try {
                    h.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failing) {
                throw new RerankerUnavailableException("RERANKER_UNAVAILABLE");
            }
            java.util.Set<String> q = new java.util.HashSet<>(com.peoplemind.ai.rag.LexicalTokenizer.tokenize(query));
            List<Double> out = new ArrayList<>();
            for (Passage p : passages) {
                java.util.Set<String> t = new java.util.HashSet<>(com.peoplemind.ai.rag.LexicalTokenizer.tokenize(p.text()));
                long hit = q.stream().filter(t::contains).count();
                out.add(q.isEmpty() ? 0.0 : (double) hit / q.size());
            }
            return out;
        }
    }

    /** TEST-ONLY deterministic embedding. */
    public static final class HashingEmbeddingService implements EmbeddingService {

        private static final Pattern WORD = Pattern.compile("[\\p{IsLatin}\\p{Nd}]+|\\p{IsHan}+");
        private final int dimension;
        public final AtomicInteger queryCalls = new AtomicInteger();
        public volatile boolean failing;

        HashingEmbeddingService(int dimension) {
            this.dimension = dimension;
        }

        @Override
        public String modelId() {
            return "test-hashing-embedding";
        }

        @Override
        public List<float[]> embedDocuments(List<String> texts) {
            List<float[]> out = new ArrayList<>();
            for (String t : texts) {
                out.add(embed(t));
            }
            return out;
        }

        @Override
        public float[] embedQuery(String query) {
            queryCalls.incrementAndGet();
            if (failing) {
                throw new ModelUnavailableException("EMBEDDING_UNAVAILABLE", "The embedding model is currently unavailable");
            }
            return embed(query);
        }

        float[] embed(String text) {
            float[] v = new float[dimension];
            Matcher m = WORD.matcher(text.toLowerCase(Locale.ROOT));
            while (m.find()) {
                String w = m.group();
                if (Character.UnicodeScript.of(w.codePointAt(0)) == Character.UnicodeScript.HAN) {
                    int[] cps = w.codePoints().toArray();
                    for (int i = 0; i + 1 < cps.length; i++) {
                        add(v, new String(cps, i, 2));
                    }
                    if (cps.length == 1) {
                        add(v, w);
                    }
                } else {
                    add(v, w);
                }
            }
            double norm = 0;
            for (float f : v) {
                norm += f * f;
            }
            if (norm == 0) {
                v[0] = 1;
                return v;
            }
            float inv = (float) (1 / Math.sqrt(norm));
            for (int i = 0; i < v.length; i++) {
                v[i] *= inv;
            }
            return v;
        }

        private void add(float[] v, String token) {
            byte[] h = sha(token);
            int idx = Math.floorMod(((h[0] & 0xff) << 16) | ((h[1] & 0xff) << 8) | (h[2] & 0xff), dimension);
            v[idx] += (h[3] & 1) == 0 ? 1f : -1f;
        }

        private static byte[] sha(String s) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** TEST-ONLY scripted local chat model; records every prompt it receives. */
    public static final class ScriptedLocalGenerator implements LocalGenerator {

        private static final Pattern FIRST_SOURCE = Pattern.compile("(?s)<source id=\"S1\"[^>]*>\\n(.*?)\\n</source>");
        private final ConcurrentLinkedDeque<Function<GenerationRequest, String>> script = new ConcurrentLinkedDeque<>();
        public final List<GenerationRequest> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        public volatile boolean available = true;

        public void reset() {
            script.clear();
            requests.clear();
            available = true;
        }

        /** Queues replies used for the next calls, in order. */
        public void enqueue(Function<GenerationRequest, String> reply) {
            script.addLast(reply);
        }

        @Override
        public ModelRouter.Provider provider() {
            return ModelRouter.Provider.LOCAL;
        }

        @Override
        public String modelId() {
            return "test-scripted-local";
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public Generation generate(GenerationRequest request) {
            requests.add(request);
            Function<GenerationRequest, String> next = script.pollFirst();
            String text = next != null ? next.apply(request) : quoteFirstSource(request);
            return new Generation(text, request.user().length() / 4, text.length() / 4);
        }

        public static String quoteFirstSource(ChatGenerator.GenerationRequest request) {
            Matcher m = FIRST_SOURCE.matcher(request.user());
            if (!m.find()) {
                return "{\"status\":\"INSUFFICIENT_CONTEXT\",\"answer\":\"\",\"sourceIds\":[]}";
            }
            String text = m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                    .replace("&amp;", "&");
            String first = text.length() > 300 ? text.substring(0, 300) : text;
            return "{\"status\":\"ANSWERED\",\"answer\":" + Api.json(first) + ",\"sourceIds\":[\"S1\"]}";
        }
    }
}
