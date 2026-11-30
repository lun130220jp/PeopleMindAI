-- PeopleMind AI: one PostgreSQL instance, three isolated databases.
-- Runs once on an empty data volume via docker-entrypoint-initdb.d.
-- Each service receives a dedicated non-superuser role. Passwords come from the
-- container environment (\getenv requires psql 15+); nothing is hard-coded.
--
-- The business database separates duties:
--   DB_MIGRATION_USER  owns the database and its schema objects; used only by Flyway at startup.
--   DB_USER            runtime role of the backend: CONNECT + the DML grants issued by the migrations
--                      (no DDL, no UPDATE/DELETE on audit_logs, no access to flyway_schema_history).

\getenv app_db      DB_NAME
\getenv app_user    DB_USER
\getenv app_pw      DB_PASSWORD
\getenv mig_user    DB_MIGRATION_USER
\getenv mig_pw      DB_MIGRATION_PASSWORD
\getenv agent_db    AGENT_DB_NAME
\getenv agent_user  AGENT_DB_USER
\getenv agent_pw    AGENT_DB_PASSWORD
\getenv n8n_db      N8N_DB_NAME
\getenv n8n_user    N8N_DB_USER
\getenv n8n_pw      N8N_DB_PASSWORD

CREATE ROLE :"mig_user"   LOGIN PASSWORD :'mig_pw'   NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE :"app_user"   LOGIN PASSWORD :'app_pw'   NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT;
CREATE ROLE :"agent_user" LOGIN PASSWORD :'agent_pw' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE :"n8n_user"   LOGIN PASSWORD :'n8n_pw'   NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE DATABASE :"app_db"   OWNER :"mig_user"   ENCODING 'UTF8' TEMPLATE template0;
CREATE DATABASE :"agent_db" OWNER :"agent_user" ENCODING 'UTF8' TEMPLATE template0;
CREATE DATABASE :"n8n_db"   OWNER :"n8n_user"   ENCODING 'UTF8' TEMPLATE template0;

-- No cross-database access: revoke the default PUBLIC CONNECT privilege.
REVOKE CONNECT ON DATABASE :"app_db"   FROM PUBLIC;
REVOKE CONNECT ON DATABASE :"agent_db" FROM PUBLIC;
REVOKE CONNECT ON DATABASE :"n8n_db"   FROM PUBLIC;
GRANT  CONNECT ON DATABASE :"app_db"   TO :"mig_user", :"app_user";
GRANT  CONNECT ON DATABASE :"agent_db" TO :"agent_user";
GRANT  CONNECT ON DATABASE :"n8n_db"   TO :"n8n_user";

-- Application roles cannot open the maintenance databases either (superuser access is unaffected).
REVOKE CONNECT ON DATABASE postgres  FROM PUBLIC;
REVOKE CONNECT ON DATABASE template1 FROM PUBLIC;

-- The runtime role cannot create objects in the business database (PostgreSQL 15+ already revokes CREATE on
-- schema public from PUBLIC; the schema belongs to the database owner, i.e. the migration role).
\connect :"app_db"
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO :"app_user";
