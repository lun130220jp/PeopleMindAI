package com.peoplemind.ai.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class NotificationServiceTest {

    private final JsonMapper json = JsonMapper.builder().build();

    Set<String> contractEventTypes() throws Exception {
        try (InputStream in = new ClassPathResource("contracts/outbox-event.schema.json").getInputStream()) {
            JsonNode schema = json.readTree(in);
            Set<String> types = new HashSet<>();
            schema.path("properties").path("eventType").path("enum").forEach(n -> types.add(n.asString()));
            return types;
        }
    }

    @Test
    void everyContractEventTypeHasAnAudienceAndAFixedTitle() throws Exception {
        Set<String> types = contractEventTypes();
        assertThat(types).hasSize(9);
        assertThat(NotificationService.AUDIENCES.keySet()).isEqualTo(types);
        assertThat(NotificationService.TITLES.keySet()).isEqualTo(types);
        NotificationService.TITLES.values().forEach(t -> assertThat(t).hasSizeLessThanOrEqualTo(200)
                .doesNotContain("{", "}"));
    }

    @Test
    void wf01AndWf02AudiencesAreFixedByEventType() {
        assertThat(NotificationService.AUDIENCES.get("LEAVE_SUBMITTED")).isEqualTo(NotificationService.Audience.APPROVER);
        assertThat(NotificationService.AUDIENCES.get("LEAVE_APPROVED")).isEqualTo(NotificationService.Audience.REQUESTER);
        assertThat(NotificationService.AUDIENCES.get("LEAVE_REJECTED")).isEqualTo(NotificationService.Audience.REQUESTER);
        assertThat(NotificationService.AUDIENCES.get("REPORT_PUBLISHED"))
                .isEqualTo(NotificationService.Audience.REPORT_SUBSCRIBERS);
    }

    @Test
    void recipientIdsIgnoreGarbage() {
        NotificationService service = new NotificationService(null, null);
        String a = "a1000000-0000-4000-8000-0000000000f1";
        assertThat(service.recipientIds("{\"recipientUserIds\":[\"" + a + "\",\"x\",null],\"recipientUserId\":\"" + a + "\"}"))
                .hasSize(1).first().hasToString(a);
        assertThat(service.recipientIds("{}")).isEmpty();
    }
}
