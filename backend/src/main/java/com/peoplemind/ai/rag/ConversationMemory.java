package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.config.MemoryProperties;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.knowledge.TokenCounter;
import com.peoplemind.ai.rag.ConversationService.ContextRef;
import com.peoplemind.ai.rag.ConversationService.StoredMessage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Custom conversation memory over PostgreSQL. The isolation key is tenant + user + conversation: only the owner's own,
 * unexpired conversation is read. A turn is one user message followed by the assistant answer; it is usable only
 * if the answer is visible now (every cited source still readable by this user and still the active version) and
 * actually answered from sources. Refusals, "insufficient context" replies, hidden answers and questions that
 * tripped the injection guard are never fed back to the model. At most {@code maxTurns} recent turns within
 * {@code maxTokens} are used; older turns are dropped first. There is no semantic response cache.
 */
@Service
public class ConversationMemory {

    private final ConversationService conversations;
    private final TokenCounter tokens;
    private final MemoryProperties props;

    public ConversationMemory(ConversationService conversations, TokenCounter tokens, MemoryProperties props) {
        this.conversations = conversations;
        this.tokens = tokens;
        this.props = props;
    }

    public record Turn(String user, String assistant) {
    }

    /**
     * Usable memory; {@code classification} is the highest label of the messages it contains and
     * {@code contextRefs} the provenance of every source behind those turns (their citations plus, transitively,
     * what they saw through memory). An answer built from this memory stores {@code contextRefs}, so revoking any
     * of those sources hides it too.
     */
    public record Memory(List<Turn> turns, Classification classification, int tokenCount, int excludedTurns,
            List<ContextRef> contextRefs) {

        public static final Memory EMPTY = new Memory(List.of(), Classification.PUBLIC, 0, 0, List.of());

        public Memory(List<Turn> turns, Classification classification, int tokenCount, int excludedTurns) {
            this(turns, classification, tokenCount, excludedTurns, List.of());
        }

        public boolean isEmpty() {
            return turns.isEmpty();
        }
    }

    public Memory load(CurrentUser user, UUID conversationId) {
        if (conversationId == null || props.maxTurns() == 0) {
            return Memory.EMPTY;
        }
        List<StoredMessage> messages = conversations.load(user, conversationId);
        List<StoredMessage[]> valid = new ArrayList<>();
        int excluded = 0;
        for (int i = 0; i + 1 < messages.size(); i++) {
            StoredMessage u = messages.get(i);
            StoredMessage a = messages.get(i + 1);
            if (!"USER".equals(u.role()) || !"ASSISTANT".equals(a.role())) {
                continue;
            }
            i++;
            if (usable(u, a)) {
                valid.add(new StoredMessage[] {u, a});
            } else {
                excluded++;
            }
        }
        List<Turn> turns = new ArrayList<>();
        List<Classification> labels = new ArrayList<>();
        Set<ContextRef> provenance = new LinkedHashSet<>();
        int used = 0;
        // newest first, then restore chronological order
        for (int i = valid.size() - 1; i >= 0 && turns.size() < props.maxTurns(); i--) {
            StoredMessage[] t = valid.get(i);
            int cost = tokens.count(t[0].content()) + tokens.count(t[1].content());
            if (used + cost > props.maxTokens()) {
                excluded += i + 1;
                break;
            }
            used += cost;
            turns.add(new Turn(t[0].content(), t[1].content()));
            labels.add(t[0].classification());
            labels.add(t[1].classification());
            t[1].citations().forEach(c -> provenance.add(new ContextRef(c.documentId(), c.documentVersionId())));
            provenance.addAll(t[1].contextRefs());
        }
        if (turns.isEmpty()) {
            return new Memory(List.of(), Classification.PUBLIC, 0, excluded);
        }
        Collections.reverse(turns);
        return new Memory(List.copyOf(turns), Classification.effective(labels), used, excluded,
                List.copyOf(provenance));
    }

    static boolean usable(StoredMessage user, StoredMessage assistant) {
        return !assistant.hidden() && !assistant.citations().isEmpty()
                && !ChatService.INSUFFICIENT.equals(assistant.content())
                && !ChatService.REFUSED.equals(assistant.content())
                && !InputGuard.injectionIndicator(user.content());
    }
}
