package com.peoplemind.ai.mcp.tools;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.hr.LeaveService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Shared read implementation, not an alternate MCP endpoint. Callers supply a verified actor. */
@Component
public class OwnLeaveBalanceTool {
    private final LeaveService leaves;
    private final McpToolCatalog.ToolContract contract;
    private final ContractSchemas schemas;

    public OwnLeaveBalanceTool(LeaveService leaves, McpToolCatalog catalog, ContractSchemas schemas) {
        this.leaves = leaves;
        this.contract = catalog.tool("get_leave_balance").orElseThrow();
        this.schemas = schemas;
    }

    public Map<String, Object> read(CurrentUser actor, JsonNode arguments) {
        if (!contract.input().validate(arguments).isEmpty()) {
            throw ApiException.badRequest("TOOL_ARGUMENTS_INVALID", "工具參數不正確。");
        }
        var balance = leaves.myBalance(actor, arguments.path("year").asInt());
        Map<String, Object> output = Map.of("year", balance.year(), "entitlementDays", balance.entitlementDays(),
                "approvedDays", balance.approvedDays(), "reservedDays", balance.reservedDays(),
                "availableDays", balance.availableDays(), "balanceVersion", balance.version());
        if (!contract.output().validate(schemas.mapper().valueToTree(output)).isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RESULT_VALIDATION_FAILED", "年假資料驗證失敗。");
        }
        return output;
    }
}
