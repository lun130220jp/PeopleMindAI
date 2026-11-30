package com.peoplemind.ai.mcp.tools;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.hr.LeaveService;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Shared validated read; authorization remains in LeaveService for both chat and MCP callers. */
@Component
public class LeaveStatusTool {
    private final LeaveService leaves;
    private final McpToolCatalog.ToolContract contract;
    private final ContractSchemas schemas;

    public LeaveStatusTool(LeaveService leaves, McpToolCatalog catalog, ContractSchemas schemas) {
        this.leaves = leaves;
        this.contract = catalog.tool("get_leave_status").orElseThrow();
        this.schemas = schemas;
    }

    public Map<String, Object> read(CurrentUser actor, JsonNode arguments) {
        if (!contract.input().validate(arguments).isEmpty()) {
            throw ApiException.badRequest("TOOL_ARGUMENTS_INVALID", "工具參數不正確。");
        }
        var s = leaves.statusForUser(actor, UUID.fromString(arguments.path("requestId").asString()));
        Map<String, Object> output = Map.of("requestId", s.requestId().toString(), "status", s.status(),
                "startDate", s.startDate().toString(), "endDate", s.endDate().toString(), "requestedDays", s.requestedDays());
        if (!contract.output().validate(schemas.mapper().valueToTree(output)).isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RESULT_VALIDATION_FAILED", "請假單資料驗證失敗。");
        }
        return output;
    }
}
