package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.ai.EmbeddingService;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.knowledge.KnowledgeRepository.DocRow;
import com.peoplemind.ai.knowledge.KnowledgeRepository.VersionRow;
import com.peoplemind.ai.vector.VectorIndex;
import com.peoplemind.ai.vector.VectorIndex.ChunkPoint;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Java-owned DOCUMENT_INGESTION worker.
 * <ol>
 *   <li>Claim one due job with {@code FOR UPDATE SKIP LOCKED} and a fresh lease token.</li>
 *   <li>Parse the stored file, chunk it and write the chunks to PostgreSQL (replacing any partial attempt).</li>
 *   <li>Embed locally and upsert to Qdrant with deterministic point ids (retries never duplicate vectors).</li>
 *   <li>Activate the version in one transaction: only if the document still exists and the version is newer
 *       than the active one; the previous version becomes SUPERSEDED. Until then the old version keeps
 * answering questions, and on failure it stays active .</li>
 * </ol>
 * Transient failures (model / Qdrant unavailable) retry after 5 s and 30 s, at most 3 attempts. Invalid
 * documents fail permanently with a stable error code. Every state change checks the lease token, so a worker
 * whose lease expired cannot overwrite the result of the worker that took over.
 */
@Component
public class IngestionWorker {

    private static final Logger log = LoggerFactory.getLogger(IngestionWorker.class);
    static final int LEASE_SECONDS = 600;

    private final JdbcClient jdbc;
    private final KnowledgeRepository repo;
    private final FileStorage storage;
    private final DocumentParser parser;
    private final Chunker chunker;
    private final EmbeddingService embeddings;
    private final VectorIndex vectors;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final int embeddingBatchSize;
    private final boolean enabled;

    public IngestionWorker(JdbcClient jdbc, KnowledgeRepository repo, FileStorage storage, DocumentParser parser,
            Chunker chunker, EmbeddingService embeddings, VectorIndex vectors, AuditService audit,
            PlatformTransactionManager txManager, RagProperties rag,
            @Value("${peoplemind.ingestion.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.storage = storage;
        this.parser = parser;
        this.chunker = chunker;
        this.embeddings = embeddings;
        this.vectors = vectors;
        this.audit = audit;
        this.tx = new TransactionTemplate(txManager);
        this.embeddingBatchSize = Math.max(1, rag.embeddingBatchSize());
        this.enabled = enabled;
    }

    record Claim(UUID jobId, UUID tenantId, UUID versionId, UUID leaseToken, int attempt, int maxAttempts) {
    }

    @Scheduled(initialDelayString = "${peoplemind.ingestion.initial-delay-ms:3000}",
            fixedDelayString = "${peoplemind.ingestion.poll-ms:2000}")
    public void poll() {
        if (!enabled) {
            return;
        }
        try {
            expireExhaustedLeases();
            for (int i = 0; i < 20; i++) {
                Optional<Claim> claim = claim();
                if (claim.isEmpty()) {
                    return;
                }
                process(claim.get());
            }
        } catch (RuntimeException e) {
            log.warn("ingestion poll failed: {}", e.getClass().getName());
        }
    }

    /** Runs queued jobs until none is due (tests and the seeder use this to wait deterministically). */
    public int drain() {
        int n = 0;
        Optional<Claim> claim;
        while ((claim = claim()).isPresent()) {
            process(claim.get());
            n++;
        }
        return n;
    }

    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'RUNNING', lease_token = :token,
                       lease_until = now() + make_interval(secs => :lease), heartbeat_at = now(),
                       attempt_count = attempt_count + 1, started_at = coalesce(started_at, now()),
                       execution_version = execution_version + 1, updated_at = now(), version = version + 1
                 WHERE id = (SELECT id FROM agent_jobs
                              WHERE job_type = 'DOCUMENT_INGESTION' AND attempt_count < max_attempts
                                AND ((status IN ('QUEUED', 'RESUMING') AND available_at <= now())
                                     OR (status = 'RUNNING' AND lease_until < now()))
                              ORDER BY available_at, created_at
                              LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, tenant_id, input_json ->> 'documentVersionId' AS version_id, attempt_count, max_attempts
                """).param("token", token).param("lease", LEASE_SECONDS)
                .query((rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        UUID.fromString(rs.getString("version_id")), token, rs.getInt("attempt_count"),
                        rs.getInt("max_attempts")))
                .optional();
    }

    /** A worker died on its last attempt: the job and the version fail; the previous version stays active. */
    void expireExhaustedLeases() {
        List<Claim> dead = jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = 'LEASE_EXPIRED', lease_token = NULL,
                       lease_until = NULL, completed_at = now(), updated_at = now(), version = version + 1
                 WHERE job_type = 'DOCUMENT_INGESTION' AND status = 'RUNNING' AND lease_until < now()
                   AND attempt_count >= max_attempts
                RETURNING id, tenant_id, input_json ->> 'documentVersionId' AS version_id, attempt_count, max_attempts
                """).query((rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        UUID.fromString(rs.getString("version_id")), null, rs.getInt("attempt_count"),
                        rs.getInt("max_attempts"))).list();
        for (Claim c : dead) {
            tx.executeWithoutResult(s -> failVersion(c.tenantId(), c.versionId(), "LEASE_EXPIRED", "FAILED"));
        }
    }

    void process(Claim c) {
        VersionRow v;
        try {
            v = start(c);
        } catch (RuntimeException e) {
            retryOrFail(c, "INGESTION_FAILED");
            return;
        }
        if (v == null) {
            return;
        }
        try {
            byte[] bytes = storage.read(v.tenantId(), v.storageKey());
            DocType type = DocType.fromMime(v.mimeType())
                    .orElseThrow(() -> DocumentRejectedException.unsupported("UNSUPPORTED_FILE_TYPE", "Unsupported type"));
            ParsedDocument parsed = parser.parse(type, bytes);
            List<Chunker.Chunk> chunks = chunker.chunk(v.id(), parsed);
            if (chunks.isEmpty()) {
                throw DocumentRejectedException.invalid("NO_TEXT_CONTENT", "No text");
            }
            if (!heartbeat(c)) {
                return;
            }
            storeChunks(c, v, chunks);
            List<String> inputs = chunks.stream().map(ch -> embeddingInput(ch)).toList();
            // Embed batch by batch and renew the lease after every batch, so a long CPU embedding run never
            // outlives the lease (another worker would otherwise reclaim and duplicate the job). A failed
            // heartbeat means the lease was lost: stop without writing anything further.
            List<float[]> vecs = new ArrayList<>(inputs.size());
            for (int from = 0; from < inputs.size(); from += embeddingBatchSize) {
                vecs.addAll(embeddings.embedDocuments(
                        inputs.subList(from, Math.min(inputs.size(), from + embeddingBatchSize))));
                if (!heartbeat(c)) {
                    return;
                }
            }
            List<ChunkPoint> points = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                Chunker.Chunk ch = chunks.get(i);
                points.add(new ChunkPoint(ch.id(), v.tenantId(), v.knowledgeBaseId(), v.documentId(), v.id(),
                        v.classification(), ch.pageNumber(), ch.sectionPath(), ch.language(), ch.text(),
                        ch.contentHash(), vecs.get(i)));
            }
            vectors.upsert(points);
            activate(c, v, parsed, chunks.size());
        } catch (DocumentRejectedException e) {
            String status = "OCR_REQUIRED".equals(e.errorCode()) ? "OCR_REQUIRED" : "FAILED";
            finishFailed(c, e.errorCode(), status);
        } catch (ModelUnavailableException e) {
            if ("EMBEDDING_DIMENSION_MISMATCH".equals(e.errorCode())) {
                finishFailed(c, e.errorCode(), "FAILED");   // configuration error: retrying cannot help
            } else {
                retryOrFail(c, e.errorCode());
            }
        } catch (VectorIndex.VectorIndexException e) {
            if ("EMBEDDING_DIMENSION_MISMATCH".equals(e.errorCode())) {
                finishFailed(c, e.errorCode(), "FAILED");
            } else {
                retryOrFail(c, e.errorCode());
            }
        } catch (UncheckedIOException e) {
            finishFailed(c, "FILE_MISSING", "FAILED");
        } catch (RuntimeException e) {
            log.warn("ingestion job {} failed: {}", c.jobId(), e.getClass().getName());
            retryOrFail(c, "INGESTION_FAILED");
        }
    }

    static String embeddingInput(Chunker.Chunk ch) {
        return (ch.sectionPath() == null ? "" : ch.sectionPath() + "\n") + ch.text();
    }

    /** Marks the version PROCESSING; returns null (and closes the job) if the document is gone. */
    private VersionRow start(Claim c) {
        return tx.execute(s -> {
            Optional<VersionRow> v = repo.version(c.tenantId(), c.versionId());
            Optional<DocRow> d = v.flatMap(x -> repo.lockDocument(c.tenantId(), x.documentId()));
            if (v.isEmpty() || d.isEmpty() || d.get().deleted()) {
                closeJob(c, "CANCELLED", "DOCUMENT_DELETED");
                v.ifPresent(x -> failVersion(c.tenantId(), x.id(), "DOCUMENT_DELETED", "FAILED"));
                return null;
            }
            if (!List.of("QUEUED", "PROCESSING", "UPLOADED").contains(v.get().status())) {
                // Already finished by an earlier attempt: the job mirrors the version's final state.
                String vs = v.get().status();
                if ("FAILED".equals(vs) || "OCR_REQUIRED".equals(vs)) {
                    closeJob(c, "FAILED", v.get().errorCode() == null ? vs : v.get().errorCode());
                } else {
                    closeJob(c, "SUCCEEDED", null);
                }
                return null;
            }
            jdbc.sql("UPDATE document_versions SET status = 'PROCESSING', error_code = NULL, updated_at = now() WHERE tenant_id = :t AND id = :id")
                    .param("t", c.tenantId()).param("id", c.versionId()).update();
            if (d.get().activeVersionId() == null) {
                setDocumentStatus(c.tenantId(), d.get().id(), "PROCESSING");
            }
            return v.get();
        });
    }

    private void storeChunks(Claim c, VersionRow v, List<Chunker.Chunk> chunks) {
        tx.executeWithoutResult(s -> {
            requireLease(c);
            jdbc.sql("DELETE FROM document_chunks WHERE tenant_id = :t AND document_version_id = :v")
                    .param("t", c.tenantId()).param("v", v.id()).update();
            for (Chunker.Chunk ch : chunks) {
                jdbc.sql("""
                        INSERT INTO document_chunks (id, tenant_id, document_version_id, chunk_index, text, page_number,
                                                     section_path, language, token_count, content_hash, char_start, char_end)
                        VALUES (:id, :t, :v, :i, :text, :page, :section, :lang, :tokens, :hash, :start, :end)
                        """).param("id", ch.id()).param("t", c.tenantId()).param("v", v.id()).param("i", ch.index())
                        .param("text", ch.text()).param("page", ch.pageNumber()).param("section", ch.sectionPath())
                        .param("lang", ch.language()).param("tokens", ch.tokenCount()).param("hash", ch.contentHash())
                        .param("start", ch.charStart()).param("end", ch.charEnd()).update();
            }
        });
    }

    private void activate(Claim c, VersionRow v, ParsedDocument parsed, int chunkCount) {
        tx.executeWithoutResult(s -> {
            requireLease(c);
            DocRow d = repo.lockDocument(c.tenantId(), v.documentId()).orElseThrow();
            if (d.deleted()) {
                failVersion(c.tenantId(), v.id(), "DOCUMENT_DELETED", "FAILED");
                closeJob(c, "CANCELLED", "DOCUMENT_DELETED");
                return;
            }
            Integer activeNumber = d.activeVersionId() == null ? null
                    : repo.version(c.tenantId(), d.activeVersionId()).map(VersionRow::versionNumber).orElse(null);
            boolean newer = activeNumber == null || v.versionNumber() > activeNumber;
            jdbc.sql("""
                    UPDATE document_versions SET status = :status, error_code = NULL, page_count = :pages,
                           char_count = :chars, chunk_count = :chunks, language = :lang, embedding_model = :model,
                           indexed_at = now(), updated_at = now()
                     WHERE tenant_id = :t AND id = :id
                    """).param("status", newer ? "READY" : "SUPERSEDED").param("pages", parsed.pageCount())
                    .param("chars", parsed.charCount()).param("chunks", chunkCount).param("lang", parsed.language())
                    .param("model", embeddings.modelId()).param("t", c.tenantId()).param("id", v.id()).update();
            if (newer) {
                if (d.activeVersionId() != null) {
                    jdbc.sql("UPDATE document_versions SET status = 'SUPERSEDED', updated_at = now() WHERE tenant_id = :t AND id = :id")
                            .param("t", c.tenantId()).param("id", d.activeVersionId()).update();
                }
                jdbc.sql("""
                        UPDATE documents SET active_version_id = :v, status = 'READY', updated_at = now(), version = version + 1
                         WHERE tenant_id = :t AND id = :id
                        """).param("v", v.id()).param("t", c.tenantId()).param("id", d.id()).update();
            }
            closeJob(c, "SUCCEEDED", null);
            audit.record(AuditEntry.system(c.tenantId(), "DOCUMENT_VERSION_INDEXED", "DOCUMENT", d.id(),
                    Map.of("versionId", v.id().toString(), "versionNumber", v.versionNumber(), "chunks", chunkCount,
                            "activated", newer)));
        });
    }

    private void retryOrFail(Claim c, String errorCode) {
        if (c.attempt() >= c.maxAttempts()) {
            finishFailed(c, errorCode, "FAILED");
            return;
        }
        int delay = c.attempt() == 1 ? 5 : 30;
        tx.executeWithoutResult(s -> {
            int updated = jdbc.sql("""
                    UPDATE agent_jobs SET status = 'QUEUED', error_code = :code, lease_token = NULL, lease_until = NULL,
                           available_at = now() + make_interval(secs => :delay), updated_at = now(), version = version + 1
                     WHERE id = :id AND tenant_id = :t AND lease_token = :token AND status = 'RUNNING'
                    """).param("code", errorCode).param("delay", delay).param("id", c.jobId()).param("t", c.tenantId())
                    .param("token", c.leaseToken()).update();
            if (updated == 1) {
                jdbc.sql("UPDATE document_versions SET status = 'QUEUED', error_code = :code, updated_at = now() WHERE tenant_id = :t AND id = :id AND status = 'PROCESSING'")
                        .param("code", errorCode).param("t", c.tenantId()).param("id", c.versionId()).update();
            }
        });
        log.info("ingestion job {} attempt {} failed with {}; retry in {}s", c.jobId(), c.attempt(), errorCode, delay);
    }

    private void finishFailed(Claim c, String errorCode, String versionStatus) {
        tx.executeWithoutResult(s -> {
            if (!leaseHeld(c)) {
                return;
            }
            failVersion(c.tenantId(), c.versionId(), errorCode, versionStatus);
            closeJob(c, "FAILED", errorCode);
            audit.record(new AuditEntry(c.tenantId(), null, "SYSTEM", "DOCUMENT_VERSION_INDEXING_FAILED",
                    "DOCUMENT_VERSION", c.versionId(), "FAILURE", errorCode, Map.of()));
        });
        log.info("ingestion job {} failed permanently with {}", c.jobId(), errorCode);
    }

    /** The version fails; the document keeps its active version, or takes the failure status if it has none. */
    private void failVersion(UUID tenantId, UUID versionId, String errorCode, String status) {
        jdbc.sql("UPDATE document_versions SET status = :s, error_code = :code, updated_at = now() WHERE tenant_id = :t AND id = :id AND status <> 'READY'")
                .param("s", status).param("code", errorCode).param("t", tenantId).param("id", versionId).update();
        jdbc.sql("""
                UPDATE documents d SET status = :s, updated_at = now(), version = version + 1
                  FROM document_versions v
                 WHERE v.tenant_id = :t AND v.id = :id AND d.tenant_id = v.tenant_id AND d.id = v.document_id
                   AND d.active_version_id IS NULL AND d.deleted_at IS NULL
                """).param("s", status).param("t", tenantId).param("id", versionId).update();
    }

    private void setDocumentStatus(UUID tenantId, UUID documentId, String status) {
        jdbc.sql("UPDATE documents SET status = :s, updated_at = now() WHERE tenant_id = :t AND id = :id")
                .param("s", status).param("t", tenantId).param("id", documentId).update();
    }

    private void closeJob(Claim c, String status, String errorCode) {
        jdbc.sql("""
                UPDATE agent_jobs SET status = :s, error_code = :code, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1
                 WHERE id = :id AND tenant_id = :t AND lease_token = :token
                """).param("s", status).param("code", errorCode).param("id", c.jobId()).param("t", c.tenantId())
                .param("token", c.leaseToken()).update();
    }

    private boolean heartbeat(Claim c) {
        return jdbc.sql("""
                UPDATE agent_jobs SET heartbeat_at = now(), lease_until = now() + make_interval(secs => :lease)
                 WHERE id = :id AND tenant_id = :t AND lease_token = :token AND status = 'RUNNING'
                """).param("lease", LEASE_SECONDS).param("id", c.jobId()).param("t", c.tenantId())
                .param("token", c.leaseToken()).update() == 1;
    }

    private boolean leaseHeld(Claim c) {
        return jdbc.sql("SELECT id FROM agent_jobs WHERE id = :id AND tenant_id = :t AND lease_token = :token AND status = 'RUNNING' FOR UPDATE")
                .param("id", c.jobId()).param("t", c.tenantId()).param("token", c.leaseToken())
                .query(UUID.class).optional().isPresent();
    }

    private void requireLease(Claim c) {
        if (!leaseHeld(c)) {
            throw new IllegalStateException("lease lost");
        }
    }
}
