package com.peoplemind.ai.mcp.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.mcp.tools.McpToolCatalog.ToolContract;
import com.peoplemind.ai.observability.AiMetrics;
import com.peoplemind.ai.support.LogCapture;
import io.micrometer.observation.ObservationRegistry;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

class StubMcpLoggingTest {
    @Test
    void unauthenticatedToolIsLoggedAsDeniedWithoutExecutingOrLoggingArguments() {
        SecurityContextHolder.clearContext();
        var schemas = mock(ContractSchemas.class);
        when(schemas.mapper()).thenReturn(JsonMapper.builder().build());
        var executor = new McpToolExecutor(null, schemas, null, null, null, null, null, null,
                mock(AiMetrics.class), ObservationRegistry.NOOP);
        var contract = new ToolContract("get_leave_balance", "description", "READ", "leave:read", "M4",
                null, null, Map.of(), Map.of());
        try (var logs = new LogCapture(McpToolExecutor.class)) {
            var result = executor.traced(contract, (actor, job, args) -> {
                throw new AssertionError("Unauthenticated handler must not execute");
            }, Map.of("PRIVATE_ARGUMENT", "PRIVATE_EMPLOYEE"));
            assertThat(result.isError()).isTrue();
            assertThat(logs.messages()).contains("tool=get_leave_balance", "status=STARTED", "status=DENIED",
                    "status=ERROR", "UNAUTHENTICATED", "duration_ms=").doesNotContain("PRIVATE_");
        }
    }
}
