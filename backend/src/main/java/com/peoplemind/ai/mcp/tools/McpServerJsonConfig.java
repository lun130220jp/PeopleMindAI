package com.peoplemind.ai.mcp.tools;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.ai.util.JacksonUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON mapper of the MCP server transport (replaces Spring AI's {@code mcpServerJsonMapper}).
 *
 * <p>The Spring AI 2.1 default sets {@code NON_NULL} as <em>content</em> inclusion as well, so the SDK's
 * {@code convertValue(params, CallToolRequest)} silently drops every map entry whose value is {@code null}. A tool
 * argument such as {@code {"key":"departures.changePct","value":null}} (an N/A change rate, ADR-018) then reaches
 * the contract validation without its required {@code value} and the call fails with {@code INVALID_ARGUMENTS}
 * (a regression covered by the transport tests). Tool arguments must arrive exactly as sent, so map
 * contents are always kept; POJO/record properties stay {@code NON_NULL}, i.e. MCP protocol messages serialise as
 * before.
 */
@Configuration(proxyBeanMethods = false)
class McpServerJsonConfig {

    @Bean(name = "mcpServerJsonMapper", defaultCandidate = false)
    JsonMapper mcpServerJsonMapper() {
        return mapper();
    }

    static JsonMapper mapper() {
        return JsonMapper.builder()
                .enable(DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                .addModules(JacksonUtils.instantiateAvailableModules())
                .changeDefaultPropertyInclusion(incl -> JsonInclude.Value.construct(JsonInclude.Include.NON_NULL,
                        JsonInclude.Include.ALWAYS))
                .build();
    }
}
