package com.peoplemind.ai.report;

import com.peoplemind.ai.common.error.TraceIds;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * n8n WF-03 monthly report trigger. Only the N8N_SERVICE credential reaches /internal/v1/workflow/**
 * (SecurityConfig). The credential can only <em>start</em> report generation for the previous month: the job runs
 * as each tenant's REPORT_SCHEDULER service principal, and nothing reachable from here can approve or publish.
 */
@RestController
public class ReportScheduleController {

    private final ReportService service;
    private final TraceIds traceIds;

    public ReportScheduleController(ReportService service, TraceIds traceIds) {
        this.service = service;
        this.traceIds = traceIds;
    }

    @PostMapping("/internal/v1/workflow/reports/monthly")
    public org.springframework.http.ResponseEntity<Map<String, Object>> monthly() {
        List<Map<String, Object>> results = service.scheduleMonthly(traceIds.current());
        // a tenant whose report could not be created answers 503 so that n8n retries (the call is idempotent:
        // tenants already done answer EXISTING) and the execution is visibly failed instead of silently skipped
        boolean anyError = results.stream().anyMatch(r -> "ERROR".equals(r.get("status")));
        return org.springframework.http.ResponseEntity
                .status(anyError ? org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE
                        : org.springframework.http.HttpStatus.OK)
                .body(Map.of("reports", results));
    }
}
