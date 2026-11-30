-- V011 Agent runtime.
-- * claimed_at: start of the current execution (max active run time is measured from here)
-- * tool_call_count / model_call_count: per-execution budgets enforced server-side 
-- * event_seq: per-job monotonic SSE sequence allocator (UPDATE ... RETURNING is atomic)
-- * result_json: the schema- and business-validated AgentResult (contracts/agent-result.schema.json); never
--   prompts, raw tool payloads or chain-of-thought

ALTER TABLE agent_jobs
    ADD COLUMN claimed_at       timestamptz,
    ADD COLUMN tool_call_count  integer NOT NULL DEFAULT 0,
    ADD COLUMN model_call_count integer NOT NULL DEFAULT 0,
    ADD COLUMN event_seq        bigint  NOT NULL DEFAULT 0,
    ADD COLUMN result_json      jsonb,
    ADD COLUMN trace_id         char(32),
    ADD CONSTRAINT ck_agent_jobs_budgets CHECK (tool_call_count >= 0 AND model_call_count >= 0 AND event_seq >= 0),
    -- a RUNNING agent job always holds a lease and no other agent job does (fencing invariant); the Java-owned
    -- ingestion jobs keep their own lease handling (IngestionWorker)
    ADD CONSTRAINT ck_agent_jobs_lease CHECK (job_type NOT IN ('HR_AGENT', 'REPORT_AGENT')
        OR (status = 'RUNNING') = (lease_token IS NOT NULL AND lease_until IS NOT NULL)),
    ADD CONSTRAINT ck_agent_jobs_result CHECK (result_json IS NULL OR status = 'SUCCEEDED');

-- active-job cap per user (AgentJobService) and the user's job list
CREATE INDEX ix_agent_jobs_actor_active ON agent_jobs (tenant_id, actor_id, status)
    WHERE job_type IN ('HR_AGENT', 'REPORT_AGENT') AND status IN ('QUEUED', 'RUNNING', 'RESUMING', 'WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL');

ALTER TABLE agent_events
    ADD CONSTRAINT ck_agent_events_type CHECK (event_type IN ('request_started', 'tool_started', 'tool_completed',
        'approval_required', 'usage', 'completed', 'error'));
