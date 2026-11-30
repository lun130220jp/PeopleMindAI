package com.peoplemind.ai.report;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL of the report aggregate (V005 / V014). Every statement filters by tenant_id. Lock order of the
 * report paths (ADR-018): reports -> approval_requests -> agent_jobs, the same order as the leave paths use for
 * their own resource, so a report decision, a finalize call and a cancellation cannot deadlock.
 */
@Repository
public class ReportRepository {

    public static final String TEMPLATE = "HR_MONTHLY";
    public static final java.util.Set<String> STATUSES = java.util.Set.of("QUEUED", "GENERATING", "VALIDATING",
            "WAITING_APPROVAL", "PUBLISHED", "FAILED", "REJECTED", "CANCELLED");

    private final JdbcClient jdbc;

    public ReportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record ReportRow(UUID id, UUID tenantId, UUID createdBy, UUID templateId, String templateCode,
            String period, String scopeType, UUID scopeId, String status, UUID agentJobId, String origin,
            String failureReason, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record VersionRow(UUID id, UUID reportId, int versionNumber, UUID metricSnapshotId, String summaryJson,
            String contentHash, String pdfStorageKey, String pdfSha256, String classification,
            OffsetDateTime publishedAt, UUID publishIdempotencyKey, OffsetDateTime createdAt) {
    }

    public record SourceRow(String sourceType, UUID sourceId, Integer sourceVersion, UUID documentId,
            Integer chunkIndex, String title) {
    }

    public record ApprovalRow(UUID id, UUID approverId, UUID requestedBy, String status, long version,
            long resourceVersion, String contentHash, OffsetDateTime expiresAt, OffsetDateTime decisionAt,
            UUID decisionIdempotencyKey, String approverDisplayName) {
    }

    private static final String COLUMNS = """
            r.id, r.tenant_id, r.created_by, r.template_id, t.code AS template_code, r.period, r.scope_type,
            r.scope_id, r.status, r.agent_job_id, r.origin, r.failure_reason, r.version, r.created_at, r.updated_at
            """;

    private static ReportRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ReportRow(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getObject("created_by", UUID.class), rs.getObject("template_id", UUID.class),
                rs.getString("template_code"), rs.getString("period"), rs.getString("scope_type"),
                rs.getObject("scope_id", UUID.class), rs.getString("status"), rs.getObject("agent_job_id", UUID.class),
                rs.getString("origin"), rs.getString("failure_reason"), rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
    }

    public UUID templateId() {
        return jdbc.sql("SELECT id FROM report_templates WHERE code = :c ORDER BY schema_version DESC LIMIT 1")
                .param("c", TEMPLATE).query(UUID.class).single();
    }

    public void insert(UUID id, UUID tenantId, UUID createdBy, UUID templateId, String period, UUID departmentId,
            String status, UUID agentJobId, String origin) {
        jdbc.sql("""
                INSERT INTO reports (id, tenant_id, created_by, template_id, period, scope_type, scope_id, status,
                                     agent_job_id, origin)
                VALUES (:id, :t, :u, :tpl, :p, :st, :sid, :status, :job, :origin)
                """).param("id", id).param("t", tenantId).param("u", createdBy).param("tpl", templateId)
                .param("p", period).param("st", departmentId == null ? "TENANT" : "DEPARTMENT")
                .param("sid", departmentId).param("status", status).param("job", agentJobId).param("origin", origin)
                .update();
    }

    public Optional<ReportRow> find(UUID tenantId, UUID id, boolean forUpdate) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reports r JOIN report_templates t ON t.id = r.template_id"
                        + " WHERE r.tenant_id = :t AND r.id = :id" + (forUpdate ? " FOR UPDATE OF r" : ""))
                .param("t", tenantId).param("id", id).query((rs, n) -> map(rs)).optional();
    }

    public Optional<ReportRow> ofJob(UUID tenantId, UUID jobId, boolean forUpdate) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reports r JOIN report_templates t ON t.id = r.template_id"
                        + " WHERE r.tenant_id = :t AND r.agent_job_id = :j" + (forUpdate ? " FOR UPDATE OF r" : ""))
                .param("t", tenantId).param("j", jobId).query((rs, n) -> map(rs)).optional();
    }

    /** The live scheduled report of a tenant and period (uq_reports_scheduled), if any. */
    public Optional<ReportRow> liveScheduled(UUID tenantId, UUID templateId, String period) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reports r JOIN report_templates t ON t.id = r.template_id"
                        + " WHERE r.tenant_id = :t AND r.template_id = :tpl AND r.period = :p AND r.origin = 'SCHEDULE'"
                        + " AND r.status NOT IN ('FAILED', 'REJECTED', 'CANCELLED')")
                .param("t", tenantId).param("tpl", templateId).param("p", period)
                .query((rs, n) -> map(rs)).optional();
    }

    /** Conditional status change; false when the report is not in one of the expected states. */
    public boolean transition(UUID tenantId, UUID id, List<String> expected, String next, String failureReason) {
        return jdbc.sql("""
                UPDATE reports SET status = :next, failure_reason = :reason, updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status IN (:expected)
                """).param("next", next).param("reason", failureReason).param("t", tenantId).param("id", id)
                .param("expected", expected).update() == 1;
    }

    public void bindJob(UUID tenantId, UUID id, UUID jobId) {
        jdbc.sql("UPDATE reports SET agent_job_id = :j, updated_at = now() WHERE tenant_id = :t AND id = :id")
                .param("j", jobId).param("t", tenantId).param("id", id).update();
    }

    private static final String VERSION_COLUMNS = """
            id, report_id, version_number, metric_snapshot_id, summary_json::text AS summary_json, content_hash,
            pdf_storage_key, pdf_sha256, classification, published_at, publish_idempotency_key, created_at
            """;

    private static VersionRow mapVersion(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new VersionRow(rs.getObject("id", UUID.class), rs.getObject("report_id", UUID.class),
                rs.getInt("version_number"), rs.getObject("metric_snapshot_id", UUID.class),
                rs.getString("summary_json"), rs.getString("content_hash"), rs.getString("pdf_storage_key"),
                rs.getString("pdf_sha256"), rs.getString("classification"),
                rs.getObject("published_at", OffsetDateTime.class), rs.getObject("publish_idempotency_key", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    public Optional<VersionRow> latestVersion(UUID tenantId, UUID reportId) {
        return jdbc.sql("SELECT " + VERSION_COLUMNS + """
                 FROM report_versions WHERE tenant_id = :t AND report_id = :r ORDER BY version_number DESC LIMIT 1
                """).param("t", tenantId).param("r", reportId).query((rs, n) -> mapVersion(rs)).optional();
    }

    public Optional<VersionRow> version(UUID tenantId, UUID versionId) {
        return jdbc.sql("SELECT " + VERSION_COLUMNS + " FROM report_versions WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", versionId).query((rs, n) -> mapVersion(rs)).optional();
    }

    public UUID insertVersion(UUID tenantId, UUID reportId, int number, UUID snapshotId, String summaryJson,
            String contentHash) {
        return jdbc.sql("""
                INSERT INTO report_versions (tenant_id, report_id, version_number, metric_snapshot_id, summary_json,
                                             content_hash, classification)
                VALUES (:t, :r, :n, :s, CAST(:sum AS jsonb), :h, 'CONFIDENTIAL') RETURNING id
                """).param("t", tenantId).param("r", reportId).param("n", number).param("s", snapshotId)
                .param("sum", summaryJson).param("h", contentHash).query(UUID.class).single();
    }

    public void insertSource(UUID tenantId, UUID versionId, SourceRow s) {
        jdbc.sql("""
                INSERT INTO report_sources (tenant_id, report_version_id, source_type, source_id, source_version,
                                            document_id, chunk_index, title)
                VALUES (:t, :v, :type, :sid, :sv, :doc, :chunk, :title)
                """).param("t", tenantId).param("v", versionId).param("type", s.sourceType())
                .param("sid", s.sourceId()).param("sv", s.sourceVersion()).param("doc", s.documentId())
                .param("chunk", s.chunkIndex()).param("title", s.title()).update();
    }

    public List<SourceRow> sources(UUID tenantId, UUID versionId) {
        return jdbc.sql("""
                SELECT source_type, source_id, source_version, document_id, chunk_index, title FROM report_sources
                 WHERE tenant_id = :t AND report_version_id = :v ORDER BY created_at, id
                """).param("t", tenantId).param("v", versionId)
                .query((rs, n) -> new SourceRow(rs.getString(1), rs.getObject(2, UUID.class),
                        (Integer) rs.getObject(3), rs.getObject(4, UUID.class), (Integer) rs.getObject(5),
                        rs.getString(6)))
                .list();
    }

    public boolean publishVersion(UUID tenantId, UUID versionId, UUID idempotencyKey) {
        return jdbc.sql("""
                UPDATE report_versions SET published_at = now(), publish_idempotency_key = :k
                 WHERE tenant_id = :t AND id = :id AND published_at IS NULL
                """).param("k", idempotencyKey).param("t", tenantId).param("id", versionId).update() == 1;
    }

    public boolean attachPdf(UUID tenantId, UUID versionId, String storageKey, String sha256) {
        return jdbc.sql("""
                UPDATE report_versions SET pdf_storage_key = :k, pdf_sha256 = :h, pdf_generated_at = now()
                 WHERE tenant_id = :t AND id = :id AND published_at IS NOT NULL AND pdf_storage_key IS NULL
                """).param("k", storageKey).param("h", sha256).param("t", tenantId).param("id", versionId)
                .update() == 1;
    }

    private static final String APPROVAL_COLUMNS = """
            a.id, a.approver_id, a.requested_by, a.status, a.version, a.resource_version, a.content_hash, a.expires_at,
            a.decision_at, a.decision_idempotency_key, u.display_name AS approver_name
            """;

    private static ApprovalRow mapApproval(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ApprovalRow(rs.getObject("id", UUID.class), rs.getObject("approver_id", UUID.class),
                rs.getObject("requested_by", UUID.class), rs.getString("status"), rs.getLong("version"),
                rs.getLong("resource_version"), rs.getString("content_hash"),
                rs.getObject("expires_at", OffsetDateTime.class), rs.getObject("decision_at", OffsetDateTime.class),
                rs.getObject("decision_idempotency_key", UUID.class), rs.getString("approver_name"));
    }

    /** Latest approval of a report (optionally locked; lock order reports -> approval_requests). */
    public Optional<ApprovalRow> latestApproval(UUID tenantId, UUID reportId, boolean forUpdate) {
        return jdbc.sql("SELECT " + APPROVAL_COLUMNS + """
                 FROM approval_requests a JOIN users u ON u.tenant_id = a.tenant_id AND u.id = a.approver_id
                 WHERE a.tenant_id = :t AND a.resource_type = 'REPORT' AND a.resource_id = :r
                 ORDER BY a.created_at DESC, a.id LIMIT 1""" + (forUpdate ? " FOR UPDATE OF a" : ""))
                .param("t", tenantId).param("r", reportId).query((rs, n) -> mapApproval(rs)).optional();
    }

    /** One approval of one report: bound to the report id, so an approval of another report never matches. */
    public Optional<ApprovalRow> approval(UUID tenantId, UUID reportId, UUID approvalId, boolean forUpdate) {
        return jdbc.sql("SELECT " + APPROVAL_COLUMNS + """
                 FROM approval_requests a JOIN users u ON u.tenant_id = a.tenant_id AND u.id = a.approver_id
                 WHERE a.tenant_id = :t AND a.id = :id AND a.resource_type = 'REPORT' AND a.resource_id = :r"""
                + (forUpdate ? " FOR UPDATE OF a" : ""))
                .param("t", tenantId).param("id", approvalId).param("r", reportId).query((rs, n) -> mapApproval(rs))
                .optional();
    }

    public boolean isApproverOf(UUID tenantId, UUID reportId, UUID userId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM approval_requests WHERE tenant_id = :t AND resource_type = 'REPORT'
                                  AND resource_id = :r AND approver_id = :u
                                  AND status IN ('PENDING', 'APPROVED', 'REJECTED'))
                """).param("t", tenantId).param("r", reportId).param("u", userId).query(Boolean.class).single();
    }

    public UUID insertApproval(UUID tenantId, UUID reportId, int versionNumber, String contentHash, UUID requestedBy,
            UUID approverId, OffsetDateTime expiresAt) {
        return jdbc.sql("""
                INSERT INTO approval_requests (tenant_id, resource_type, resource_id, resource_version, content_hash,
                                               requested_by, approver_id, status, expires_at)
                VALUES (:t, 'REPORT', :r, :v, :h, :req, :appr, 'PENDING', :exp) RETURNING id
                """).param("t", tenantId).param("r", reportId).param("v", versionNumber).param("h", contentHash)
                .param("req", requestedBy).param("appr", approverId).param("exp", expiresAt)
                .query(UUID.class).single();
    }

    public boolean closeApproval(UUID tenantId, UUID approvalId, String status) {
        return jdbc.sql("""
                UPDATE approval_requests SET status = :s, decision_at = now(), updated_at = now(), version = version + 1
                 WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                """).param("s", status).param("t", tenantId).param("id", approvalId).update() == 1;
    }

    /**
     * The independent approver of a report: the first enabled human HR Manager of the tenant (by username) who is
     * not the creator (the creator never approves their own report; ck_approval_requests_sod).
     */
    public Optional<UUID> approverFor(UUID tenantId, UUID creatorId) {
        return jdbc.sql("""
                SELECT u.id FROM users u
                  JOIN user_roles ur ON ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                  JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id AND r.code = 'HR_MANAGER'
                 WHERE u.tenant_id = :t AND u.enabled AND u.principal_type = 'HUMAN' AND u.id <> :creator
                 ORDER BY u.username LIMIT 1
                """).param("t", tenantId).param("creator", creatorId).query(UUID.class).optional();
    }

    /** Departments the employee currently manages. */
    public List<UUID> managedDepartments(UUID tenantId, UUID employeeId) {
        if (employeeId == null) {
            return List.of();
        }
        return jdbc.sql("""
                SELECT d.id FROM departments d JOIN employees e ON e.tenant_id = d.tenant_id
                       AND e.id = d.manager_employee_id AND e.status = 'ACTIVE'
                 WHERE d.tenant_id = :t AND d.manager_employee_id = :e
                """).param("t", tenantId).param("e", employeeId).query(UUID.class).list();
    }

    public boolean isServicePrincipal(UUID tenantId, UUID userId) {
        return jdbc.sql("SELECT principal_type = 'SERVICE' FROM users WHERE tenant_id = :t AND id = :u")
                .param("t", tenantId).param("u", userId).query(Boolean.class).optional().orElse(false);
    }

    public Optional<String> departmentName(UUID tenantId, UUID departmentId) {
        return jdbc.sql("SELECT name FROM departments WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", departmentId).query(String.class).optional();
    }

    public String tenantName(UUID tenantId) {
        return jdbc.sql("SELECT name FROM tenants WHERE id = :t").param("t", tenantId).query(String.class).single();
    }
}
