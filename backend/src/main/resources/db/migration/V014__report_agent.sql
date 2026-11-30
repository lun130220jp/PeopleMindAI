-- V014 Report agent.
-- * users.principal_type: SERVICE principals (the per-tenant Report Scheduler) can never log in.
-- * report_templates: the one fixed MVP template HR_MONTHLY.
-- * metric_snapshots are immutable (no UPDATE / DELETE for the runtime role) and bound to the job that computed
--   them, so a draft can only use the snapshot of its own run.
-- * reports: origin (USER / CHAT / SCHEDULE), failure reason, one report per agent job, one live scheduled report
--   per tenant + template + period (the n8n trigger is idempotent).
-- * report_versions: publication idempotency key, PDF hash; a trigger keeps the content of every version and the
--   publication of a published version immutable (an approved version is never edited; regenerating
--   creates a new version and a new approval).
-- * agent_jobs.wait_kind REPORT_APPROVAL: a report job paused for the independent approver (LangGraph interrupt).

ALTER TABLE users
    ADD COLUMN principal_type varchar(16) NOT NULL DEFAULT 'HUMAN',
    ADD CONSTRAINT ck_users_principal_type CHECK (principal_type IN ('HUMAN', 'SERVICE'));

INSERT INTO report_templates (code, schema_version, name, definition)
VALUES ('HR_MONTHLY', '1.0', 'Monthly HR Report',
        '{"comparison": "PREVIOUS_MONTH", "scopes": ["TENANT", "DEPARTMENT"],
          "metrics": ["headcount", "newJoiners", "departures", "netChange", "headcountGrowth", "leaveUsageDays"]}'::jsonb)
ON CONFLICT (code, schema_version) DO NOTHING;

ALTER TABLE metric_snapshots
    ADD COLUMN comparison_period char(7),
    ADD COLUMN agent_job_id      uuid,
    ADD CONSTRAINT ck_metric_snapshots_comparison CHECK (comparison_period IS NULL
        OR comparison_period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    ADD CONSTRAINT fk_metric_snapshots_job FOREIGN KEY (tenant_id, agent_job_id) REFERENCES agent_jobs (tenant_id, id);
CREATE INDEX ix_metric_snapshots_job ON metric_snapshots (tenant_id, agent_job_id);
-- a snapshot is evidence: once written it can neither be changed nor removed by the application
REVOKE UPDATE, DELETE, TRUNCATE ON metric_snapshots FROM ${app_role};

ALTER TABLE reports
    ADD COLUMN origin         varchar(16) NOT NULL DEFAULT 'USER',
    ADD COLUMN failure_reason varchar(64),
    ADD CONSTRAINT ck_reports_origin CHECK (origin IN ('USER', 'CHAT', 'SCHEDULE')),
    ADD CONSTRAINT ck_reports_failure CHECK (failure_reason IS NULL OR status IN ('FAILED', 'REJECTED', 'CANCELLED'));
CREATE UNIQUE INDEX uq_reports_agent_job ON reports (tenant_id, agent_job_id) WHERE agent_job_id IS NOT NULL;
CREATE UNIQUE INDEX uq_reports_scheduled ON reports (tenant_id, template_id, period)
    WHERE origin = 'SCHEDULE' AND status NOT IN ('FAILED', 'REJECTED', 'CANCELLED');
CREATE INDEX ix_reports_creator ON reports (tenant_id, created_by, created_at DESC);

ALTER TABLE report_versions
    ADD COLUMN publish_idempotency_key uuid,
    ADD COLUMN pdf_sha256              char(64),
    ADD COLUMN pdf_generated_at        timestamptz,
    ADD CONSTRAINT ck_report_versions_pdf CHECK ((pdf_storage_key IS NULL) = (pdf_sha256 IS NULL)),
    ADD CONSTRAINT ck_report_versions_pdf_published CHECK (pdf_storage_key IS NULL OR published_at IS NOT NULL),
    ADD CONSTRAINT ck_report_versions_publish_key CHECK ((published_at IS NULL) = (publish_idempotency_key IS NULL));

CREATE FUNCTION report_versions_immutable() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.published_at IS NOT NULL THEN
            RAISE EXCEPTION 'a published report version cannot be deleted' USING ERRCODE = '42501';
        END IF;
        RETURN OLD;
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id OR NEW.report_id IS DISTINCT FROM OLD.report_id
        OR NEW.version_number IS DISTINCT FROM OLD.version_number
        OR NEW.metric_snapshot_id IS DISTINCT FROM OLD.metric_snapshot_id
        OR NEW.summary_json IS DISTINCT FROM OLD.summary_json OR NEW.content_hash IS DISTINCT FROM OLD.content_hash
        OR NEW.classification IS DISTINCT FROM OLD.classification THEN
        RAISE EXCEPTION 'report version content is immutable' USING ERRCODE = '42501';
    END IF;
    IF OLD.published_at IS NOT NULL AND (NEW.published_at IS DISTINCT FROM OLD.published_at
        OR NEW.publish_idempotency_key IS DISTINCT FROM OLD.publish_idempotency_key) THEN
        RAISE EXCEPTION 'a published report version cannot be re-published' USING ERRCODE = '42501';
    END IF;
    IF OLD.pdf_storage_key IS NOT NULL AND (NEW.pdf_storage_key IS DISTINCT FROM OLD.pdf_storage_key
        OR NEW.pdf_sha256 IS DISTINCT FROM OLD.pdf_sha256) THEN
        RAISE EXCEPTION 'the PDF of a published report version is immutable' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_report_versions_immutable BEFORE UPDATE OR DELETE ON report_versions
    FOR EACH ROW EXECUTE FUNCTION report_versions_immutable();

-- a cited knowledge chunk: document, version and chunk as returned by search_knowledge; the title is a snapshot and
-- only shown to viewers who may still read the document (ReportService re-checks the ACL on every read)
ALTER TABLE report_sources
    ADD COLUMN document_id uuid,
    ADD COLUMN chunk_index integer,
    ADD COLUMN title       varchar(300),
    ADD CONSTRAINT ck_report_sources_chunk CHECK ((source_type = 'DOCUMENT_CHUNK') = (chunk_index IS NOT NULL)
        AND (source_type = 'METRIC_SNAPSHOT') = (document_id IS NULL) AND (chunk_index IS NULL OR chunk_index >= 0)),
    ADD CONSTRAINT fk_report_sources_document FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id);
CREATE INDEX ix_report_sources_version ON report_sources (tenant_id, report_version_id);
-- sources are evidence of a version: they are written with it and never changed
REVOKE UPDATE ON report_sources FROM ${app_role};

-- report jobs pause for the independent report approver
ALTER TABLE agent_jobs DROP CONSTRAINT ck_agent_jobs_wait_kind;
ALTER TABLE agent_jobs DROP CONSTRAINT ck_agent_jobs_wait_status;
ALTER TABLE agent_jobs
    ADD CONSTRAINT ck_agent_jobs_wait_kind CHECK (wait_kind IS NULL
        OR wait_kind IN ('USER_CONFIRMATION', 'MANAGER_APPROVAL', 'REPORT_APPROVAL')),
    ADD CONSTRAINT ck_agent_jobs_wait_status CHECK (
        wait_kind IS NULL
            OR (wait_kind = 'USER_CONFIRMATION' AND status = 'WAITING_USER_CONFIRMATION')
            OR (wait_kind IN ('MANAGER_APPROVAL', 'REPORT_APPROVAL') AND status = 'WAITING_APPROVAL'));

-- Demo data of an already-seeded database: the Report Scheduler role may read the HR Reporting knowledge base
-- (the definitions a scheduled report cites). A fresh seed gets the same grant from data/seed/knowledge.json.
INSERT INTO access_grants (tenant_id, resource_type, resource_id, principal_type, principal_id, permission)
SELECT kb.tenant_id, 'KNOWLEDGE_BASE', kb.id, 'ROLE', r.id, 'READ'
  FROM knowledge_bases kb
  JOIN roles r ON r.tenant_id = kb.tenant_id AND r.code = 'REPORT_SCHEDULER'
 WHERE kb.name = 'HR Reporting'
ON CONFLICT DO NOTHING;
