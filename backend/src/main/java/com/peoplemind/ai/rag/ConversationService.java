package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import com.peoplemind.ai.permission.PermissionService;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Conversation memory: conversations belong to exactly one user of one tenant and expire after
 * the retention period. Assistant answers keep only source references (document, version, chunk), never copies of
 * source text, and are hidden from the history as soon as a referenced source is no longer readable or no longer
 * the active version.
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Duration RETENTION = Duration.ofDays(30);
    static final String HIDDEN_TEXT = "此回答引用的資料已更新或你已不再有權限查看，因此不再顯示。";

    private final JdbcClient jdbc;
    private final PermissionService permissions;

    public ConversationService(JdbcClient jdbc, PermissionService permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    public record ConversationView(UUID id, String title, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            OffsetDateTime expiresAt) {
    }

    /** Stored citation: identifiers and version metadata only, never source text (contract: citation). */
    public record SourceRef(String sourceId, UUID documentId, UUID documentVersionId, int versionNumber, int chunkIndex,
            UUID chunkId, String title, String sectionPath, Integer pageNumber) {
    }

    /**
     * Provenance of a source that reached an answer prompt only through conversation memory (V010). The answer is
     * hidden as soon as one of them is no longer readable or no longer the active version.
     */
    public record ContextRef(UUID documentId, UUID documentVersionId) {
    }

    public record MessageView(UUID id, String role, String content, boolean hidden, List<SourceRef> citations,
            OffsetDateTime createdAt) {
    }

    @Transactional
    public ConversationView create(CurrentUser user, String title) {
        String t = title == null ? "" : title.strip();
        if (t.isEmpty()) {
            t = "New conversation";
        }
        if (t.codePointCount(0, t.length()) > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "The title is too long",
                    List.of(new ApiException.Violation("title", "MAX_LENGTH")));
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID id = jdbc.sql("""
                INSERT INTO conversations (tenant_id, user_id, title, permission_version, expires_at)
                VALUES (:t, :u, :title, (SELECT permission_version FROM tenants WHERE id = :t), :exp)
                RETURNING id
                """).param("t", user.tenantId()).param("u", user.userId()).param("title", t)
                .param("exp", now.plus(RETENTION)).query(UUID.class).single();
        return require(user, id);
    }

    public PageResponse<ConversationView> list(CurrentUser user, Integer page, Integer size) {
        int p = PageResponse.clampPage(page);
        int s = PageResponse.clampSize(size);
        long total = jdbc.sql("""
                SELECT count(*) FROM conversations WHERE tenant_id = :t AND user_id = :u AND expires_at > now()
                """).param("t", user.tenantId()).param("u", user.userId()).query(Long.class).single();
        List<ConversationView> items = jdbc.sql("""
                SELECT id, title, created_at, updated_at, expires_at FROM conversations
                 WHERE tenant_id = :t AND user_id = :u AND expires_at > now()
                 ORDER BY updated_at DESC, id LIMIT :l OFFSET :o
                """).param("t", user.tenantId()).param("u", user.userId()).param("l", s).param("o", (long) p * s)
                .query((rs, n) -> new ConversationView(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getObject(4, OffsetDateTime.class),
                        rs.getObject(5, OffsetDateTime.class)))
                .list();
        return new PageResponse<>(items, p, s, total);
    }

    /** Own, unexpired conversation; anything else (other user, other tenant, expired) is a 404. */
    public ConversationView require(CurrentUser user, UUID id) {
        return jdbc.sql("""
                SELECT id, title, created_at, updated_at, expires_at FROM conversations
                 WHERE tenant_id = :t AND user_id = :u AND id = :id AND expires_at > now()
                """).param("t", user.tenantId()).param("u", user.userId()).param("id", id)
                .query((rs, n) -> new ConversationView(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getObject(4, OffsetDateTime.class),
                        rs.getObject(5, OffsetDateTime.class)))
                .optional().orElseThrow(ApiException::notFound);
    }

    public List<MessageView> messages(CurrentUser user, UUID conversationId) {
        List<MessageView> out = new ArrayList<>();
        for (StoredMessage m : load(user, conversationId)) {
            out.add(m.hidden() ? new MessageView(m.id(), m.role(), HIDDEN_TEXT, true, List.of(), m.createdAt())
                    : new MessageView(m.id(), m.role(), m.content(), false, m.citations(), m.createdAt()));
        }
        return out;
    }

    /**
     * Stored message with its re-validated visibility. {@code hidden} is computed per call from the current
     * permissions and active versions: a message is hidden as soon as one cited source, or one source it saw
     * through memory ({@link ContextRef}), is no longer readable by this user or no longer the active version.
     * Hidden messages never reach the UI or the model.
     */
    record StoredMessage(UUID id, String role, String content, Classification classification, boolean hidden,
            List<SourceRef> citations, List<ContextRef> contextRefs, OffsetDateTime createdAt) {
    }

    List<StoredMessage> load(CurrentUser user, UUID conversationId) {
        require(user, conversationId);
        record Row(UUID id, String role, String content, String refs, OffsetDateTime created, String cls,
                String context) {
        }
        List<Row> rows = jdbc.sql("""
                SELECT m.id, m.role, m.content, m.source_refs_json::text, m.created_at, m.classification,
                       m.context_refs_json::text
                  FROM messages m
                  JOIN conversations c ON c.tenant_id = m.tenant_id AND c.id = m.conversation_id
                 WHERE m.tenant_id = :t AND m.conversation_id = :c AND c.user_id = :u AND m.expires_at > now()
                 ORDER BY m.created_at, m.id
                """).param("t", user.tenantId()).param("c", conversationId).param("u", user.userId())
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getObject(5, OffsetDateTime.class), rs.getString(6), rs.getString(7)))
                .list();
        Map<UUID, List<SourceRef>> refs = new HashMap<>();
        Map<UUID, List<ContextRef>> contexts = new HashMap<>();
        Set<UUID> docIds = new HashSet<>();
        for (Row r : rows) {
            List<SourceRef> list = parse(r.refs());
            List<ContextRef> ctx = parseContext(r.context());
            refs.put(r.id(), list);
            contexts.put(r.id(), ctx);
            list.forEach(s -> docIds.add(s.documentId()));
            ctx.forEach(s -> docIds.add(s.documentId()));
        }
        Set<UUID> readable = permissions.readableDocuments(user, docIds);
        Map<UUID, UUID> active = activeVersions(user.tenantId(), docIds);
        List<StoredMessage> out = new ArrayList<>();
        for (Row r : rows) {
            List<SourceRef> list = refs.get(r.id());
            List<ContextRef> ctx = contexts.get(r.id());
            boolean visible = list.stream().allMatch(s -> readable.contains(s.documentId())
                    && s.documentVersionId().equals(active.get(s.documentId())))
                    && ctx.stream().allMatch(s -> readable.contains(s.documentId())
                    && s.documentVersionId().equals(active.get(s.documentId())));
            Classification c;
            try {
                c = r.cls() == null ? Classification.INTERNAL : Classification.valueOf(r.cls());
            } catch (IllegalArgumentException e) {
                c = Classification.RESTRICTED;   // unknown label: most restrictive (fail closed)
            }
            out.add(new StoredMessage(r.id(), r.role(), r.content(), c, !visible, list, ctx, r.created()));
        }
        return out;
    }

    private Map<UUID, UUID> activeVersions(UUID tenantId, Set<UUID> docIds) {
        Map<UUID, UUID> out = new HashMap<>();
        if (docIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                SELECT id, active_version_id FROM documents
                 WHERE tenant_id = :t AND id IN (:ids) AND status = 'READY' AND deleted_at IS NULL
                   AND active_version_id IS NOT NULL
                """).param("t", tenantId).param("ids", List.copyOf(docIds))
                .query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .list().forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    @Transactional
    public UUID append(CurrentUser user, UUID conversationId, String role, String content, Classification c,
            List<SourceRef> sources) {
        return append(user, conversationId, role, content, c, sources, List.of());
    }

    @Transactional
    public UUID append(CurrentUser user, UUID conversationId, String role, String content, Classification c,
            List<SourceRef> sources, List<ContextRef> context) {
        UUID id = jdbc.sql("""
                INSERT INTO messages (tenant_id, conversation_id, role, content, classification, source_refs_json,
                                      context_refs_json, expires_at, created_at)
                SELECT :t, c.id, :r, :content, :cls, CAST(:refs AS jsonb), CAST(:ctx AS jsonb), c.expires_at,
                       clock_timestamp()
                  FROM conversations c
                 WHERE c.tenant_id = :t AND c.id = :c AND c.user_id = :u
                RETURNING id
                """).param("t", user.tenantId()).param("c", conversationId).param("u", user.userId())
                .param("r", role).param("content", content).param("cls", c.name())
                .param("refs", JSON.writeValueAsString(sources)).param("ctx", JSON.writeValueAsString(context))
                .query(UUID.class).optional()
                .orElseThrow(ApiException::notFound);
        // now() is fixed at transaction start; HR dispatch appends both turns in one transaction.
        jdbc.sql("UPDATE conversations SET updated_at = clock_timestamp() WHERE tenant_id = :t AND id = :c")
                .param("t", user.tenantId()).param("c", conversationId).update();
        return id;
    }

    /** Only a server-validated balance answer may carry this minimal follow-up context. */
    @Transactional
    public UUID appendBalance(CurrentUser user, UUID conversationId, String content, int year) {
        UUID id = append(user, conversationId, "ASSISTANT", content, Classification.CONFIDENTIAL, List.of());
        jdbc.sql("UPDATE messages SET balance_year = :y WHERE tenant_id = :t AND id = :id")
                .param("y", year).param("t", user.tenantId()).param("id", id).update();
        return id;
    }

    /** A non-balance assistant response clears the context; never infer a year from model-written text. */
    public java.util.Optional<Integer> lastBalanceYear(CurrentUser user, UUID conversationId) {
        require(user, conversationId);
        return jdbc.sql("""
                SELECT m.balance_year FROM messages m
                  JOIN conversations c ON c.tenant_id = m.tenant_id AND c.id = m.conversation_id
                 WHERE m.tenant_id = :t AND m.conversation_id = :c AND c.user_id = :u
                   AND m.role = 'ASSISTANT' AND m.expires_at > now() AND c.expires_at > now()
                 ORDER BY m.created_at DESC, m.id DESC LIMIT 1
                """).param("t", user.tenantId()).param("c", conversationId).param("u", user.userId())
                .query(Integer.class).optional();
    }

    private static List<SourceRef> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return JSON.readValue(json, new TypeReference<List<SourceRef>>() { });
    }

    private static List<ContextRef> parseContext(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return JSON.readValue(json, new TypeReference<List<ContextRef>>() { });
    }

    /** Retention purge: expired messages first, then expired conversations. */
    @Scheduled(fixedDelayString = "${peoplemind.conversation.purge-ms:3600000}", initialDelay = 60_000)
    public void purgeExpired() {
        int m = jdbc.sql("DELETE FROM messages WHERE expires_at <= now()").update();
        int c = jdbc.sql("DELETE FROM conversations WHERE expires_at <= now()").update();
        if (m + c > 0) {
            log.info("Purged {} expired messages and {} expired conversations", m, c);
        }
    }
}
