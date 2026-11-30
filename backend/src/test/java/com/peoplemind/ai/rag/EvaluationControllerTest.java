package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/**
 * The retrieval-ranking probe is off by default (EVALUATION_API_ENABLED=false) and then indistinguishable from 404.
 * When enabled, the audit row records the real outcome of the probe. Mockito doubles are TEST-ONLY.
 */
class EvaluationControllerTest {

    @Test
    void disabledEvaluationApiAnswersNotFoundBeforeTouchingRetrieval() {
        // retrieval and properties are null: the disabled endpoint must not reach them at all
        EvaluationController controller = new EvaluationController(null, null, null, false);
        assertThatThrownBy(() -> controller.retrieval(null, new EvaluationController.RetrievalProbe("HR-POL-001")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void failedProbeIsAuditedAsFailureWithTheQueryLengthOnly() {
        RetrievalService retrieval = mock(RetrievalService.class);
        RagProperties rag = mock(RagProperties.class);
        AuditService audit = mock(AuditService.class);
        when(rag.maxQueryChars()).thenReturn(2000);
        when(retrieval.retrieve(any(CurrentUser.class), anyString()))
                .thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", "unavailable"));
        CurrentUser user = new CurrentUser(UUID.randomUUID(), UUID.randomUUID(), "apex", "david", "David",
                UUID.randomUUID(), Set.of(), Set.of(), Set.of(), UUID.randomUUID(), Instant.now().plusSeconds(60));
        EvaluationController controller = new EvaluationController(retrieval, rag, audit, true);

        assertThatThrownBy(() -> controller.retrieval(user, new EvaluationController.RetrievalProbe("年假")))
                .isInstanceOf(ApiException.class);

        ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
        verify(audit).recordIndependent(entry.capture());
        assertThat(entry.getValue().action()).isEqualTo("EVALUATION_RETRIEVAL_PROBE");
        assertThat(entry.getValue().result()).isEqualTo("FAILURE");
        assertThat(entry.getValue().details()).isEqualTo(java.util.Map.of("queryLength", 2));
    }
}
