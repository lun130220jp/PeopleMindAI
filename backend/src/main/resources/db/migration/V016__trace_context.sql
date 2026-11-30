-- V016 Distributed trace context for asynchronous hops.
-- A job is executed by the agent worker and an outbox event is delivered by the dispatcher long after the HTTP
-- request that created it finished. The W3C traceparent of the creating span is stored so that the worker run, its
-- MCP tool calls and the n8n delivery (plus n8n's callback) continue the same trace. Identifiers only: a
-- traceparent is "00-<32 hex trace id>-<16 hex span id>-<2 hex flags>" and carries no user data.
ALTER TABLE agent_jobs
    ADD COLUMN trace_parent varchar(55),
    ADD CONSTRAINT ck_agent_jobs_trace_parent CHECK (trace_parent IS NULL
        OR trace_parent ~ '^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$');
ALTER TABLE outbox_events
    ADD COLUMN trace_parent varchar(55),
    ADD CONSTRAINT ck_outbox_events_trace_parent CHECK (trace_parent IS NULL
        OR trace_parent ~ '^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$');
