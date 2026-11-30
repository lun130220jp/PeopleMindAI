package com.peoplemind.ai.knowledge;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Creates DOCUMENT_INGESTION jobs (Java-owned). One job per version (unique index). */
@Component
public class IngestionJobs {

    public static final String JOB_TYPE = "DOCUMENT_INGESTION";
    public static final int MAX_ATTEMPTS = 3;

    private final JdbcClient jdbc;

    public IngestionJobs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run inside the transaction that created the version. */
    public UUID enqueue(UUID tenantId, UUID actorId, UUID documentId, UUID versionId) {
        UUID jobId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO agent_jobs (id, tenant_id, actor_id, job_type, status, input_json, max_attempts)
                VALUES (:id, :t, :actor, :type, 'QUEUED',
                        jsonb_build_object('documentId', CAST(:doc AS text), 'documentVersionId', CAST(:ver AS text)), :max)
                """).param("id", jobId).param("t", tenantId).param("actor", actorId).param("type", JOB_TYPE)
                .param("doc", documentId.toString()).param("ver", versionId.toString()).param("max", MAX_ATTEMPTS)
                .update();
        return jobId;
    }
}
