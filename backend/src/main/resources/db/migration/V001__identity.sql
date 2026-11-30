-- V001 Identity: tenants, users, roles, groups, revoked tokens.
-- Conventions for every migration:
--   * UUID primary keys, timestamps stored as timestamptz (UTC), leave dates as DATE.
--   * Every tenant-scoped table has tenant_id and UNIQUE (tenant_id, id); every reference between tenant-scoped
--     tables is a composite foreign key (tenant_id, x_id) so rows of different tenants can never be linked.
--   * Flyway runs as the schema owner (DB_MIGRATION_USER). The runtime role ${app_role} only receives DML
--     privileges through the default privileges below (no DDL, no ownership; review item L16).

ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ${app_role};
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO ${app_role};
GRANT USAGE ON SCHEMA public TO ${app_role};

CREATE TABLE tenants (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    code               varchar(20)  NOT NULL,
    name               varchar(120) NOT NULL,
    industry           varchar(120),
    timezone           varchar(64)  NOT NULL DEFAULT 'Asia/Hong_Kong',
    status             varchar(16)  NOT NULL DEFAULT 'ACTIVE',
    permission_version bigint       NOT NULL DEFAULT 1,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_tenants_code UNIQUE (code),
    CONSTRAINT ck_tenants_code CHECK (code ~ '^[a-z][a-z0-9-]{1,19}$'),
    CONSTRAINT ck_tenants_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE TABLE users (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     uuid         NOT NULL REFERENCES tenants (id),
    username      varchar(50)  NOT NULL,
    password_hash varchar(100) NOT NULL,
    display_name  varchar(120) NOT NULL,
    enabled       boolean      NOT NULL DEFAULT true,
    version       bigint       NOT NULL DEFAULT 0,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    updated_at    timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_users_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_users_username UNIQUE (tenant_id, username),
    -- usernames are stored normalised (lower case) so uniqueness is case-insensitive
    CONSTRAINT ck_users_username CHECK (username ~ '^[a-z0-9._-]{3,50}$'),
    CONSTRAINT ck_users_hash CHECK (password_hash LIKE '$2%')
);

CREATE TABLE roles (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid        NOT NULL REFERENCES tenants (id),
    code       varchar(32) NOT NULL,
    name       varchar(80) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_roles_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_roles_code UNIQUE (tenant_id, code),
    CONSTRAINT ck_roles_code CHECK (code IN ('EMPLOYEE', 'MANAGER', 'HR', 'HR_MANAGER', 'ADMIN', 'REPORT_SCHEDULER'))
);

CREATE TABLE user_roles (
    tenant_id  uuid        NOT NULL,
    user_id    uuid        NOT NULL,
    role_id    uuid        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, user_id, role_id),
    CONSTRAINT fk_user_roles_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_user_roles_role FOREIGN KEY (tenant_id, role_id) REFERENCES roles (tenant_id, id) ON DELETE CASCADE
);

CREATE TABLE groups (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid         NOT NULL REFERENCES tenants (id),
    name       varchar(100) NOT NULL,
    version    bigint       NOT NULL DEFAULT 0,
    created_at timestamptz  NOT NULL DEFAULT now(),
    updated_at timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_groups_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT ck_groups_name CHECK (length(btrim(name)) BETWEEN 1 AND 100)
);
CREATE UNIQUE INDEX uq_groups_name ON groups (tenant_id, lower(name));

CREATE TABLE group_members (
    tenant_id  uuid        NOT NULL,
    group_id   uuid        NOT NULL,
    user_id    uuid        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, group_id, user_id),
    CONSTRAINT fk_group_members_group FOREIGN KEY (tenant_id, group_id) REFERENCES groups (tenant_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_group_members_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE
);
CREATE INDEX ix_group_members_user ON group_members (tenant_id, user_id);

-- Logout: the jti of a revoked access token is rejected until the token would have expired anyway.
CREATE TABLE revoked_tokens (
    jti        uuid PRIMARY KEY,
    tenant_id  uuid        NOT NULL,
    user_id    uuid        NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_revoked_tokens_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id) ON DELETE CASCADE
);
CREATE INDEX ix_revoked_tokens_expiry ON revoked_tokens (expires_at);
