-- M6 independent review (L6): the evidence of a report version is append-only for the runtime role.
-- V014 already makes metric_snapshots immutable and freezes report_versions content by trigger; here the runtime
-- role also loses DELETE / TRUNCATE on report_versions (the trigger only protected published versions) and on
-- report_sources (V014 revoked UPDATE only). The application never deletes either table.
REVOKE DELETE, TRUNCATE ON report_versions FROM ${app_role};
REVOKE DELETE, TRUNCATE ON report_sources FROM ${app_role};
