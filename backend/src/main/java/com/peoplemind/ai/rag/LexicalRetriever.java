package com.peoplemind.ai.rag;

import com.peoplemind.ai.rag.AuthorizedCorpus.AuthorizedVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Java BM25 lexical retriever. The corpus is the PostgreSQL chunk text of the
 * authorised active versions of the current user; it is loaded and tokenised per request, so DF / average length
 * statistics come only from what this user may read in this tenant. Also used as the secure BM25-only mode when
 * Qdrant is unavailable. See docs/known-limitations.md for the corpus-size limits of this design.
 */
@Component
public class LexicalRetriever {

    private final JdbcClient jdbc;

    public LexicalRetriever(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Hit(UUID chunkId, UUID versionId, double score) {
    }

    public List<Hit> search(UUID tenantId, Map<UUID, AuthorizedVersion> authorized, String query, int topK) {
        List<String> q = LexicalTokenizer.tokenize(query);
        if (authorized.isEmpty() || q.isEmpty()) {
            return List.of();
        }
        record Row(UUID chunkId, UUID versionId, String section, String text) {
        }
        List<Row> rows = jdbc.sql("""
                SELECT c.id, c.document_version_id, c.section_path, c.text
                  FROM document_chunks c
                 WHERE c.tenant_id = :t AND c.document_version_id IN (:versions)
                """).param("t", tenantId).param("versions", List.copyOf(authorized.keySet()))
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4)))
                .list();
        List<Bm25.Doc> docs = new ArrayList<>(rows.size());
        Map<UUID, UUID> versionOf = new java.util.HashMap<>();
        for (Row r : rows) {
            AuthorizedVersion v = authorized.get(r.versionId());
            if (v == null) {
                continue;
            }
            docs.add(new Bm25.Doc(r.chunkId(), LexicalTokenizer.tokenize(indexText(v.title(), r.section(), r.text()))));
            versionOf.put(r.chunkId(), r.versionId());
        }
        List<Hit> out = new ArrayList<>();
        for (Bm25.Scored s : Bm25.rank(q, docs, topK)) {
            out.add(new Hit(s.id(), versionOf.get(s.id()), s.score()));
        }
        return out;
    }

    /** Indexed text: document title, section path and chunk text. */
    static String indexText(String title, String section, String text) {
        return (title == null ? "" : title + "\n") + (section == null ? "" : section + "\n") + text;
    }
}
