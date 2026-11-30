package com.peoplemind.ai.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.support.LogCapture;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StubWorkflowLoggingTest {
    @Test
    void callbackLogsDeduplicationCountsAndFailureWithoutExceptionContent() {
        var service = mock(NotificationService.class);
        var controller = new WorkflowNotificationController(service);
        var request = new WorkflowNotificationController.DeliveryRequest(UUID.randomUUID(), UUID.randomUUID(),
                "LEAVE_SUBMITTED", "APPROVER");
        var result = new NotificationService.DeliveryResult(request.eventId(), "LEAVE_SUBMITTED", "APPROVER", 1, 2);
        when(service.deliver(any(), any(), any(), any())).thenReturn(result)
                .thenThrow(new IllegalStateException("PRIVATE_WORKFLOW_BODY"));
        try (var logs = new LogCapture(WorkflowNotificationController.class)) {
            assertThat(controller.deliver(request)).isEqualTo(result);
            assertThatThrownBy(() -> controller.deliver(request)).isInstanceOf(IllegalStateException.class);
            assertThat(logs.messages()).contains("operation=workflow.callback", "status=SUCCESS", "status=FAILED",
                    "created_count=1", "existing_count=2", "duration_ms=").doesNotContain("PRIVATE_WORKFLOW_BODY");
            assertThat(logs.events()).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
        }
    }
}
