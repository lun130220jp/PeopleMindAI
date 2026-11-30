package com.peoplemind.ai.rag;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.config.MemoryProperties;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.knowledge.TokenCounter;
import com.peoplemind.ai.rag.ConversationService.ContextRef;
import com.peoplemind.ai.rag.ConversationService.SourceRef;
import com.peoplemind.ai.rag.ConversationService.StoredMessage;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** ConversationMemory window: 6 turns, 1200 tokens, oldest turns dropped first. */
class ConversationMemoryWindowTest {

    static final TokenCounter TOKENS = new TokenCounter();

    /** ConversationService stand-in: returns a fixed message list instead of reading PostgreSQL. */
    static final class FixedConversations extends ConversationService {
        final List<StoredMessage> messages;

        FixedConversations(List<StoredMessage> messages) {
            super(null, null);
            this.messages = messages;
        }

        @Override
        List<StoredMessage> load(CurrentUser user, UUID conversationId) {
            return messages;
        }
    }

    static SourceRef ref(UUID doc, UUID version) {
        return new SourceRef("S1", doc, version, 1, 0, UUID.randomUUID(), "t", null, null);
    }

    static List<StoredMessage> turns(int n, String filler, Classification cls, List<SourceRef> refs,
            List<ContextRef> ctx) {
        List<StoredMessage> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            out.add(new StoredMessage(UUID.randomUUID(), "USER", "Q" + i + filler, cls, false, List.of(), List.of(),
                    OffsetDateTime.now()));
            out.add(new StoredMessage(UUID.randomUUID(), "ASSISTANT", "A" + i + filler, cls, false, refs, ctx,
                    OffsetDateTime.now()));
        }
        return out;
    }

    static ConversationMemory.Memory load(List<StoredMessage> messages, int maxTurns, int maxTokens) {
        return new ConversationMemory(new FixedConversations(messages), TOKENS,
                new MemoryProperties(maxTurns, maxTokens, true, 300, 160)).load(null, UUID.randomUUID());
    }

    @Test
    void onlyTheSixNewestTurnsAreKeptInChronologicalOrder() {
        SourceRef r = ref(UUID.randomUUID(), UUID.randomUUID());
        ConversationMemory.Memory m = load(turns(9, "", Classification.INTERNAL, List.of(r), List.of()), 6, 1200);
        assertThat(m.turns()).extracting(ConversationMemory.Turn::user)
                .containsExactly("Q4", "Q5", "Q6", "Q7", "Q8", "Q9");
        assertThat(m.excludedTurns()).isZero();
        assertThat(m.tokenCount()).isPositive().isLessThanOrEqualTo(1200);
    }

    @Test
    void theTokenBudgetDropsTheOldestTurnsFirst() {
        SourceRef r = ref(UUID.randomUUID(), UUID.randomUUID());
        String filler = " lorem ipsum".repeat(100);                // roughly 200 tokens per message
        List<StoredMessage> msgs = turns(4, filler, Classification.INTERNAL, List.of(r), List.of());
        int perTurn = TOKENS.count("Q1" + filler) + TOKENS.count("A1" + filler);
        ConversationMemory.Memory m = load(msgs, 6, perTurn * 2 + perTurn / 2);
        assertThat(m.turns()).extracting(ConversationMemory.Turn::user)
                .containsExactly("Q3" + filler, "Q4" + filler);
        assertThat(m.excludedTurns()).isEqualTo(2);
        assertThat(m.tokenCount()).isLessThanOrEqualTo(perTurn * 2 + perTurn / 2);
    }

    @Test
    void classificationAndProvenanceCoverEveryUsedTurn() {
        UUID doc = UUID.randomUUID();
        UUID ver = UUID.randomUUID();
        ContextRef earlier = new ContextRef(UUID.randomUUID(), UUID.randomUUID());
        List<StoredMessage> msgs = new ArrayList<>(turns(1, "", Classification.INTERNAL, List.of(ref(doc, ver)),
                List.of(earlier)));
        msgs.addAll(turns(1, "x", Classification.CONFIDENTIAL, List.of(ref(doc, ver)), List.of()));
        ConversationMemory.Memory m = load(msgs, 6, 1200);
        assertThat(m.classification()).isEqualTo(Classification.CONFIDENTIAL);
        // citations of the used turns plus, transitively, what those turns saw through memory; no duplicates
        assertThat(m.contextRefs()).containsExactlyInAnyOrder(new ContextRef(doc, ver), earlier);
    }

    @Test
    void zeroTurnsDisablesMemory() {
        assertThat(load(turns(2, "", Classification.INTERNAL, List.of(ref(UUID.randomUUID(), UUID.randomUUID())),
                List.of()), 0, 1200).isEmpty()).isTrue();
    }
}
