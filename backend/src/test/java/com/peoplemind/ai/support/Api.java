package com.peoplemind.ai.support;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Small HTTP helper for integration tests against the real running application (random port). Tokens are
 * obtained through the real login endpoint with the per-JVM generated demo passwords and cached per server
 * port, because login is rate limited to 5 attempts per minute per IP + tenant + username.
 */
public final class Api {

    public static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

    private final int port;
    private final RestClient client;

    public Api(int port) {
        this.port = port;
        this.client = RestClient.create("http://localhost:" + port);
    }

    public record Response(int status, HttpHeaders headers, String raw) {
        public JsonNode json() {
            return raw == null || raw.isBlank() ? JSON.nullNode() : JSON.readTree(raw);
        }

        public String errorCode() {
            return json().path("errorCode").asString();
        }
    }

    /** Cached bearer token of a seeded demo user. */
    public String token(String tenant, String username) {
        return TOKENS.computeIfAbsent(port + "|" + tenant + "|" + username, k -> {
            Response r = login(tenant, username, TestSecrets.demoPassword(tenant, username));
            if (r.status() != 200) {
                throw new IllegalStateException("login failed for " + tenant + "/" + username + ": " + r.status() + " " + r.raw());
            }
            return r.json().path("accessToken").asString();
        });
    }

    public Response login(String tenant, String username, String password) {
        return send(HttpMethod.POST, "/api/v1/auth/login", null,
                JSON.writeValueAsString(Map.of("tenantCode", tenant, "username", username, "password", password)), Map.of());
    }

    public Response get(String path, String token) {
        return send(HttpMethod.GET, path, token, null, Map.of());
    }

    public Response post(String path, String token, String body) {
        return send(HttpMethod.POST, path, token, body, Map.of());
    }

    public Response post(String path, String token, String body, Map<String, String> headers) {
        return send(HttpMethod.POST, path, token, body, headers);
    }

    public Response patch(String path, String token, String body) {
        return send(HttpMethod.PATCH, path, token, body, Map.of());
    }

    public Response put(String path, String token, String body) {
        return send(HttpMethod.PUT, path, token, body, Map.of());
    }

    public Response send(HttpMethod method, String path, String token, String body, Map<String, String> headers) {
        var spec = client.method(method).uri(path).accept(MediaType.APPLICATION_JSON,
                MediaType.APPLICATION_PROBLEM_JSON);
        if (token != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        for (var h : headers.entrySet()) {
            spec = spec.header(h.getKey(), h.getValue());
        }
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((req, res) -> new Response(res.getStatusCode().value(), res.getHeaders(),
                new String(res.getBody().readAllBytes())));
    }

    /** Multipart upload (field {@code file}) plus optional form fields. */
    public Response upload(String path, String token, String filename, byte[] content, Map<String, String> fields) {
        var parts = new org.springframework.util.LinkedMultiValueMap<String, Object>();
        parts.add("file", new org.springframework.core.io.ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        fields.forEach(parts::add);
        return client.post().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts)
                .exchange((req, res) -> new Response(res.getStatusCode().value(), res.getHeaders(),
                        new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** Raw bytes of a download. */
    public record Binary(int status, HttpHeaders headers, byte[] body) {
    }

    public Binary download(String path, String token) {
        return client.get().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange((req, res) -> new Binary(res.getStatusCode().value(), res.getHeaders(),
                        res.getBody().readAllBytes()));
    }

    /** One Server-Sent Event. */
    public record SseEvent(String id, String event, JsonNode data) {
    }

    public record ChatResult(int status, HttpHeaders headers, java.util.List<SseEvent> events, String raw) {
        public java.util.List<String> names() {
            return events.stream().map(SseEvent::event).toList();
        }

        public SseEvent first(String name) {
            return events.stream().filter(e -> name.equals(e.event())).findFirst()
                    .orElseThrow(() -> new AssertionError("no " + name + " event in " + names()));
        }

        public String answer() {
            StringBuilder sb = new StringBuilder();
            events.stream().filter(e -> "answer_delta".equals(e.event()))
                    .forEach(e -> sb.append(e.data().path("text").asString()));
            return sb.toString();
        }

        public String errorCode() {
            return status == 200 ? first("error").data().path("errorCode").asString()
                    : JSON.readTree(raw).path("errorCode").asString();
        }
    }

    /** POST /api/v1/chat, reading the complete event stream. */
    public ChatResult chat(String token, Object body) {
        return client.post().uri("/api/v1/chat").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
                .contentType(MediaType.APPLICATION_JSON).body(json(body))
                .exchange((req, res) -> {
                    String raw = new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    return new ChatResult(res.getStatusCode().value(), res.getHeaders(),
                            res.getStatusCode().value() == 200 ? parseSse(raw) : java.util.List.of(), raw);
                });
    }

    /** GET of an event stream (agent jobs), read until the server completes it. */
    public ChatResult stream(String path, String token, String lastEventId) {
        var spec = client.get().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON);
        if (lastEventId != null) {
            spec = spec.header("Last-Event-ID", lastEventId);
        }
        return spec.exchange((req, res) -> {
            String raw = new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return new ChatResult(res.getStatusCode().value(), res.getHeaders(),
                    res.getStatusCode().value() == 200 ? parseSse(raw) : java.util.List.of(), raw);
        });
    }

    static java.util.List<SseEvent> parseSse(String raw) {
        java.util.List<SseEvent> out = new java.util.ArrayList<>();
        for (String block : raw.replace("\r\n", "\n").split("\n\n")) {
            String id = null;
            String event = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("id:")) {
                    id = line.substring(3).strip();
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).strip();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5).strip());
                }
            }
            if (event != null) {
                out.add(new SseEvent(id, event, JSON.readTree(data.toString())));
            }
        }
        return out;
    }

    public static String json(Object value) {
        return JSON.writeValueAsString(value);
    }
}
