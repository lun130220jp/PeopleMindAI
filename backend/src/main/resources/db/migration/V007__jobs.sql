-- V007 Agent jobs, events, approvals, notifications, transactional outbox, idempotency.

CREATE TABLE agent_jobs (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid        NOT NULL REFERENCES tenants (id),
    actor_id          uuid        NOT NULL,
    conversation_id   uuid,
    job_type          varchar(20) NOT NULL,
    status            varchar(32) NOT NULL DEFAULT 'QUEUED',
    input_json        jsonb       NOT NULL,
    result_ref        varchar(200),
    attempt_count     integer     NOT NULL DEFAULT 0,
    max_attempts      integer     NOT NULL DEFAULT 3,
    lease_token       uuid,
    lease_until       timestamptz,
    execution_version bigint      NOT NULL DEFAULT 0,
    error_code        varchar(64),
    version           bigint      NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    started_at        timestamptz,
    completed_at      timestamptz,
    CONSTRAINT uq_agent_jobs_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_agent_jobs_type CHECK (job_type IN ('HR_AGENT', 'REPORT_AGENT')),
    CONSTRAINT ck_agent_jobs_status CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL',
                                                      'RESUMING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_agent_jobs_attempts CHECK (attempt_count >= 0 AND attempt_count <= max_attempts),
    CONSTRAINT fk_agent_jobs_actor FOREIGN KEY (tenant_id, actor_id) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_agent_jobs_conversation FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversations (tenant_id, id)
);
CREATE INDEX ix_agent_jobs_claim ON agent_jobs (status, created_at) WHERE status IN ('QUEUED', 'RESUMING');
CREATE INDEX ix_agent_jobs_lease ON agent_jobs (lease_until) WHERE status = 'RUNNING';

ALTER TABLE leave_requests
    ADD CONSTRAINT fk_leave_requests_job FOREIGN KEY (tenant_id, agent_job_id) REFERENCES agent_jobs (tenant_id, id);
ALTER TABLE reports
    ADD CONSTRAINT fk_reports_job FOREIGN KEY (tenant_id, agent_job_id) REFERENCES agent_jobs (tenant_id, id);

CREATE TABLE agent_events (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid        NOT NULL REFERENCES tenants (id),
    job_id       uuid        NOT NULL,
    sequence_no  bigint      NOT NULL,
    event_type   varchar(32) NOT NULL,
    safe_payload jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_agent_events_sequence UNIQUE (tenant_id, job_id, sequence_no),
    CONSTRAINT ck_agent_events_sequence CHECK (sequence_no >= 1),
    CONSTRAINT fk_agent_events_job FOREIGN KEY (tenant_id, job_id) REFERENCES agent_jobs (tenant_id, id) ON DELETE CASCADE
);

CREATE TABLE approval_requests (
    id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id                uuid        NOT NULL REFERENCES tenants (id),
    resource_type            varchar(20) NOT NULL,
    resource_id              uuid        NOT NULL,
    -- the approval is bound to this exact resource version / content hash
    resource_version         bigint      NOT NULL,
    content_hash             char(64),
    -- NULL only for imported demo requests of employees without a login account
    requested_by             uuid,
    approver_id              uuid        NOT NULL,
    status                   varchar(16) NOT NULL DEFAULT 'PENDING',
    decision_reason          varchar(500),
    decision_idempotency_key uuid,
    expires_at               timestamptz NOT NULL,
    decision_at              timestamptz,
    version                  bigint      NOT NULL DEFAULT 0,
    created_at               timestamptz NOT NULL DEFAULT now(),
    updated_at               timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_approval_requests_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_approval_requests_type CHECK (resource_type IN ('LEAVE_REQUEST', 'REPORT')),
    CONSTRAINT ck_approval_requests_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    -- separation of duties: nobody approves their own request
    CONSTRAINT ck_approval_requests_sod CHECK (requested_by IS NULL OR approver_id <> requested_by),
    CONSTRAINT ck_approval_requests_decided CHECK ((status = 'PENDING') = (decision_at IS NULL)),
    CONSTRAINT fk_approval_requests_requester FOREIGN KEY (tenant_id, requested_by) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_approval_requests_approver FOREIGN KEY (tenant_id, approver_id) REFERENCES users (tenant_id, id)
);
-- at most one open approval per resource
CREATE UNIQUE INDEX uq_approval_requests_pending ON approval_requests (tenant_id, resource_type, resource_id)
    WHERE status = 'PENDING';
CREATE INDEX ix_approval_requests_approver ON approval_requests (tenant_id, approver_id, status);

CREATE FUNCTION approval_requests_same_tenant() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.resource_type = 'LEAVE_REQUEST' THEN
        PERFORM 1 FROM leave_requests WHERE id = NEW.resource_id AND tenant_id = NEW.tenant_id;
    ELSE
        PERFORM 1 FROM reports WHERE id = NEW.resource_id AND tenant_id = NEW.tenant_id;
    END IF;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'approval resource does not belong to tenant' USING ERRCODE = '23503';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_approval_requests_tenant
    BEFORE INSERT OR UPDATE OF tenant_id, resource_type, resource_id ON approval_requests
    FOR EACH ROW EXECUTE FUNCTION approval_requests_same_tenant();

CREATE TABLE outbox_events (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    event_type      varchar(40) NOT NULL,
    aggregate_type  varchar(30) NOT NULL,
    aggregate_id    uuid        NOT NULL,
    payload         jsonb       NOT NULL,
    delivery_status varchar(16) NOT NULL DEFAULT 'PENDING',
    attempt_count   integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error_code varchar(64),
    created_at      timestamptz NOT NULL DEFAULT now(),
    delivered_at    timestamptz,
    CONSTRAINT uq_outbox_events_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_outbox_events_status CHECK (delivery_status IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'FAILED', 'DEAD_LETTER')),
    CONSTRAINT ck_outbox_events_attempts CHECK (attempt_count BETWEEN 0 AND 5)
);
CREATE INDEX ix_outbox_events_due ON outbox_events (next_attempt_at) WHERE delivery_status IN ('PENDING', 'FAILED');

CREATE TABLE notifications (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     uuid         NOT NULL REFERENCES tenants (id),
    recipient_id  uuid         NOT NULL,
    event_id      uuid         NOT NULL,
    type          varchar(40)  NOT NULL,
    resource_type varchar(20),
    resource_id   uuid         NOT NULL,
    title         varchar(200) NOT NULL,
    read_at       timestamptz,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_notifications_tenant_id UNIQUE (tenant_id, id),
    -- the same outbox event creates at most one notification per recipient (duplicate webhook delivery)
    CONSTRAINT uq_notifications_event UNIQUE (tenant_id, recipient_id, event_id),
    CONSTRAINT fk_notifications_recipient FOREIGN KEY (tenant_id, recipient_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_notifications_event FOREIGN KEY (tenant_id, event_id) REFERENCES outbox_events (tenant_id, id)
);
CREATE INDEX ix_notifications_recipient ON notifications (tenant_id, recipient_id, created_at DESC);

-- Business write idempotency: same key + same payload returns the stored result,
-- same key + different payload is a 409.
CREATE TABLE idempotency_records (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    actor_id        uuid        NOT NULL,
    scope           varchar(40) NOT NULL,
    idempotency_key uuid        NOT NULL,
    request_hash    char(64)    NOT NULL,
    resource_id     uuid,
    response_json   jsonb       NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_idempotency_records UNIQUE (tenant_id, actor_id, scope, idempotency_key),
    CONSTRAINT fk_idempotency_records_actor FOREIGN KEY (tenant_id, actor_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE
);
