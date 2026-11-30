-- V013 Leave policy bound.
-- The agent contracts (leave-draft.schema.json, agent-result.schema.json) cap one request at 10 working days, the
-- demo policy value of spec 4.7. A tenant policy above that would make valid drafts unrepresentable, so the policy
-- bound is tightened to the same value. A separate migration, because V012 was already applied to M5 test
-- environments and Flyway rejects a changed checksum.
ALTER TABLE leave_policies DROP CONSTRAINT ck_leave_policies_max;
ALTER TABLE leave_policies ADD CONSTRAINT ck_leave_policies_max CHECK (max_days_per_request BETWEEN 1 AND 10);
