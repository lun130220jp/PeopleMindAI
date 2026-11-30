-- Request-bound balance chat has no agent_jobs row. Keep only the verified year as follow-up context;
-- amounts are always re-read from LeaveService, never reused from conversation text.
ALTER TABLE messages ADD COLUMN balance_year integer;
ALTER TABLE messages ADD CONSTRAINT ck_messages_balance_year CHECK (
    balance_year IS NULL OR (balance_year BETWEEN 2020 AND 2100 AND role = 'ASSISTANT'
                             AND classification = 'CONFIDENTIAL')
);
