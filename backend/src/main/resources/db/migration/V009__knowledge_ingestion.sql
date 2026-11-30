-- document ingestion jobs, version indexing metadata .

-- Document state machine UPLOADED -> QUEUED -> PROCESSING -> READY; FAILED / OCR_REQUIRED / DELETED.
ALTER TABLE documents DROP CONSTRAINT ck_documents_status;
ALTER TABLE documents ADD CONSTRAINT ck_documents_status
    CHECK (status IN ('UPLOADED', 'QUEUED', 'PROCESSING', 'READY', 'FAILED', 'OCR_REQUIRED', 'DELETED'));
-- a document that is READY always has an active version (PostgreSQL is the source of truth, spec 4.5)
ALTER TABLE documents ADD CONSTRAINT ck_documents_ready_active
    CHECK (status <> 'READY' OR active_version_id IS NOT NULL);
-- SHA-256 duplicate check per knowledge base needs the KB on the version row; it is copied from the document and
-- protected by a composite foreign key so it can never disagree with documents.knowledge_base_id.
ALTER TABLE documents ADD CONSTRAINT uq_documents_tenant_kb_id UNIQUE (tenant_id, knowledge_base_id, id);

ALTER TABLE document_versions DROP CONSTRAINT ck_document_versions_status;
ALTER TABLE document_versions ADD CONSTRAINT ck_document_versions_status
    CHECK (status IN ('UPLOADED', 'QUEUED', 'PROCESSING', 'READY', 'FAILED', 'OCR_REQUIRED', 'SUPERSEDED'));
ALTER TABLE document_versions
    ADD COLUMN knowledge_base_id uuid,
    ADD COLUMN page_count        integer,
    ADD COLUMN char_count        integer,
    ADD COLUMN chunk_count       integer,
    ADD COLUMN embedding_model   varchar(80),
    ADD COLUMN indexed_at        timestamptz,
    -- set by the vector sweeper once the Qdrant points of a superseded / failed / deleted version are removed
    ADD COLUMN vectors_purged_at timestamptz,
    ADD COLUMN updated_at        timestamptz NOT NULL DEFAULT now();
UPDATE document_versions v SET knowledge_base_id = d.knowledge_base_id
  FROM documents d WHERE d.tenant_id = v.tenant_id AND d.id = v.document_id;
ALTER TABLE document_versions ALTER COLUMN knowledge_base_id SET NOT NULL;
ALTER TABLE document_versions DROP CONSTRAINT fk_document_versions_document;
ALTER TABLE document_versions ADD CONSTRAINT fk_document_versions_document
    FOREIGN KEY (tenant_id, knowledge_base_id, document_id) REFERENCES documents (tenant_id, knowledge_base_id, id);
ALTER TABLE document_versions ADD CONSTRAINT ck_document_versions_counts
    CHECK ((page_count IS NULL OR page_count >= 0) AND (char_count IS NULL OR char_count >= 0)
        AND (chunk_count IS NULL OR chunk_count >= 0));
ALTER TABLE document_versions ADD CONSTRAINT ck_document_versions_ready CHECK (status <> 'READY' OR indexed_at IS NOT NULL);
-- the active version must be a version of the same document
ALTER TABLE document_versions ADD CONSTRAINT uq_document_versions_doc_id UNIQUE (tenant_id, document_id, id);
ALTER TABLE documents DROP CONSTRAINT fk_documents_active_version;
ALTER TABLE documents ADD CONSTRAINT fk_documents_active_version FOREIGN KEY (tenant_id, id, active_version_id)
    REFERENCES document_versions (tenant_id, document_id, id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX ix_document_versions_sha256 ON document_versions (tenant_id, knowledge_base_id, sha256);
CREATE INDEX ix_document_versions_purge ON document_versions (status)
    WHERE vectors_purged_at IS NULL AND status IN ('SUPERSEDED', 'FAILED', 'OCR_REQUIRED');

-- documents moved to another KB would break the composite FK above; the API never moves documents
-- (documents.knowledge_base_id is immutable)
CREATE FUNCTION documents_kb_immutable() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.knowledge_base_id <> OLD.knowledge_base_id OR NEW.tenant_id <> OLD.tenant_id THEN
        RAISE EXCEPTION 'documents.knowledge_base_id and tenant_id are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_documents_kb_immutable BEFORE UPDATE OF knowledge_base_id, tenant_id ON documents
    FOR EACH ROW EXECUTE FUNCTION documents_kb_immutable();

-- chunk text is the only copy used for prompts; Qdrant payload text is never trusted
ALTER TABLE document_chunks
    ADD COLUMN char_start integer,
    ADD COLUMN char_end   integer;
ALTER TABLE document_chunks ADD CONSTRAINT ck_document_chunks_span
    CHECK (char_start IS NULL OR (char_start >= 0 AND char_end > char_start));
ALTER TABLE document_chunks ADD CONSTRAINT ck_document_chunks_hash CHECK (content_hash ~ '^[0-9a-f]{64}$');

-- Java-owned jobs and retry backoff for ingestion (5 s, 30 s; spec 6.11)
ALTER TABLE agent_jobs DROP CONSTRAINT ck_agent_jobs_type;
ALTER TABLE agent_jobs ADD CONSTRAINT ck_agent_jobs_type
    CHECK (job_type IN ('HR_AGENT', 'REPORT_AGENT', 'DOCUMENT_INGESTION', 'REPORT_EXPORT'));
ALTER TABLE agent_jobs ADD COLUMN available_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE agent_jobs ADD COLUMN heartbeat_at timestamptz;
DROP INDEX ix_agent_jobs_claim;
CREATE INDEX ix_agent_jobs_claim ON agent_jobs (job_type, available_at) WHERE status IN ('QUEUED', 'RESUMING');
-- at most one ingestion job per document version: a retried upload / seeder run never indexes twice
CREATE UNIQUE INDEX uq_agent_jobs_ingestion_version ON agent_jobs (tenant_id, ((input_json ->> 'documentVersionId')))
    WHERE job_type = 'DOCUMENT_INGESTION';

-- conversation retention purge
CREATE INDEX ix_conversations_expiry ON conversations (expires_at);
