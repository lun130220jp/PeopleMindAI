-- V002 Permissions: generic access grants for knowledge bases and documents.
-- resource_id / principal_id are polymorphic, so a composite FK is not possible. The equivalent database
-- constraint is the trigger trg_access_grants_tenant (created in V003 once the resource tables exist), which
-- rejects grants whose resource or principal belongs to another tenant.

CREATE TABLE access_grants (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id      uuid        NOT NULL REFERENCES tenants (id),
    resource_type  varchar(20) NOT NULL,
    resource_id    uuid        NOT NULL,
    principal_type varchar(20) NOT NULL,
    principal_id   uuid        NOT NULL,
    permission     varchar(10) NOT NULL,
    created_by     uuid,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_access_grants_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_access_grants_grant UNIQUE (tenant_id, resource_type, resource_id, principal_type, principal_id, permission),
    CONSTRAINT ck_access_grants_resource CHECK (resource_type IN ('KNOWLEDGE_BASE', 'DOCUMENT')),
    CONSTRAINT ck_access_grants_principal CHECK (principal_type IN ('USER', 'ROLE', 'GROUP', 'TENANT_MEMBER')),
    CONSTRAINT ck_access_grants_permission CHECK (permission IN ('READ', 'WRITE', 'MANAGE')),
    -- TENANT_MEMBER grants always point at the owning tenant itself
    CONSTRAINT ck_access_grants_tenant_member CHECK (principal_type <> 'TENANT_MEMBER' OR principal_id = tenant_id),
    CONSTRAINT fk_access_grants_creator FOREIGN KEY (tenant_id, created_by) REFERENCES users (tenant_id, id)
);
CREATE INDEX ix_access_grants_resource ON access_grants (tenant_id, resource_type, resource_id);
CREATE INDEX ix_access_grants_principal ON access_grants (tenant_id, principal_type, principal_id);
