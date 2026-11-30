-- V012 HR leave agent.
-- * pending_result_json: the verified AgentResult of a paused job (draft waiting for confirmation / request waiting
--   for the manager). The final result stays in result_json (SUCCEEDED only, V011 ck_agent_jobs_result).
-- * wait_kind / wait_resource_id / wait_expires_at: what a WAITING_* job waits for and until when (at most 7 days;
--   the waiting time is never part of the active-run timeout, which is measured from claimed_at).
-- * resume_json: the human decision handed to the next claim (contracts/agent-job.schema.json resume). It is
--   kept until the job pauses again or ends, so a crash after the resume replays the same decision.

ALTER TABLE agent_jobs
    ADD COLUMN pending_result_json jsonb,
    ADD COLUMN wait_kind           varchar(20),
    ADD COLUMN wait_resource_id    uuid,
    ADD COLUMN wait_expires_at     timestamptz,
    ADD COLUMN resume_json         jsonb,
    ADD CONSTRAINT ck_agent_jobs_wait_kind CHECK (wait_kind IS NULL OR wait_kind IN ('USER_CONFIRMATION', 'MANAGER_APPROVAL')),
    -- a waiting job always knows what it waits for and when that expires; no other job does
    ADD CONSTRAINT ck_agent_jobs_waiting CHECK (
        (status IN ('WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL'))
            = (wait_kind IS NOT NULL AND wait_resource_id IS NOT NULL AND wait_expires_at IS NOT NULL)),
    ADD CONSTRAINT ck_agent_jobs_wait_status CHECK (
        wait_kind IS NULL
            OR (wait_kind = 'USER_CONFIRMATION' AND status = 'WAITING_USER_CONFIRMATION')
            OR (wait_kind = 'MANAGER_APPROVAL' AND status = 'WAITING_APPROVAL')),
    ADD CONSTRAINT ck_agent_jobs_pending_result CHECK (pending_result_json IS NULL
        OR status IN ('WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL', 'RESUMING', 'QUEUED', 'RUNNING'));

-- confirmation expiry sweep
CREATE INDEX ix_agent_jobs_wait_expiry ON agent_jobs (wait_expires_at)
    WHERE status IN ('WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL');

-- one agent draft per job: prepare_leave_draft is idempotent across retries and checkpoint resumes
CREATE UNIQUE INDEX uq_leave_requests_agent_job ON leave_requests (tenant_id, agent_job_id)
    WHERE agent_job_id IS NOT NULL;

-- The employee's explicit confirmation of an agent draft . approval_requests cannot hold it: its
-- separation-of-duties constraint forbids requester = approver, and this is not a manager approval. The row is
-- bound to the exact draft version and a SHA-256 hash of its content; the SUBMIT_LEAVE controlled action
-- re-checks both before anything is reserved.
CREATE TABLE job_confirmations (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid        NOT NULL REFERENCES tenants (id),
    job_id           uuid        NOT NULL,
    actor_id         uuid        NOT NULL,
    resource_type    varchar(20) NOT NULL,
    resource_id      uuid        NOT NULL,
    resource_version bigint      NOT NULL,
    content_hash     char(64)    NOT NULL,
    idempotency_key  uuid        NOT NULL,
    consumed_at      timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_job_confirmations_tenant_id UNIQUE (tenant_id, id),
    -- one confirmation per paused job
    CONSTRAINT uq_job_confirmations_job UNIQUE (tenant_id, job_id),
    CONSTRAINT ck_job_confirmations_type CHECK (resource_type IN ('LEAVE_REQUEST')),
    CONSTRAINT fk_job_confirmations_job FOREIGN KEY (tenant_id, job_id) REFERENCES agent_jobs (tenant_id, id)
        ON DELETE CASCADE,
    CONSTRAINT fk_job_confirmations_actor FOREIGN KEY (tenant_id, actor_id) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_job_confirmations_resource FOREIGN KEY (tenant_id, resource_id) REFERENCES leave_requests (tenant_id, id)
);
