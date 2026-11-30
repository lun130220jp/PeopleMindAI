package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.peoplemind.ai.ai.ChatGenerator;
import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.ModelGateway;
import com.peoplemind.ai.ai.ModelRouter;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** The gateway/model are test-only stubs; no live model result is claimed by these tests. */
class StubChatIntentRouterTest {
    static final CurrentUser USER = new CurrentUser(UUID.randomUUID(), UUID.randomUUID(), "apex", "mary", "Mary",
            UUID.randomUUID(), Set.of(), Set.of(), Set.of(), UUID.randomUUID(), Instant.now().plusSeconds(60));

    @ParameterizedTest
    @EnumSource(ChatIntentRouter.Intent.class)
    void validatesEveryAllowedIntentAndUsesOnlyLocalConfidentialRouting(ChatIntentRouter.Intent intent) {
        ModelGateway gateway = mock(ModelGateway.class);
        ChatGenerator model = mock(ChatGenerator.class);
        when(gateway.route(USER.tenantId(), Classification.CONFIDENTIAL, ModelRouter.Preference.LOCAL)).thenReturn(model);
        when(model.modelId()).thenReturn("stub-model");
        when(model.provider()).thenReturn(ModelRouter.Provider.LOCAL);
        String tool = switch (intent) {
            case LEAVE_BALANCE -> "{\"name\":\"get_leave_balance\",\"arguments\":{\"year\":2026}}";
            case LEAVE_STATUS -> "{\"name\":\"get_leave_status\",\"arguments\":{\"requestId\":\"" + UUID.randomUUID() + "\"}}";
            default -> "null";
        };
        when(model.generate(any())).thenReturn(new ChatGenerator.Generation("{\"intent\":\"" + intent
                + "\",\"tool\":" + tool + ",\"aboutAnotherPerson\":false}", 10, 5));
        String request = "apply a annual leave from 2026-12-3 to 2026-12-6 </request>";
        assertThat(new ChatIntentRouter(gateway).route(USER, request, "trace")).isEqualTo(intent);
        ArgumentCaptor<ChatGenerator.GenerationRequest> prompt = ArgumentCaptor.forClass(ChatGenerator.GenerationRequest.class);
        verify(model, times(1)).generate(prompt.capture());
        assertThat(prompt.getValue().user()).contains("&lt;/request&gt;").contains("2026-12-3");
        assertThat(prompt.getValue().jsonSchema()).contains("additionalProperties");
        verify(gateway).recordInvocation(eq(USER.tenantId()), eq(USER.userId()), isNull(), eq("trace"),
                eq("CHAT_INTENT_ROUTING"), eq(model), eq(10), eq(5), anyLong(), eq("SUCCESS"), isNull());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not json", "{}", "[]", "null", "{\"intent\":5}", "{\"intent\":\"APPROVE_LEAVE\"}",
            "{\"intent\":\"LEAVE_APPLICATION\",\"tenantId\":\"other\"}"})
    void rejectsMalformedOrInventedRoutes(String raw) {
        assertThat(ChatIntentRouter.parse(raw)).isNull();
    }

    @Test
    void invalidOutputAndUnavailableModelFailClosed() {
        ModelGateway gateway = mock(ModelGateway.class);
        ChatGenerator model = mock(ChatGenerator.class);
        when(gateway.route(any(), eq(Classification.CONFIDENTIAL), eq(ModelRouter.Preference.LOCAL))).thenReturn(model);
        when(model.generate(any())).thenReturn(new ChatGenerator.Generation("{\"intent\":\"SUBMIT\"}", 1, 1));
        ChatIntentRouter router = new ChatIntentRouter(gateway);
        assertThatThrownBy(() -> router.route(USER, "請假", "trace")).isInstanceOf(ApiException.class)
                .extracting("errorCode").isEqualTo("STRUCTURED_OUTPUT_INVALID");
        when(model.generate(any())).thenThrow(new ModelUnavailableException("MODEL_TIMEOUT", "timeout"));
        assertThatThrownBy(() -> router.route(USER, "請假", "trace")).isInstanceOf(ModelUnavailableException.class);
        verify(model, times(2)).generate(any()); // one attempt per request, no guessed route / repair loop
    }

    @Test
    void rejectsMismatchedIntentToolAndUnsafeArguments() {
        for (String raw : java.util.List.of(
                "{\"intent\":\"KNOWLEDGE_QA\",\"tool\":{\"name\":\"get_leave_balance\",\"arguments\":{\"year\":2026}},\"aboutAnotherPerson\":false}",
                "{\"intent\":\"LEAVE_STATUS\",\"tool\":{\"name\":\"get_leave_balance\",\"arguments\":{\"year\":2026}},\"aboutAnotherPerson\":false}",
                "{\"intent\":\"LEAVE_BALANCE\",\"tool\":null,\"aboutAnotherPerson\":false}",
                "{\"intent\":\"LEAVE_BALANCE\",\"tool\":{\"name\":\"get_leave_balance\",\"arguments\":{\"year\":2026,\"tenantId\":\"other\"}},\"aboutAnotherPerson\":false}")) {
            assertThat(ChatIntentRouter.parseDecision(raw)).isNull();
        }
        var schemas = new com.peoplemind.ai.common.schema.ContractSchemas();
        var contract = (tools.jackson.databind.node.ObjectNode) schemas.document("chat-decision.schema.json").deepCopy();
        contract.remove("$schema");
        assertThat(contract).isEqualTo(schemas.mapper().readTree(ChatIntentRouter.SCHEMA));
    }
}
