-- V010 Memory provenance.
-- An assistant answer may restate facts it saw only through conversation memory. context_refs_json records the
-- (document, version) of every source that reached the answer prompt through memory, transitively, so the answer
-- is hidden and excluded from memory as soon as any of them is no longer readable or no longer active.
-- Identifiers only, never source text.
ALTER TABLE messages ADD COLUMN context_refs_json jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE messages ADD CONSTRAINT ck_messages_context_refs_array CHECK (jsonb_typeof(context_refs_json) = 'array');
