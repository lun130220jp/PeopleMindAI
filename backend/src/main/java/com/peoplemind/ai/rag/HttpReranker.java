package com.peoplemind.ai.rag;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.common.config.RetrievalProperties;
import com.peoplemind.ai.common.security.ServiceCredentialFilter;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls the local cross-encoder of the agent service ({@code POST /internal/v1/rerank}) with its own service
 * credential (RERANKER_API_SECRET, {@code Authorization: Service <secret>}). The read timeout is the spec's 30 s.
 * After a failure the reranker is skipped for {@link #BACKOFF} so a broken reranker does not add 30 s to every
 * question. Query and passage text are never logged.
 */
@Component
public class HttpReranker implements Reranker {

    private static final Logger log = LoggerFactory.getLogger(HttpReranker.class);
    static final Duration BACKOFF = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RetrievalProperties.Reranker cfg;
    private final RestClient client;
    private final Clock clock;
    private volatile Instant failedAt = Instant.EPOCH;
    private volatile String model = "unknown";

    public HttpReranker(RetrievalProperties props, PeopleMindProperties pm, Clock clock,
            io.micrometer.observation.ObservationRegistry observations) {
        this.cfg = props.reranker();
        this.clock = clock;
        String secret = cfg.apiSecret();
        if (cfg.enabled()) {
            if (secret == null || secret.length() < ServiceCredentialFilter.MIN_SECRET_LENGTH) {
                throw new IllegalStateException("RERANKER_API_SECRET must be set (at least "
                        + ServiceCredentialFilter.MIN_SECRET_LENGTH + " characters) when the reranker is enabled");
            }
            if (secret.equals(pm.security().agentServiceSecret()) || secret.equals(pm.security().n8nServiceSecret())) {
                throw new IllegalStateException("RERANKER_API_SECRET must differ from the other service secrets");
            }
        }
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                // Uvicorn serves HTTP/1.1; a cleartext h2c upgrade can stall request-body delivery.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(cfg.timeoutSeconds()));
        // observed client: a span per rerank call with the W3C traceparent header, so the agent-service reranker
        // span joins the chat request's trace; URIs carry no query text
        this.client = RestClient.builder().baseUrl(cfg.baseUrl() == null ? "http://agent-service:8000" : cfg.baseUrl())
                .requestFactory(factory).observationRegistry(observations).build();
    }

    @Override
    public String modelId() {
        return model;
    }

    @Override
    public boolean available() {
        return cfg.enabled() && Duration.between(failedAt, clock.instant()).compareTo(BACKOFF) >= 0;
    }

    @Override
    public List<Double> score(String query, List<Passage> passages) {
        if (!cfg.enabled()) {
            log.info("operation=reranker.score status=SKIPPED reason=DISABLED");
            throw new RerankerUnavailableException("RERANKER_DISABLED");
        }
        if (passages.isEmpty()) {
            log.info("operation=reranker.score status=SKIPPED reason=EMPTY_PASSAGES");
            return List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        List<Map<String, String>> ps = new ArrayList<>();
        passages.forEach(p -> ps.add(Map.of("id", p.id(), "text", p.text())));
        body.put("passages", ps);
        long started = System.nanoTime();
        log.info("operation=reranker.score status=STARTED candidate_count={} timeout_seconds={}",
                passages.size(), cfg.timeoutSeconds());
        try {
            String raw = client.post().uri("/internal/v1/rerank").contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", ServiceCredentialFilter.SCHEME + cfg.apiSecret())
                    .body(JSON.writeValueAsString(body)).retrieve().body(String.class);
            List<Double> scores = parse(raw, passages);
            log.info("operation=reranker.score status=SUCCESS candidate_count={} score_count={} duration_ms={}",
                    passages.size(), scores.size(), (System.nanoTime() - started) / 1_000_000);
            return scores;
        } catch (RerankerUnavailableException e) {
            failedAt = clock.instant();
            log.warn("operation=reranker.score status=FAILED duration_ms={} error_code={}",
                    (System.nanoTime() - started) / 1_000_000, e.reason());
            throw e;
        } catch (RuntimeException e) {
            failedAt = clock.instant();
            log.warn("operation=reranker.score status=FAILED duration_ms={} error_code=RERANKER_UNAVAILABLE error_type={}",
                    (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
            throw new RerankerUnavailableException("RERANKER_UNAVAILABLE");
        }
    }

    /** One finite score per passage, matched by id and returned in input order; anything else is rejected. */
    List<Double> parse(String raw, List<Passage> passages) {
        JsonNode root;
        try {
            root = JSON.readTree(raw == null ? "" : raw);
        } catch (RuntimeException e) {
            throw new RerankerUnavailableException("RERANKER_INVALID_RESPONSE");
        }
        JsonNode scores = root == null ? null : root.get("scores");
        if (scores == null || !scores.isArray() || scores.size() != passages.size()) {
            throw new RerankerUnavailableException("RERANKER_INVALID_RESPONSE");
        }
        List<Double> out = new ArrayList<>(passages.size());
        for (int i = 0; i < passages.size(); i++) {
            JsonNode s = scores.get(i);
            JsonNode id = s == null ? null : s.get("id");
            JsonNode score = s == null ? null : s.get("score");
            if (id == null || !passages.get(i).id().equals(id.asString()) || score == null || !score.isNumber()
                    || !Double.isFinite(score.asDouble())) {
                throw new RerankerUnavailableException("RERANKER_INVALID_RESPONSE");
            }
            out.add(score.asDouble());
        }
        JsonNode m = root.get("model");
        if (m != null && m.isString()) {
            model = m.asString();
        }
        return out;
    }
}
