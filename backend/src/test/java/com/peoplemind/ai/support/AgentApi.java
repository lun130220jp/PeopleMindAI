package com.peoplemind.ai.support;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Test helper for the agent runtime: the internal worker API (service credential), the MCP endpoint (delegation
 * token, JSON-RPC over streamable HTTP) and the public agent-job API.
 */
public final class AgentApi {

    private final Api api;
    private final RestClient client;
    private final AtomicInteger rpcId = new AtomicInteger();

    public AgentApi(int port) {
        this.api = new Api(port);
        this.client = RestClient.create("http://localhost:" + port);
    }

    public Api api() {
        return api;
    }

    /** Internal worker call with the AGENT_SERVICE credential. */
    public Api.Response internal(String path, Object body) {
        return api.send(HttpMethod.POST, path, null, body == null ? null : Api.json(body),
                Map.of("Authorization", "Service " + TestSecrets.AGENT_SERVICE_SECRET));
    }

    public Api.Response claim() {
        return internal("/internal/v1/jobs/claim", null);
    }

    public static Map<String, Object> lease(JsonNode claim) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("leaseToken", claim.path("leaseToken").asString());
        m.put("executionVersion", claim.path("executionVersion").asLong());
        return m;
    }

    public Api.Response createJob(String userToken, String intent, String message) {
        return api.post("/api/v1/agent-jobs", userToken, Api.json(Map.of("intent", intent, "message", message)));
    }

    public record Rpc(int status, JsonNode body, String raw) {
        public JsonNode result() {
            return body.path("result");
        }

        public boolean toolError() {
            return result().path("isError").asBoolean(false);
        }

        /** errorCode of a tool error ({"errorCode": ...} text content). */
        public String toolErrorCode() {
            String text = result().path("content").path(0).path("text").asString("");
            return text.isEmpty() ? "" : Api.JSON.readTree(text).path("errorCode").asString();
        }

        public JsonNode structured() {
            return result().path("structuredContent");
        }
    }

    /** One JSON-RPC request to the stateless MCP endpoint; authorization may be null. */
    public Rpc mcp(String authorization, String method, Object params) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", rpcId.incrementAndGet());
        body.put("method", method);
        body.put("params", params);
        var spec = client.post().uri("/internal/mcp").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM);
        if (authorization != null) {
            spec = spec.header("Authorization", authorization);
        }
        return spec.body(Api.json(body)).exchange((req, res) -> {
            String raw = new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            JsonNode json = Api.JSON.nullNode();
            String trimmed = raw.strip();
            if (trimmed.startsWith("{")) {
                json = Api.JSON.readTree(trimmed);
            } else if (trimmed.contains("data:")) {
                // SSE framing: take the data line
                for (String line : trimmed.split("\n")) {
                    if (line.startsWith("data:")) {
                        json = Api.JSON.readTree(line.substring(5).strip());
                    }
                }
            }
            return new Rpc(res.getStatusCode().value(), json, raw);
        });
    }

    public Rpc callTool(String delegationToken, String tool, Map<String, ?> arguments) {
        return mcp("Bearer " + delegationToken, "tools/call", Map.of("name", tool, "arguments", arguments));
    }

    public static UUID uuid(JsonNode node) {
        return UUID.fromString(node.asString());
    }
}
