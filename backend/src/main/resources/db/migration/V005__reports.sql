-- V005 Report domain: templates, metric snapshots, reports, immutable report versions, sources.

CREATE TABLE report_templates (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    code           varchar(40)  NOT NULL,
    schema_version varchar(16)  NOT NULL,
    name           varchar(120) NOT NULL,
    definition     jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_report_templates_code UNIQUE (code, schema_version),
    CONSTRAINT ck_report_templates_code CHECK (code ~ '^[A-Z_]{3,40}$')
);

CREATE TABLE metric_snapshots (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid        NOT NULL REFERENCES tenants (id),
    period       char(7)     NOT NULL,
    scope_type   varchar(16) NOT NULL,
    scope_id     uuid,
    metrics_json jsonb       NOT NULL,
    checksum     char(64)    NOT NULL,
    generated_by uuid,
    generated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_metric_snapshots_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_metric_snapshots_period CHECK (period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    CONSTRAINT ck_metric_snapshots_scope CHECK (scope_type IN ('TENANT', 'DEPARTMENT')
        AND (scope_type = 'TENANT') = (scope_id IS NULL)),
    CONSTRAINT fk_metric_snapshots_department FOREIGN KEY (tenant_id, scope_id) REFERENCES departments (tenant_id, id),
    CONSTRAINT fk_metric_snapshots_user FOREIGN KEY (tenant_id, generated_by) REFERENCES users (tenant_id, id)
);

CREATE TABLE reports (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   uuid        NOT NULL REFERENCES tenants (id),
    created_by  uuid        NOT NULL,
    template_id uuid        NOT NULL REFERENCES report_templates (id),
    period      char(7)     NOT NULL,
    scope_type  varchar(16) NOT NULL,
    scope_id    uuid,
    status      varchar(20) NOT NULL DEFAULT 'QUEUED',
    agent_job_id uuid,
    version     bigint      NOT NULL DEFAULT 0,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_reports_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_reports_period CHECK (period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    CONSTRAINT ck_reports_scope CHECK (scope_type IN ('TENANT', 'DEPARTMENT') AND (scope_type = 'TENANT') = (scope_id IS NULL)),
    CONSTRAINT ck_reports_status CHECK (status IN ('QUEUED', 'GENERATING', 'VALIDATING', 'WAITING_APPROVAL', 'PUBLISHED',
                                                   'FAILED', 'REJECTED', 'CANCELLED')),
    CONSTRAINT fk_reports_creator FOREIGN KEY (tenant_id, created_by) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_reports_department FOREIGN KEY (tenant_id, scope_id) REFERENCES departments (tenant_id, id)
);
CREATE INDEX ix_reports_period ON reports (tenant_id, period, status);

CREATE TABLE report_versions (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          uuid        NOT NULL REFERENCES tenants (id),
    report_id          uuid        NOT NULL,
    version_number     integer     NOT NULL,
    metric_snapshot_id uuid        NOT NULL,
    summary_json       jsonb       NOT NULL,
    content_hash       char(64)    NOT NULL,
    pdf_storage_key    varchar(200),
    classification     varchar(16) NOT NULL DEFAULT 'CONFIDENTIAL',
    published_at       timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_report_versions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_report_versions_number UNIQUE (tenant_id, report_id, version_number),
    CONSTRAINT ck_report_versions_classification CHECK (classification IN ('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED')),
    CONSTRAINT fk_report_versions_report FOREIGN KEY (tenant_id, report_id) REFERENCES reports (tenant_id, id),
    CONSTRAINT fk_report_versions_snapshot FOREIGN KEY (tenant_id, metric_snapshot_id) REFERENCES metric_snapshots (tenant_id, id)
);

CREATE TABLE report_sources (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid        NOT NULL REFERENCES tenants (id),
    report_version_id uuid        NOT NULL,
    source_type       varchar(24) NOT NULL,
    source_id         uuid        NOT NULL,
    source_version    integer,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_report_sources_type CHECK (source_type IN ('METRIC_SNAPSHOT', 'DOCUMENT_VERSION', 'DOCUMENT_CHUNK')),
    CONSTRAINT fk_report_sources_version FOREIGN KEY (tenant_id, report_version_id) REFERENCES report_versions (tenant_id, id)
        ON DELETE CASCADE
);
