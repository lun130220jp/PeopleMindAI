package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.vector.VectorIndex;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes vectors and chunk text of versions that can never be used again: superseded, failed, OCR_REQUIRED, and
 * every version of a deleted document. Retrieval never depends on this sweep - PostgreSQL authorisation already
 * excludes those versions - it only minimises retained data.
 */
@Component
public class VectorSweeper {

    private static final Logger log = LoggerFactory.getLogger(VectorSweeper.class);

    private final JdbcClient jdbc;
    private final VectorIndex vectors;

    public VectorSweeper(JdbcClient jdbc, VectorIndex vectors) {
        this.jdbc = jdbc;
        this.vectors = vectors;
    }

    record Purge(UUID tenantId, UUID versionId) {
    }

    @Scheduled(initialDelayString = "${peoplemind.ingestion.sweep-initial-delay-ms:30000}",
            fixedDelayString = "${peoplemind.ingestion.sweep-ms:60000}")
    public void scheduled() {
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("vector sweep failed: {}", e.getClass().getName());
        }
    }

    public int sweep() {
        List<Purge> due = jdbc.sql("""
                SELECT v.tenant_id, v.id FROM document_versions v
                  JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                 WHERE v.vectors_purged_at IS NULL
                   AND (v.status IN ('SUPERSEDED', 'FAILED', 'OCR_REQUIRED')
                        OR (d.deleted_at IS NOT NULL AND v.status NOT IN ('QUEUED', 'PROCESSING')))
                 ORDER BY v.updated_at LIMIT 50
                """).query((rs, n) -> new Purge(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list();
        for (Purge p : due) {
            vectors.deleteVersion(p.tenantId(), p.versionId());
            jdbc.sql("DELETE FROM document_chunks WHERE tenant_id = :t AND document_version_id = :v")
                    .param("t", p.tenantId()).param("v", p.versionId()).update();
            jdbc.sql("UPDATE document_versions SET vectors_purged_at = now(), updated_at = now() WHERE tenant_id = :t AND id = :v")
                    .param("t", p.tenantId()).param("v", p.versionId()).update();
        }
        return due.size();
    }
}
