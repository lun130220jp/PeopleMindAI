package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.common.error.TraceIds;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Independent re-review N4: a tenant whose scheduled report could not be created must not look like success to n8n. */
class ReportScheduleControllerTest {

    private final ReportService service = mock(ReportService.class);
    private final TraceIds traceIds = mock(TraceIds.class);
    private final ReportScheduleController controller = new ReportScheduleController(service, traceIds);

    @Test
    void allTenantsHandledAnswers200() {
        when(service.scheduleMonthly(null)).thenReturn(List.of(Map.of("status", "CREATED"), Map.of("status", "EXISTING")));
        assertThat(controller.monthly().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anyTenantErrorAnswers503SoThatN8nRetriesAndTheExecutionFails() {
        List<Map<String, Object>> results = List.of(Map.of("status", "CREATED"), Map.of("status", "ERROR"));
        when(service.scheduleMonthly(null)).thenReturn(results);
        var response = controller.monthly();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("reports", results);
    }
}
