package com.peoplemind.ai.notification;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Workflow Notification Delivery, called by n8n WF-01 / WF-02 with the
 * N8N_SERVICE credential (SecurityConfig: /internal/v1/workflow/** only). The body names an outbox event and the
 * audience of the workflow branch; recipients and text are resolved by the backend from its own outbox row.
 */
@RestController
public class WorkflowNotificationController {

    private static final Logger log = LoggerFactory.getLogger(WorkflowNotificationController.class);

    private final NotificationService service;

    public WorkflowNotificationController(NotificationService service) {
        this.service = service;
    }

    public record DeliveryRequest(@NotNull UUID tenantId, @NotNull UUID eventId,
            @NotNull @Pattern(regexp = "^[A-Z_]{3,40}$") String eventType,
            @NotNull @Pattern(regexp = "^(APPROVER|REQUESTER|REPORT_SUBSCRIBERS)$") String audience) {
    }

    @PostMapping("/internal/v1/workflow/notifications")
    public NotificationService.DeliveryResult deliver(@Valid @RequestBody DeliveryRequest request) {
        long started = System.nanoTime();
        log.info("operation=workflow.callback status=STARTED event_id={}", request.eventId());
        try {
            var result = service.deliver(request.tenantId(), request.eventId(), request.eventType(), request.audience());
            log.info("operation=workflow.callback status=SUCCESS event_id={} duration_ms={} created_count={} existing_count={}",
                    request.eventId(), (System.nanoTime() - started) / 1_000_000, result.created(), result.existing());
            return result;
        } catch (RuntimeException e) {
            log.warn("operation=workflow.callback status=FAILED event_id={} duration_ms={} error_type={}",
                    request.eventId(), (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
            throw e;
        }
    }
}
