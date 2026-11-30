package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.ModelRouter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Memory label feeds the model policy, tested without a model or a cloud provider. */
class EffectiveClassificationTest {

    static RetrievedChunk chunk(Classification c) {
        return new RetrievedChunk(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 0, "Leave Policy",
                "Leave", null, "en", "Employees receive 15 days.", 6, "h", 0.9f, c);
    }

    static ConversationMemory.Memory memory(Classification c) {
        return new ConversationMemory.Memory(List.of(new ConversationMemory.Turn("q", "a")), c, 10, 0);
    }

    @Test
    void confidentialMemoryRaisesAnswersBuiltFromLowerSources() {
        Classification e = ChatService.effectiveClassification(
                List.of(chunk(Classification.PUBLIC), chunk(Classification.INTERNAL)),
                memory(Classification.CONFIDENTIAL));
        assertThat(e).isEqualTo(Classification.CONFIDENTIAL);
        // even a tenant that allows cloud with fallback is denied CLOUD and kept LOCAL under AUTO
        ModelRouter.Policy open = new ModelRouter.Policy(true, true);
        assertThat(ModelRouter.decide(e, ModelRouter.Preference.CLOUD, open, true, true).allowed()).isFalse();
        assertThat(ModelRouter.decide(e, ModelRouter.Preference.AUTO, open, false, true).allowed()).isFalse();
        assertThat(ModelRouter.decide(e, ModelRouter.Preference.AUTO, open, true, true).provider())
                .isEqualTo(ModelRouter.Provider.LOCAL);
    }

    @Test
    void memoryNeverLowersTheSourceClassification() {
        assertThat(ChatService.effectiveClassification(List.of(chunk(Classification.RESTRICTED)),
                memory(Classification.PUBLIC))).isEqualTo(Classification.RESTRICTED);
    }

    @Test
    void emptyMemoryUsesTheQuestionAndSourcesOnly() {
        assertThat(ChatService.effectiveClassification(List.of(chunk(Classification.PUBLIC)),
                ConversationMemory.Memory.EMPTY)).isEqualTo(Classification.INTERNAL);
    }
}
