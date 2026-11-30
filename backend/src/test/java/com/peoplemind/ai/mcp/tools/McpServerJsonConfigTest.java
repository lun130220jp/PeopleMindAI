package com.peoplemind.ai.mcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The MCP transport mapper keeps null tool-argument values (regression) but still omits null properties. */
class McpServerJsonConfigTest {

    static final String REQUEST = """
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"prepare_report_draft","arguments":
             {"summary":{"metricReferences":[{"key":"departures.changePct","value":null},{"key":"a","value":1}]}}}}
            """;

    @SuppressWarnings("unchecked")
    static Object firstReference(McpSchema.CallToolRequest call) {
        Map<String, Object> summary = (Map<String, Object>) call.arguments().get("summary");
        return ((List<Object>) summary.get("metricReferences")).get(0);
    }

    static McpSchema.CallToolRequest parse(JsonMapper mapper) throws Exception {
        JacksonMcpJsonMapper mcp = new JacksonMcpJsonMapper(mapper);
        McpSchema.JSONRPCRequest rpc = (McpSchema.JSONRPCRequest) McpSchema.deserializeJsonRpcMessage(mcp, REQUEST);
        return mcp.convertValue(rpc.params(), new io.modelcontextprotocol.json.TypeRef<McpSchema.CallToolRequest>() { });
    }

    @Test
    void nullArgumentValuesSurviveTheSdkConversion() throws Exception {
        @SuppressWarnings("unchecked") Map<String, Object> ref = (Map<String, Object>) firstReference(parse(McpServerJsonConfig.mapper()));
        assertThat(ref).containsEntry("key", "departures.changePct").containsKey("value");
        assertThat(ref.get("value")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSpringAiDefaultInclusionWouldDropThem() throws Exception {
        // documents the root cause: NON_NULL content inclusion (Spring AI 2.1 mcpServerJsonMapper)
        JsonMapper springAiDefault = JsonMapper.builder().changeDefaultPropertyInclusion(incl -> incl
                .withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                .withContentInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        assertThat((Map<String, Object>) firstReference(parse(springAiDefault))).doesNotContainKey("value");
    }

    @Test
    void nullRecordPropertiesAreStillOmitted() {
        String json = McpServerJsonConfig.mapper().writeValueAsString(
                McpSchema.CallToolResult.builder().addTextContent("x").build());
        assertThat(json).doesNotContain("null");
        Map<String, Object> roundTrip = McpServerJsonConfig.mapper().readValue("{\"a\":null}",
                new TypeReference<Map<String, Object>>() { });
        assertThat(roundTrip).containsEntry("a", null);
    }

    @Test
    void theOverrideKeepsSpringAiDefaultsExceptContentInclusion() {
        // pins the copied Spring AI 2.1 settings so an upgrade cannot drift silently (review R4-5)
        JsonMapper m = McpServerJsonConfig.mapper();
        assertThat(m.isEnabled(tools.jackson.databind.DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT)).isTrue();
        assertThat(m.isEnabled(tools.jackson.databind.SerializationFeature.FAIL_ON_EMPTY_BEANS)).isFalse();
        var incl = m.serializationConfig().getDefaultPropertyInclusion();
        assertThat(incl.getValueInclusion()).isEqualTo(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
        assertThat(incl.getContentInclusion()).isEqualTo(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS);
    }
}
