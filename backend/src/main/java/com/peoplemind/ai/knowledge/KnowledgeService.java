package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import com.peoplemind.ai.knowledge.KnowledgeRepository.DocRow;
import com.peoplemind.ai.knowledge.KnowledgeRepository.KbRow;
import com.peoplemind.ai.knowledge.KnowledgeRepository.VersionRow;
import com.peoplemind.ai.permission.AccessEvaluator.Permission;
import com.peoplemind.ai.permission.PermissionService;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Knowledge bases, documents, versions and document grants. Every read and write is
 * authorised through {@link PermissionService} (404 for unreadable, 403 for insufficient permission). Uploads
 * validate the bytes, write the file first and then create the metadata and the ingestion job in one transaction;
 * if the transaction fails the file is removed again.
 */
@Service
public class KnowledgeService {

    private final KnowledgeRepository repo;
    private final PermissionService permissions;
    private final UploadValidator validator;
    private final FileStorage storage;
    private final IngestionJobs jobs;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public KnowledgeService(KnowledgeRepository repo, PermissionService permissions, UploadValidator validator,
            FileStorage storage, IngestionJobs jobs, AuditService audit, PlatformTransactionManager txManager) {
        this.repo = repo;
        this.permissions = permissions;
        this.validator = validator;
        this.storage = storage;
        this.jobs = jobs;
        this.audit = audit;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------ views

    public record KnowledgeBaseView(UUID id, String name, String description, String visibility,
            String classification, String permission, OffsetDateTime createdAt) {
    }

    public record DocumentSummary(UUID id, UUID knowledgeBaseId, String title, String status, String aclMode,
            String classification, Integer activeVersionNumber, String permission, OffsetDateTime updatedAt) {
    }

    public record VersionView(UUID id, int versionNumber, String status, String errorCode, String originalFilename,
            String mimeType, long sizeBytes, String classification, String language, Integer pageCount,
            Integer chunkCount, boolean active, OffsetDateTime createdAt, OffsetDateTime indexedAt) {
    }

    public record DocumentView(UUID id, UUID knowledgeBaseId, String title, String status, String aclMode,
            UUID activeVersionId, String permission, List<VersionView> versions, OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    public record UploadResult(UUID documentId, UUID versionId, UUID jobId, String status) {
    }

    public record Download(byte[] content, String filename, String mimeType) {
    }

    public record GrantView(UUID id, String principalType, UUID principalId, String permission) {
    }

    public record ChunkSource(UUID documentId, String documentTitle, UUID versionId, int versionNumber,
            int chunkIndex, Integer pageNumber, String sectionPath, String language, String text) {
    }

    // ------------------------------------------------------------------ knowledge bases

    public PageResponse<KnowledgeBaseView> listKnowledgeBases(CurrentUser user, int page, int size) {
        List<KnowledgeBaseView> visible = new ArrayList<>();
        for (KbRow kb : repo.knowledgeBases(user.tenantId())) {
            permissions.knowledgeBasePermission(user, kb.id()).ifPresent(p -> visible.add(view(kb, p)));
        }
        return page(visible, page, size);
    }

    public UUID createKnowledgeBase(CurrentUser user, String name, String description, String visibility,
            String classification) {
        if (!user.hasAny(RoleCode.HR, RoleCode.HR_MANAGER)) {
            throw ApiException.forbidden();
        }
        String vis = enumValue(visibility, List.of("TENANT", "RESTRICTED"), "visibility");
        String cls = classification(classification);
        String trimmed = name.strip();
        return tx.execute(s -> {
            if (repo.knowledgeBaseNameExists(user.tenantId(), trimmed)) {
                throw new ApiException(HttpStatus.CONFLICT, "KNOWLEDGE_BASE_EXISTS", "A knowledge base with this name exists");
            }
            UUID id = UUID.randomUUID();
            repo.insertKnowledgeBase(id, user.tenantId(), trimmed, description, user.userId(), vis, cls);
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "KNOWLEDGE_BASE_CREATED", "KNOWLEDGE_BASE", id,
                    "SUCCESS", null, Map.of("visibility", vis, "classification", cls)));
            return id;
        });
    }

    public PageResponse<DocumentSummary> listDocuments(CurrentUser user, UUID kbId, int page, int size) {
        permissions.requireKnowledgeBase(user, kbId, Permission.READ);
        List<DocumentSummary> visible = new ArrayList<>();
        for (DocRow d : repo.documentsOfKb(user.tenantId(), kbId)) {
            Optional<Permission> p = permissions.documentPermission(user, d.id());
            if (p.isEmpty()) {
                continue;   // restricted documents are not even listed
            }
            List<VersionRow> versions = repo.versions(user.tenantId(), d.id());
            VersionRow shown = versions.stream().filter(v -> v.id().equals(d.activeVersionId())).findFirst()
                    .orElse(versions.isEmpty() ? null : versions.getFirst());
            visible.add(new DocumentSummary(d.id(), d.knowledgeBaseId(), d.title(), d.status(), d.aclMode(),
                    shown == null ? null : shown.classification(),
                    d.activeVersionId() == null || shown == null ? null : shown.versionNumber(), p.get().name(),
                    d.updatedAt()));
        }
        return page(visible, page, size);
    }

    // ------------------------------------------------------------------ upload

    public UploadResult upload(CurrentUser user, UUID kbId, String aclMode, String title, String classification,
            String filename, byte[] content) {
        requireWithAudit(user, "DOCUMENT_UPLOAD", "KNOWLEDGE_BASE", kbId,
                () -> permissions.requireKnowledgeBase(user, kbId, Permission.WRITE));
        KbRow kb = repo.knowledgeBase(user.tenantId(), kbId).orElseThrow(ApiException::notFound);
        String acl = aclMode == null || aclMode.isBlank() ? "INHERIT"
                : enumValue(aclMode, List.of("INHERIT", "RESTRICTED"), "aclMode");
        String cls = versionClassification(kb, classification);
        UploadValidator.ValidatedFile file = validator.validate(filename, content);
        String docTitle = title == null || title.isBlank() ? defaultTitle(file.safeFilename()) : title.strip();
        if (docTitle.length() > 200) {
            throw ApiException.badRequest("TITLE_TOO_LONG", "The title is too long");
        }
        String key = storage.store(user.tenantId(), content);
        try {
            return tx.execute(s -> {
                repo.lockKnowledgeBaseUploads(user.tenantId(), kbId);
                if (repo.duplicateContent(user.tenantId(), kbId, file.sha256())) {
                    throw duplicate();
                }
                UUID docId = UUID.randomUUID();
                UUID versionId = UUID.randomUUID();
                repo.insertDocument(docId, user.tenantId(), kbId, user.userId(), docTitle, acl);
                repo.insertVersion(versionId, user.tenantId(), docId, kbId, 1, key, file.safeFilename(), file.sha256(),
                        file.type().mimeType(), file.size(), cls, user.userId());
                UUID jobId = jobs.enqueue(user.tenantId(), user.userId(), docId, versionId);
                audit.record(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_UPLOADED", "DOCUMENT", docId,
                        "SUCCESS", null, Map.of("versionId", versionId.toString(), "jobId", jobId.toString(),
                                "type", file.type().name(), "sizeBytes", file.size(), "classification", cls)));
                return new UploadResult(docId, versionId, jobId, "QUEUED");
            });
        } catch (RuntimeException e) {
            storage.delete(key);
            throw e;
        }
    }

    public UploadResult uploadVersion(CurrentUser user, UUID documentId, String classification, String filename,
            byte[] content) {
        requireWithAudit(user, "DOCUMENT_VERSION_UPLOAD", "DOCUMENT", documentId,
                () -> permissions.requireDocument(user, documentId, Permission.WRITE));
        DocRow doc = repo.document(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
        KbRow kb = repo.knowledgeBase(user.tenantId(), doc.knowledgeBaseId()).orElseThrow(ApiException::notFound);
        String cls = versionClassification(kb, classification);
        UploadValidator.ValidatedFile file = validator.validate(filename, content);
        String key = storage.store(user.tenantId(), content);
        try {
            return tx.execute(s -> {
                repo.lockKnowledgeBaseUploads(user.tenantId(), kb.id());
                DocRow locked = repo.lockDocument(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
                if (locked.deleted()) {
                    throw ApiException.notFound();
                }
                if (repo.duplicateContent(user.tenantId(), kb.id(), file.sha256())) {
                    throw duplicate();
                }
                UUID versionId = UUID.randomUUID();
                int number = repo.nextVersionNumber(user.tenantId(), documentId);
                repo.insertVersion(versionId, user.tenantId(), documentId, kb.id(), number, key, file.safeFilename(),
                        file.sha256(), file.type().mimeType(), file.size(), cls, user.userId());
                repo.touchDocument(user.tenantId(), documentId);
                UUID jobId = jobs.enqueue(user.tenantId(), user.userId(), documentId, versionId);
                audit.record(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_VERSION_UPLOADED", "DOCUMENT",
                        documentId, "SUCCESS", null, Map.of("versionId", versionId.toString(), "versionNumber", number,
                                "jobId", jobId.toString(), "classification", cls)));
                return new UploadResult(documentId, versionId, jobId, "QUEUED");
            });
        } catch (RuntimeException e) {
            storage.delete(key);
            throw e;
        }
    }

    // ------------------------------------------------------------------ read

    public DocumentView document(CurrentUser user, UUID documentId) {
        Permission p = permissions.documentPermission(user, documentId).orElseThrow(ApiException::notFound);
        DocRow d = repo.document(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
        List<VersionView> versions = repo.versions(user.tenantId(), documentId).stream()
                .map(v -> new VersionView(v.id(), v.versionNumber(), v.status(), v.errorCode(), v.originalFilename(),
                        v.mimeType(), v.sizeBytes(), v.classification(), v.language(), v.pageCount(), v.chunkCount(),
                        v.id().equals(d.activeVersionId()), v.createdAt(), v.indexedAt()))
                .toList();
        return new DocumentView(d.id(), d.knowledgeBaseId(), d.title(), d.status(), d.aclMode(), d.activeVersionId(),
                p.name(), versions, d.createdAt(), d.updatedAt());
    }

    public Download download(CurrentUser user, UUID documentId) {
        requireWithAudit(user, "DOCUMENT_DOWNLOAD", "DOCUMENT", documentId,
                () -> permissions.requireDocument(user, documentId, Permission.READ));
        DocRow d = repo.document(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
        if (d.activeVersionId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "DOCUMENT_NOT_READY", "The document has no active version yet");
        }
        VersionRow v = repo.version(user.tenantId(), d.activeVersionId()).orElseThrow(ApiException::notFound);
        byte[] bytes = storage.read(user.tenantId(), v.storageKey());
        audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_DOWNLOADED", "DOCUMENT",
                documentId, "SUCCESS", null, Map.of("versionId", v.id().toString())));
        return new Download(bytes, v.originalFilename(), v.mimeType());
    }

    /** Citation source: only chunks of the authorised active version. */
    public ChunkSource chunkSource(CurrentUser user, UUID documentId, UUID versionId, int chunkIndex) {
        permissions.requireDocument(user, documentId, Permission.READ);
        DocRow d = repo.document(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
        if (!versionId.equals(d.activeVersionId()) || !"READY".equals(d.status())) {
            throw sourceUnavailable();
        }
        VersionRow v = repo.version(user.tenantId(), versionId).filter(x -> x.documentId().equals(documentId))
                .orElseThrow(KnowledgeService::sourceUnavailable);
        KnowledgeRepository.ChunkRow c = repo.chunk(user.tenantId(), versionId, chunkIndex)
                .orElseThrow(KnowledgeService::sourceUnavailable);
        return new ChunkSource(documentId, d.title(), versionId, v.versionNumber(), c.chunkIndex(), c.pageNumber(),
                c.sectionPath(), c.language(), c.text());
    }

    // ------------------------------------------------------------------ delete and grants

    public void delete(CurrentUser user, UUID documentId) {
        requireWithAudit(user, "DOCUMENT_DELETE", "DOCUMENT", documentId,
                () -> permissions.requireDocument(user, documentId, Permission.MANAGE));
        tx.executeWithoutResult(s -> {
            DocRow d = repo.lockDocument(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
            if (d.deleted()) {
                throw ApiException.notFound();
            }
            repo.markDeleted(user.tenantId(), documentId);
            // cached prompt context / conversation history is re-evaluated against the new state
            repo.bumpPermissionVersion(user.tenantId());
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_DELETED", "DOCUMENT", documentId,
                    "SUCCESS", null, Map.of()));
        });
    }

    public List<GrantView> grants(CurrentUser user, UUID documentId) {
        permissions.requireDocument(user, documentId, Permission.MANAGE);
        return repo.grants(user.tenantId(), "DOCUMENT", documentId).stream()
                .map(g -> new GrantView(g.id(), g.principalType(), g.principalId(), g.permission())).toList();
    }

    public UUID addGrant(CurrentUser user, UUID documentId, String principalType, UUID principalId, String permission) {
        requireWithAudit(user, "DOCUMENT_GRANT_ADD", "DOCUMENT", documentId,
                () -> permissions.requireDocument(user, documentId, Permission.MANAGE));
        String type = enumValue(principalType, List.of("USER", "ROLE", "GROUP"), "principalType");
        String perm = enumValue(permission, List.of("READ", "WRITE", "MANAGE"), "permission");
        return tx.execute(s -> {
            repo.lockDocument(user.tenantId(), documentId).filter(d -> !d.deleted()).orElseThrow(ApiException::notFound);
            // a principal of another tenant is indistinguishable from a non-existent one
            if (principalId == null || !repo.principalExists(user.tenantId(), type, principalId)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_PRINCIPAL", "The principal does not exist");
            }
            if (repo.grantExists(user.tenantId(), "DOCUMENT", documentId, type, principalId, perm)) {
                throw new ApiException(HttpStatus.CONFLICT, "GRANT_EXISTS", "The grant already exists");
            }
            UUID id = UUID.randomUUID();
            repo.insertGrant(id, user.tenantId(), "DOCUMENT", documentId, type, principalId, perm, user.userId());
            repo.bumpPermissionVersion(user.tenantId());
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_GRANT_ADDED", "DOCUMENT", documentId,
                    "SUCCESS", null, Map.of("grantId", id.toString(), "principalType", type,
                            "principalId", principalId.toString(), "permission", perm)));
            return id;
        });
    }

    public void revokeGrant(CurrentUser user, UUID documentId, UUID grantId) {
        requireWithAudit(user, "DOCUMENT_GRANT_REVOKE", "DOCUMENT", documentId,
                () -> permissions.requireDocument(user, documentId, Permission.MANAGE));
        tx.executeWithoutResult(s -> {
            repo.lockDocument(user.tenantId(), documentId).orElseThrow(ApiException::notFound);
            if (repo.deleteGrant(user.tenantId(), "DOCUMENT", documentId, grantId) == 0) {
                throw ApiException.notFound();
            }
            repo.bumpPermissionVersion(user.tenantId());
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "DOCUMENT_GRANT_REVOKED", "DOCUMENT",
                    documentId, "SUCCESS", null, Map.of("grantId", grantId.toString())));
        });
    }

    // ------------------------------------------------------------------ helpers

    private void requireWithAudit(CurrentUser user, String action, String resourceType, UUID resourceId, Runnable check) {
        try {
            check.run();
        } catch (ApiException e) {
            audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), action, resourceType, resourceId,
                    "DENIED", e.errorCode(), Map.of()));
            throw e;
        }
    }

    private static String versionClassification(KbRow kb, String requested) {
        Classification kbCls = Classification.valueOf(kb.classification());
        if (requested == null || requested.isBlank()) {
            return kbCls.name();
        }
        Classification c = Classification.valueOf(classification(requested));
        if (!c.atLeast(kbCls)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "CLASSIFICATION_BELOW_KNOWLEDGE_BASE",
                    "A document cannot be classified lower than its knowledge base");
        }
        return c.name();
    }

    private static String classification(String value) {
        return enumValue(value, List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"), "classification");
    }

    private static String enumValue(String value, List<String> allowed, String field) {
        String v = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        if (!allowed.contains(v)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed",
                    List.of(new ApiException.Violation(field, "INVALID")));
        }
        return v;
    }

    static String defaultTitle(String filename) {
        int dot = filename.lastIndexOf('.');
        String t = (dot > 0 ? filename.substring(0, dot) : filename).replace('_', ' ').strip();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static ApiException duplicate() {
        return new ApiException(HttpStatus.CONFLICT, "DUPLICATE_DOCUMENT",
                "The same file already exists in this knowledge base");
    }

    private static ApiException sourceUnavailable() {
        return new ApiException(HttpStatus.NOT_FOUND, "SOURCE_NOT_AVAILABLE", "The source is not available");
    }

    private static KnowledgeBaseView view(KbRow kb, Permission p) {
        return new KnowledgeBaseView(kb.id(), kb.name(), kb.description(), kb.visibility(), kb.classification(),
                p.name(), kb.createdAt());
    }

    private static <T> PageResponse<T> page(List<T> all, int page, int size) {
        int from = Math.min(all.size(), page * size);
        int to = Math.min(all.size(), from + size);
        return new PageResponse<>(all.subList(from, to), page, size, all.size());
    }
}
