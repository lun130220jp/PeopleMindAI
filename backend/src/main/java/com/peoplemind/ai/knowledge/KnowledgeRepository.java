package com.peoplemind.ai.knowledge;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for knowledge bases, documents and versions. Every statement is scoped by tenant_id. */
@Repository
public class KnowledgeRepository {

    private final JdbcClient jdbc;

    public KnowledgeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record KbRow(UUID id, UUID tenantId, String name, String description, UUID ownerId, String visibility,
            String classification, OffsetDateTime createdAt) {
    }

    public record DocRow(UUID id, UUID tenantId, UUID knowledgeBaseId, UUID ownerId, String title, String aclMode,
            UUID activeVersionId, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            boolean deleted) {
    }

    public record VersionRow(UUID id, UUID tenantId, UUID documentId, UUID knowledgeBaseId, int versionNumber,
            String storageKey, String originalFilename, String sha256, String mimeType, long sizeBytes,
            String classification, String language, String status, String errorCode, Integer pageCount,
            Integer charCount, Integer chunkCount, String embeddingModel, OffsetDateTime indexedAt, UUID createdBy,
            OffsetDateTime createdAt) {
    }

    private static KbRow kb(ResultSet rs, int n) throws SQLException {
        return new KbRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getString("name"),
                rs.getString("description"), rs.getObject("owner_id", UUID.class), rs.getString("visibility"),
                rs.getString("classification"), rs.getObject("created_at", OffsetDateTime.class));
    }

    static DocRow doc(ResultSet rs, int n) throws SQLException {
        return new DocRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getObject("knowledge_base_id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getString("title"), rs.getString("acl_mode"), rs.getObject("active_version_id", UUID.class),
                rs.getString("status"), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("deleted_at") != null || "DELETED".equals(rs.getString("status")));
    }

    static VersionRow version(ResultSet rs, int n) throws SQLException {
        return new VersionRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getObject("document_id", UUID.class), rs.getObject("knowledge_base_id", UUID.class),
                rs.getInt("version_number"), rs.getString("storage_key"), rs.getString("original_filename"),
                rs.getString("sha256"), rs.getString("mime_type"), rs.getLong("size_bytes"),
                rs.getString("classification"), rs.getString("language"), rs.getString("status"),
                rs.getString("error_code"), (Integer) rs.getObject("page_count"), (Integer) rs.getObject("char_count"),
                (Integer) rs.getObject("chunk_count"), rs.getString("embedding_model"),
                rs.getObject("indexed_at", OffsetDateTime.class), rs.getObject("created_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    public List<KbRow> knowledgeBases(UUID tenantId) {
        return jdbc.sql("SELECT * FROM knowledge_bases WHERE tenant_id = :t ORDER BY lower(name)")
                .param("t", tenantId).query(KnowledgeRepository::kb).list();
    }

    public Optional<KbRow> knowledgeBase(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT * FROM knowledge_bases WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", id).query(KnowledgeRepository::kb).optional();
    }

    public boolean knowledgeBaseNameExists(UUID tenantId, String name) {
        return jdbc.sql("SELECT count(*) FROM knowledge_bases WHERE tenant_id = :t AND lower(name) = lower(:n)")
                .param("t", tenantId).param("n", name).query(Long.class).single() > 0;
    }

    public void insertKnowledgeBase(UUID id, UUID tenantId, String name, String description, UUID ownerId,
            String visibility, String classification) {
        jdbc.sql("""
                INSERT INTO knowledge_bases (id, tenant_id, name, description, owner_id, visibility, classification)
                VALUES (:id, :t, :name, :description, :owner, :visibility, :classification)
                """).param("id", id).param("t", tenantId).param("name", name).param("description", description)
                .param("owner", ownerId).param("visibility", visibility).param("classification", classification)
                .update();
    }

    public List<DocRow> documentsOfKb(UUID tenantId, UUID kbId) {
        return jdbc.sql("""
                SELECT * FROM documents WHERE tenant_id = :t AND knowledge_base_id = :kb
                   AND deleted_at IS NULL AND status <> 'DELETED' ORDER BY lower(title), id
                """).param("t", tenantId).param("kb", kbId).query(KnowledgeRepository::doc).list();
    }

    public Optional<DocRow> document(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT * FROM documents WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", id).query(KnowledgeRepository::doc).optional();
    }

    public Optional<DocRow> lockDocument(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT * FROM documents WHERE tenant_id = :t AND id = :id FOR UPDATE")
                .param("t", tenantId).param("id", id).query(KnowledgeRepository::doc).optional();
    }

    public void insertDocument(UUID id, UUID tenantId, UUID kbId, UUID ownerId, String title, String aclMode) {
        jdbc.sql("""
                INSERT INTO documents (id, tenant_id, knowledge_base_id, owner_id, title, acl_mode, status)
                VALUES (:id, :t, :kb, :owner, :title, :acl, 'QUEUED')
                """).param("id", id).param("t", tenantId).param("kb", kbId).param("owner", ownerId)
                .param("title", title).param("acl", aclMode).update();
    }

    public List<VersionRow> versions(UUID tenantId, UUID documentId) {
        return jdbc.sql("SELECT * FROM document_versions WHERE tenant_id = :t AND document_id = :d ORDER BY version_number DESC")
                .param("t", tenantId).param("d", documentId).query(KnowledgeRepository::version).list();
    }

    public Optional<VersionRow> version(UUID tenantId, UUID versionId) {
        return jdbc.sql("SELECT * FROM document_versions WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", versionId).query(KnowledgeRepository::version).optional();
    }

    public int nextVersionNumber(UUID tenantId, UUID documentId) {
        return jdbc.sql("SELECT coalesce(max(version_number), 0) + 1 FROM document_versions WHERE tenant_id = :t AND document_id = :d")
                .param("t", tenantId).param("d", documentId).query(Integer.class).single();
    }

    /**
     * Serialises uploads per knowledge base for the SHA-256 duplicate check (transaction-scoped advisory lock).
     */
    public void lockKnowledgeBaseUploads(UUID tenantId, UUID kbId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 7))")
                .param("k", "kb-upload:" + tenantId + ":" + kbId).query((rs, n) -> 1).single();
    }

    /** Same content already present in the knowledge base (any live version of a non-deleted document). */
    public boolean duplicateContent(UUID tenantId, UUID kbId, String sha256) {
        return jdbc.sql("""
                SELECT count(*) FROM document_versions v JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                 WHERE v.tenant_id = :t AND v.knowledge_base_id = :kb AND v.sha256 = :sha
                   AND d.deleted_at IS NULL AND d.status <> 'DELETED'
                   AND v.status IN ('UPLOADED', 'QUEUED', 'PROCESSING', 'READY')
                """).param("t", tenantId).param("kb", kbId).param("sha", sha256).query(Long.class).single() > 0;
    }

    public void insertVersion(UUID id, UUID tenantId, UUID documentId, UUID kbId, int number, String storageKey,
            String filename, String sha256, String mimeType, long size, String classification, UUID createdBy) {
        jdbc.sql("""
                INSERT INTO document_versions (id, tenant_id, document_id, knowledge_base_id, version_number, storage_key,
                                               original_filename, sha256, mime_type, size_bytes, classification, status,
                                               created_by)
                VALUES (:id, :t, :d, :kb, :n, :key, :name, :sha, :mime, :size, :cls, 'QUEUED', :by)
                """).param("id", id).param("t", tenantId).param("d", documentId).param("kb", kbId).param("n", number)
                .param("key", storageKey).param("name", filename).param("sha", sha256).param("mime", mimeType)
                .param("size", size).param("cls", classification).param("by", createdBy).update();
    }

    public void touchDocument(UUID tenantId, UUID documentId) {
        jdbc.sql("UPDATE documents SET updated_at = now(), version = version + 1 WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", documentId).update();
    }

    public void markDeleted(UUID tenantId, UUID documentId) {
        jdbc.sql("""
                UPDATE documents SET status = 'DELETED', deleted_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND deleted_at IS NULL
                """).param("t", tenantId).param("id", documentId).update();
    }

    public void bumpPermissionVersion(UUID tenantId) {
        jdbc.sql("UPDATE tenants SET permission_version = permission_version + 1, updated_at = now() WHERE id = :t")
                .param("t", tenantId).update();
    }

    public record GrantRow(UUID id, String principalType, UUID principalId, String permission) {
    }

    public List<GrantRow> grants(UUID tenantId, String resourceType, UUID resourceId) {
        return jdbc.sql("""
                SELECT id, principal_type, principal_id, permission FROM access_grants
                 WHERE tenant_id = :t AND resource_type = :rt AND resource_id = :r ORDER BY created_at, id
                """).param("t", tenantId).param("rt", resourceType).param("r", resourceId)
                .query((rs, n) -> new GrantRow(rs.getObject("id", UUID.class), rs.getString("principal_type"),
                        rs.getObject("principal_id", UUID.class), rs.getString("permission"))).list();
    }

    public boolean principalExists(UUID tenantId, String type, UUID principalId) {
        String table = switch (type) {
            case "USER" -> "users";
            case "ROLE" -> "roles";
            case "GROUP" -> "groups";
            default -> throw new IllegalArgumentException("principal type");
        };
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", principalId).query(Long.class).single() > 0;
    }

    public boolean grantExists(UUID tenantId, String resourceType, UUID resourceId, String principalType,
            UUID principalId, String permission) {
        return jdbc.sql("""
                SELECT count(*) FROM access_grants WHERE tenant_id = :t AND resource_type = :rt AND resource_id = :r
                   AND principal_type = :pt AND principal_id = :p AND permission = :perm
                """).param("t", tenantId).param("rt", resourceType).param("r", resourceId).param("pt", principalType)
                .param("p", principalId).param("perm", permission).query(Long.class).single() > 0;
    }

    public void insertGrant(UUID id, UUID tenantId, String resourceType, UUID resourceId, String principalType,
            UUID principalId, String permission, UUID createdBy) {
        jdbc.sql("""
                INSERT INTO access_grants (id, tenant_id, resource_type, resource_id, principal_type, principal_id,
                                           permission, created_by)
                VALUES (:id, :t, :rt, :r, :pt, :p, :perm, :by)
                """).param("id", id).param("t", tenantId).param("rt", resourceType).param("r", resourceId)
                .param("pt", principalType).param("p", principalId).param("perm", permission).param("by", createdBy)
                .update();
    }

    public int deleteGrant(UUID tenantId, String resourceType, UUID resourceId, UUID grantId) {
        return jdbc.sql("""
                DELETE FROM access_grants WHERE tenant_id = :t AND resource_type = :rt AND resource_id = :r AND id = :id
                """).param("t", tenantId).param("rt", resourceType).param("r", resourceId).param("id", grantId)
                .update();
    }

    public record ChunkRow(UUID id, UUID versionId, int chunkIndex, String text, Integer pageNumber,
            String sectionPath, String language, int tokenCount) {
    }

    public Optional<ChunkRow> chunk(UUID tenantId, UUID versionId, int chunkIndex) {
        return jdbc.sql("""
                SELECT id, document_version_id, chunk_index, text, page_number, section_path, language, token_count
                  FROM document_chunks WHERE tenant_id = :t AND document_version_id = :v AND chunk_index = :i
                """).param("t", tenantId).param("v", versionId).param("i", chunkIndex)
                .query((rs, n) -> new ChunkRow(rs.getObject("id", UUID.class),
                        rs.getObject("document_version_id", UUID.class), rs.getInt("chunk_index"), rs.getString("text"),
                        (Integer) rs.getObject("page_number"), rs.getString("section_path"), rs.getString("language"),
                        rs.getInt("token_count"))).optional();
    }
}
