package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.common.config.RetrievalProperties;
import com.peoplemind.ai.support.LogCapture;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Reranker client: service credential, response validation, timeout and back-off. */
class HttpRerankerTest {

    static final String SECRET = "r".repeat(64);
    HttpServer server;
    final AtomicReference<String> auth = new AtomicReference<>();
    final AtomicReference<String> body = new AtomicReference<>();
    final AtomicReference<String> upgrade = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    String start(int status, String response, long delayMs) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/rerank", ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            upgrade.set(ex.getRequestHeaders().getFirst("Upgrade"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] b = response.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static PeopleMindProperties pm(String agentSecret) {
        return new PeopleMindProperties(null, false, null,
                new PeopleMindProperties.Security(null, null, "i", "a", 60, 60, agentSecret, "n".repeat(64), "", 5,
                        List.of(), 4),
                null, null);
    }

    static HttpReranker client(String url, int timeoutSeconds, String secret, boolean enabled) {
        var props = new RetrievalProperties(RetrievalProperties.Strategy.HYBRID_RERANK, 20, 60, 20, null,
                new RetrievalProperties.Reranker(enabled, url, secret, timeoutSeconds));
        return new HttpReranker(props, pm("a".repeat(64)), Clock.systemUTC(),
                io.micrometer.observation.ObservationRegistry.NOOP);
    }

    final List<Reranker.Passage> passages = List.of(new Reranker.Passage("c1", "annual leave 15 days"),
            new Reranker.Passage("c2", "printer service"));

    @Test
    void sendsTheServiceCredentialAndReturnsScoresInInputOrder() throws Exception {
        String url = start(200, "{\"model\":\"m\",\"scores\":[{\"id\":\"c1\",\"score\":0.9},{\"id\":\"c2\",\"score\":0.1}]}", 0);
        HttpReranker r = client(url, 5, SECRET, true);
        assertThat(r.score("leave", passages)).containsExactly(0.9, 0.1);
        assertThat(auth.get()).isEqualTo("Service " + SECRET);
        assertThat(upgrade.get()).as("HTTP/1.1 reranker must not receive an h2c upgrade").isNull();
        assertThat(body.get()).contains("\"query\":\"leave\"").contains("\"id\":\"c2\"");
        assertThat(r.modelId()).isEqualTo("m");
        assertThat(r.available()).isTrue();
    }

    @Test
    void malformedOrMismatchedResponsesAreRejectedAndTriggerTheBackoff() throws Exception {
        String url = start(200, "{\"scores\":[{\"id\":\"c2\",\"score\":0.9},{\"id\":\"c1\",\"score\":0.1}]}", 0);
        HttpReranker r = client(url, 5, SECRET, true);
        assertThatThrownBy(() -> r.score("leave", passages)).isInstanceOf(Reranker.RerankerUnavailableException.class)
                .hasMessage("RERANKER_INVALID_RESPONSE");
        assertThat(r.available()).isFalse();
        assertThatThrownBy(() -> r.parse("{\"scores\":[{\"id\":\"c1\",\"score\":\"NaN\"},{\"id\":\"c2\",\"score\":1}]}",
                passages)).isInstanceOf(Reranker.RerankerUnavailableException.class);
        assertThatThrownBy(() -> r.parse("{\"scores\":[]}", passages))
                .isInstanceOf(Reranker.RerankerUnavailableException.class);
        assertThatThrownBy(() -> r.parse("<html>", passages))
                .isInstanceOf(Reranker.RerankerUnavailableException.class);
    }

    @Test
    void httpErrorsAndTimeoutsBecomeRerankerUnavailable() throws Exception {
        String url = start(503, "{}", 0);
        assertThatThrownBy(() -> client(url, 5, SECRET, true).score("q", passages))
                .isInstanceOf(Reranker.RerankerUnavailableException.class).hasMessage("RERANKER_UNAVAILABLE");
        server.stop(0);
        String slow = start(200, "{\"scores\":[]}", 3000);
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> client(slow, 1, SECRET, true).score("q", passages))
                .isInstanceOf(Reranker.RerankerUnavailableException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2900);
    }

    @Test
    void secretIsMandatoryDistinctAndNeverPrinted() {
        assertThatThrownBy(() -> client("http://x", 5, "", true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client("http://x", 5, "short", true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client("http://x", 5, "a".repeat(64), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("differ");
        HttpReranker disabled = client("http://x", 5, "", false);
        assertThat(disabled.available()).isFalse();
        assertThatThrownBy(() -> disabled.score("q", passages)).hasMessage("RERANKER_DISABLED");
        assertThat(new RetrievalProperties.Reranker(true, "u", SECRET, 30).toString()).doesNotContain(SECRET);
    }

    @Test
    void logsSuccessfulAndRejectedCallsWithoutBodiesOrCredentials() throws Exception {
        String url = start(200, "{\"scores\":[{\"id\":\"private-id\",\"score\":0.9}]}", 0);
        var r = client(url, 5, SECRET, true);
        var privatePassage = List.of(new Reranker.Passage("private-id", "PRIVATE_EMPLOYEE_TEXT"));
        try (var logs = new LogCapture(HttpReranker.class)) {
            assertThat(r.score("PRIVATE_QUERY", privatePassage)).containsExactly(0.9);
            assertThatThrownBy(() -> r.score("PRIVATE_QUERY", passages))
                    .isInstanceOf(Reranker.RerankerUnavailableException.class);
            assertThat(logs.messages()).contains("status=STARTED", "status=SUCCESS", "status=FAILED",
                    "score_count=1", "RERANKER_INVALID_RESPONSE", "duration_ms=")
                    .doesNotContain("PRIVATE_", "private-id", SECRET);
            assertThat(logs.events()).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
        }
    }
}
