-- V004 HR domain: departments, employees, leave policy, holidays, balances, requests.

-- btree_gist is a trusted extension (PostgreSQL 13+): the database owner may create it without superuser.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE departments (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           uuid        NOT NULL REFERENCES tenants (id),
    code                varchar(16) NOT NULL,
    name                varchar(80) NOT NULL,
    manager_employee_id uuid,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_departments_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_departments_code UNIQUE (tenant_id, code)
);

CREATE TABLE employees (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid         NOT NULL REFERENCES tenants (id),
    user_id          uuid,
    employee_no      varchar(20)  NOT NULL,
    full_name        varchar(120) NOT NULL,
    department_id    uuid         NOT NULL,
    manager_id       uuid,
    hire_date        date         NOT NULL,
    termination_date date,
    status           varchar(16)  NOT NULL DEFAULT 'ACTIVE',
    version          bigint       NOT NULL DEFAULT 0,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_employees_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_employees_no UNIQUE (tenant_id, employee_no),
    CONSTRAINT uq_employees_user UNIQUE (tenant_id, user_id),
    CONSTRAINT ck_employees_status CHECK (status IN ('ACTIVE', 'TERMINATED')),
    CONSTRAINT ck_employees_dates CHECK (termination_date IS NULL OR termination_date >= hire_date),
    CONSTRAINT ck_employees_terminated CHECK (status <> 'TERMINATED' OR termination_date IS NOT NULL),
    CONSTRAINT ck_employees_not_own_manager CHECK (manager_id IS NULL OR manager_id <> id),
    CONSTRAINT fk_employees_user FOREIGN KEY (tenant_id, user_id) REFERENCES users (tenant_id, id),
    CONSTRAINT fk_employees_department FOREIGN KEY (tenant_id, department_id) REFERENCES departments (tenant_id, id),
    CONSTRAINT fk_employees_manager FOREIGN KEY (tenant_id, manager_id) REFERENCES employees (tenant_id, id)
);
CREATE INDEX ix_employees_department ON employees (tenant_id, department_id);
CREATE INDEX ix_employees_manager ON employees (tenant_id, manager_id);

ALTER TABLE departments
    ADD CONSTRAINT fk_departments_manager FOREIGN KEY (tenant_id, manager_employee_id)
        REFERENCES employees (tenant_id, id) DEFERRABLE INITIALLY DEFERRED;

-- Annual leave entitlement tiers: completed years of service at 1 January of the leave year.
CREATE TABLE leave_policies (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             uuid        NOT NULL REFERENCES tenants (id),
    leave_type            varchar(16) NOT NULL DEFAULT 'ANNUAL',
    base_days             integer     NOT NULL,
    three_year_days       integer     NOT NULL,
    five_year_days        integer     NOT NULL,
    max_days_per_request  integer     NOT NULL DEFAULT 10,
    created_at            timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_leave_policies UNIQUE (tenant_id, leave_type),
    CONSTRAINT ck_leave_policies_type CHECK (leave_type = 'ANNUAL'),
    CONSTRAINT ck_leave_policies_days CHECK (base_days >= 0 AND three_year_days >= base_days AND five_year_days >= three_year_days),
    CONSTRAINT ck_leave_policies_max CHECK (max_days_per_request BETWEEN 1 AND 30)
);

CREATE TABLE business_holidays (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid         NOT NULL REFERENCES tenants (id),
    holiday_date date         NOT NULL,
    name         varchar(120) NOT NULL,
    created_at   timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_business_holidays UNIQUE (tenant_id, holiday_date)
);

CREATE TABLE leave_balances (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid        NOT NULL REFERENCES tenants (id),
    employee_id      uuid        NOT NULL,
    year             integer     NOT NULL,
    entitlement_days integer     NOT NULL,
    approved_days    integer     NOT NULL DEFAULT 0,
    reserved_days    integer     NOT NULL DEFAULT 0,
    version          bigint      NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_leave_balances_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_leave_balances_employee_year UNIQUE (tenant_id, employee_id, year),
    CONSTRAINT ck_leave_balances_year CHECK (year BETWEEN 2020 AND 2100),
    -- available = entitlement - approved - reserved can never become negative
    CONSTRAINT ck_leave_balances_non_negative CHECK (
        entitlement_days >= 0 AND approved_days >= 0 AND reserved_days >= 0
        AND approved_days + reserved_days <= entitlement_days),
    CONSTRAINT fk_leave_balances_employee FOREIGN KEY (tenant_id, employee_id) REFERENCES employees (tenant_id, id)
);

CREATE TABLE leave_requests (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    employee_id     uuid        NOT NULL,
    manager_id      uuid,
    leave_type      varchar(16) NOT NULL DEFAULT 'ANNUAL',
    start_date      date        NOT NULL,
    end_date        date        NOT NULL,
    working_days    integer     NOT NULL,
    status          varchar(20) NOT NULL DEFAULT 'DRAFT',
    idempotency_key uuid,
    decision_reason varchar(500),
    agent_job_id    uuid,
    created_by      uuid,
    version         bigint      NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    submitted_at    timestamptz,
    decided_at      timestamptz,
    CONSTRAINT uq_leave_requests_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uq_leave_requests_idempotency UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_leave_requests_type CHECK (leave_type = 'ANNUAL'),
    CONSTRAINT ck_leave_requests_dates CHECK (start_date <= end_date),
    CONSTRAINT ck_leave_requests_same_year CHECK (extract(YEAR FROM start_date) = extract(YEAR FROM end_date)),
    CONSTRAINT ck_leave_requests_days CHECK (working_days BETWEEN 1 AND 30),
    CONSTRAINT ck_leave_requests_status CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'CANCELLED')),
    -- a submitted request always has an approver and an idempotency key
    CONSTRAINT ck_leave_requests_submitted CHECK (
        status IN ('DRAFT', 'CANCELLED') OR (manager_id IS NOT NULL AND idempotency_key IS NOT NULL)),
    CONSTRAINT ck_leave_requests_manager CHECK (manager_id IS NULL OR manager_id <> employee_id),
    CONSTRAINT fk_leave_requests_employee FOREIGN KEY (tenant_id, employee_id) REFERENCES employees (tenant_id, id),
    CONSTRAINT fk_leave_requests_manager FOREIGN KEY (tenant_id, manager_id) REFERENCES employees (tenant_id, id),
    CONSTRAINT fk_leave_requests_creator FOREIGN KEY (tenant_id, created_by) REFERENCES users (tenant_id, id),
    -- no overlapping PENDING / APPROVED leave for the same employee, even under concurrent submissions
    CONSTRAINT ex_leave_requests_overlap EXCLUDE USING gist (
        tenant_id WITH =, employee_id WITH =, daterange(start_date, end_date, '[]') WITH &&)
        WHERE (status IN ('PENDING_APPROVAL', 'APPROVED'))
);
CREATE INDEX ix_leave_requests_employee ON leave_requests (tenant_id, employee_id, status);
CREATE INDEX ix_leave_requests_dates ON leave_requests (tenant_id, start_date, end_date) WHERE status = 'APPROVED';
