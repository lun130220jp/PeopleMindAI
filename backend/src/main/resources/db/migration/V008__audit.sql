-- V008 AI management, usage, evaluation and append-only audit.

CREATE TABLE model_policies (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid        NOT NULL REFERENCES tenants (id),
    classification   varchar(16) NOT NULL,
    allowed_provider varchar(20) NOT NULL DEFAULT 'LOCAL',
    fallback_policy  varchar(20) NOT NULL DEFAULT 'DENY',
    version          bigint      NOT NULL DEFAULT 0,
    updated_by       uuid,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_model_policies UNIQUE (tenant_id, classification),
    CONSTRAINT ck_model_policies_classification CHECK (classification IN ('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED')),
    CONSTRAINT ck_model_policies_provider CHECK (allowed_provider IN ('LOCAL', 'LOCAL_OR_CLOUD')),
    CONSTRAINT ck_model_policies_fallback CHECK (fallback_policy IN ('DENY', 'CLOUD_IF_ALLOWED')),
    -- spec 6.4: only PUBLIC data may ever reach a cloud model; enforced by the database as well
    CONSTRAINT ck_model_policies_local_only CHECK (classification = 'PUBLIC'
        OR (allowed_provider = 'LOCAL' AND fallback_policy = 'DENY')),
    CONSTRAINT fk_model_policies_user FOREIGN KEY (tenant_id, updated_by) REFERENCES users (tenant_id, id)
);

CREATE TABLE ai_invocations (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id      uuid          NOT NULL REFERENCES tenants (id),
    user_id        uuid,
    job_id         uuid,
    trace_id       varchar(64),
    operation      varchar(40)   NOT NULL,
    provider       varchar(16)   NOT NULL,
    model_id       varchar(80)   NOT NULL,
    input_tokens   integer,
    output_tokens  integer,
    duration_ms    integer       NOT NULL,
    estimated_cost numeric(12, 6),
    cost_status    varchar(16)   NOT NULL,
    status         varchar(16)   NOT NULL,
    error_code     varchar(64),
    created_at     timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_invocations_provider CHECK (provider IN ('LOCAL', 'CLOUD')),
    CONSTRAINT ck_ai_invocations_cost_status CHECK (cost_status IN ('ACTUAL', 'ESTIMATED', 'UNAVAILABLE', 'NOT_MEASURED')),
    CONSTRAINT ck_ai_invocations_status CHECK (status IN ('SUCCESS', 'FAILED', 'DENIED')),
    CONSTRAINT fk_ai_invocations_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_ai_invocations_job FOREIGN KEY (tenant_id, job_id) REFERENCES agent_jobs (tenant_id, id)
);
CREATE INDEX ix_ai_invocations_created ON ai_invocations (tenant_id, created_at);

CREATE TABLE audit_logs (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- nullable: failed logins for an unknown tenant code are still audited
    tenant_id     uuid REFERENCES tenants (id),
    actor_id      uuid,
    actor_type    varchar(16) NOT NULL DEFAULT 'USER',
    action        varchar(64) NOT NULL,
    resource_type varchar(32),
    resource_id   uuid,
    result        varchar(16) NOT NULL,
    error_code    varchar(64),
    trace_id      varchar(64),
    -- sanitized, allow-listed attributes only (never passwords, tokens, prompts or document text)
    details       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_audit_logs_actor_type CHECK (actor_type IN ('USER', 'AGENT', 'SERVICE', 'SYSTEM', 'ANONYMOUS')),
    CONSTRAINT ck_audit_logs_result CHECK (result IN ('SUCCESS', 'DENIED', 'FAILURE'))
);
CREATE INDEX ix_audit_logs_tenant ON audit_logs (tenant_id, created_at DESC);

-- Append-only for the application role: no UPDATE / DELETE. Retention is the only deletion path,
-- through a SECURITY DEFINER function that refuses to remove records younger than 90 days.
REVOKE UPDATE, DELETE, TRUNCATE ON audit_logs FROM ${app_role};

CREATE FUNCTION purge_expired_audit_logs(retention_days integer) RETURNS integer
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = public, pg_temp AS
$$
DECLARE
    removed integer;
BEGIN
    IF retention_days IS NULL OR retention_days < 90 THEN
        RAISE EXCEPTION 'audit retention must be at least 90 days';
    END IF;
    DELETE FROM audit_logs WHERE created_at < now() - make_interval(days => retention_days);
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN removed;
END;
$$;
REVOKE ALL ON FUNCTION purge_expired_audit_logs(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_expired_audit_logs(integer) TO ${app_role};

CREATE TABLE evaluation_runs (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    dataset_version    varchar(40) NOT NULL,
    dataset_split      varchar(16) NOT NULL,
    model_id           varchar(80) NOT NULL,
    retrieval_strategy varchar(32) NOT NULL,
    status             varchar(16) NOT NULL DEFAULT 'RUNNING',
    started_at         timestamptz NOT NULL DEFAULT now(),
    completed_at       timestamptz,
    metrics_json       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT ck_evaluation_runs_split CHECK (dataset_split IN ('DEVELOPMENT', 'TEST', 'ALL')),
    CONSTRAINT ck_evaluation_runs_status CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED'))
);

CREATE TABLE evaluation_results (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id         uuid        NOT NULL REFERENCES evaluation_runs (id) ON DELETE CASCADE,
    case_id        varchar(16) NOT NULL,
    passed         boolean     NOT NULL,
    scores_json    jsonb       NOT NULL DEFAULT '{}'::jsonb,
    failure_reason varchar(500),
    CONSTRAINT uq_evaluation_results UNIQUE (run_id, case_id)
);
