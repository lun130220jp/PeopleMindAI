-- V006 Conversation history. Prompt memory is built by the Java Memory Service from these rows.

CREATE TABLE conversations (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          uuid         NOT NULL REFERENCES tenants (id),
    user_id            uuid         NOT NULL,
    title              varchar(200) NOT NULL,
    -- tenants.permission_version at creation; a change invalidates cached context
    permission_version bigint       NOT NULL,
    expires_at         timestamptz  NOT NULL,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_conversations_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_conversations_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE
);
CREATE INDEX ix_conversations_user ON conversations (tenant_id, user_id, updated_at DESC);

CREATE TABLE messages (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid        NOT NULL REFERENCES tenants (id),
    conversation_id  uuid        NOT NULL,
    role             varchar(16) NOT NULL,
    content          text        NOT NULL,
    classification   varchar(16) NOT NULL DEFAULT 'INTERNAL',
    source_refs_json jsonb       NOT NULL DEFAULT '[]'::jsonb,
    created_at       timestamptz NOT NULL DEFAULT now(),
    expires_at       timestamptz NOT NULL,
    CONSTRAINT uq_messages_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_messages_role CHECK (role IN ('USER', 'ASSISTANT')),
    CONSTRAINT ck_messages_classification CHECK (classification IN ('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED')),
    CONSTRAINT ck_messages_length CHECK (length(content) <= 20000),
    CONSTRAINT fk_messages_conversation FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversations (tenant_id, id)
        ON DELETE CASCADE
);
CREATE INDEX ix_messages_conversation ON messages (tenant_id, conversation_id, created_at);
CREATE INDEX ix_messages_expiry ON messages (expires_at);
