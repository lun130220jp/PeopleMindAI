-- TEST-ONLY: runtime role for Testcontainers PostgreSQL (mirrors infrastructure/postgres/init-databases.sql).
-- The password is a labelled test value valid only inside the throw-away container.
CREATE ROLE peoplemind_app LOGIN PASSWORD 'test-only-app-role-password';
GRANT CONNECT ON DATABASE peoplemind TO peoplemind_app;
