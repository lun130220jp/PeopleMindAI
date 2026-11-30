package com.peoplemind.ai.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class OutboxDispatcherTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void retryPolicyMatchesSpec() {
        // Outbox Event - 5 attempts, back-off 5, 15, 60, 300 seconds
        assertThat(OutboxDispatcher.MAX_ATTEMPTS).isEqualTo(5);
        assertThat(OutboxDispatcher.BACKOFF).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(15),
                Duration.ofSeconds(60), Duration.ofSeconds(300));
    }

    @Test
    void recipientsAcceptBothPayloadShapesAndDropNonIds() {
        String a = "a1000000-0000-4000-8000-0000000000f1";
        String b = "a1000000-0000-4000-8000-0000000000f2";
        assertThat(OutboxDispatcher.recipients(json.readTree("{\"recipientUserIds\":[\"" + a + "\",\"" + b + "\"]}")))
                .containsExactly(a, b);
        assertThat(OutboxDispatcher.recipients(json.readTree("{\"recipientUserId\":\"" + a + "\"}")))
                .containsExactly(a);
        assertThat(OutboxDispatcher.recipients(json.readTree(
                "{\"recipientUserIds\":[\"" + a + "\",\"Robert'); DROP TABLE users;--\"],\"recipientUserId\":\"" + a + "\"}")))
                .containsExactly(a);
        assertThat(OutboxDispatcher.recipients(json.readTree("{\"leaveRequestId\":\"" + a + "\"}"))).isEmpty();
        assertThat(OutboxDispatcher.recipients(json.readTree("{\"recipientUserId\":null}"))).isEqualTo(List.of());
    }

    @Test
    void shortWebhookSecretIsRejectedAtStartup() {
        assertThatThrownBy(() -> new OutboxDispatcher(null, null, null, null, null, true, "http://n8n:5678", "too-short",
                20, 20000, 120))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("N8N_WEBHOOK_SECRET");
    }
}
