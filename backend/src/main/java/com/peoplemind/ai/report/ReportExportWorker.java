package com.peoplemind.ai.report;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.knowledge.FileStorage;
import com.peoplemind.ai.report.MetricSnapshotService.Snapshot;
import com.peoplemind.ai.report.ReportRepository.ApprovalRow;
import com.peoplemind.ai.report.ReportRepository.ReportRow;
import com.peoplemind.ai.report.ReportRepository.VersionRow;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Java-owned REPORT_EXPORT worker: renders the published version to PDF,
 * stores it under the tenant prefix and records its sha256. Same lease pattern as the ingestion worker
 * ({@code FOR UPDATE SKIP LOCKED}, lease token on every state change, at most 3 attempts with back-off). The
 * export only reads the immutable snapshot and the validated summary; it never calls a model.
 */
@Component
public class ReportExportWorker {

    private static final Logger log = LoggerFactory.getLogger(ReportExportWorker.class);
    static final int LEASE_SECONDS = 300;

    private final JdbcClient jdbc;
    private final ReportRepository reports;
    private final MetricSnapshotService snapshots;
    private final ReportPdfRenderer renderer;
    private final FileStorage storage;
    private final AuditService audit;
    private final BusinessClock businessClock;
    private final TransactionTemplate tx;
    private final boolean enabled;

    public ReportExportWorker(JdbcClient jdbc, ReportRepository reports, MetricSnapshotService snapshots,
            ReportPdfRenderer renderer, FileStorage storage, AuditService audit, BusinessClock businessClock,
            PlatformTransactionManager txManager, @Value("${peoplemind.report-export.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.reports = reports;
        this.snapshots = snapshots;
        this.renderer = renderer;
        this.storage = storage;
        this.audit = audit;
        this.businessClock = businessClock;
        this.tx = new TransactionTemplate(txManager);
        this.enabled = enabled;
    }

    record Claim(UUID jobId, UUID tenantId, UUID reportId, UUID versionId, UUID leaseToken, int attempt,
            int maxAttempts) {
    }

    @Scheduled(initialDelayString = "${peoplemind.report-export.initial-delay-ms:5000}",
            fixedDelayString = "${peoplemind.report-export.poll-ms:3000}")
    public void poll() {
        if (!enabled) {
            return;
        }
        try {
            expireExhaustedLeases();
            for (int i = 0; i < 10; i++) {
                Optional<Claim> claim = claim();
                if (claim.isEmpty()) {
                    return;
                }
                process(claim.get());
            }
        } catch (RuntimeException e) {
            log.warn("report export poll failed: {}", e.getClass().getName());
        }
    }

    /** Runs queued exports until none is due (tests use this to wait deterministically). */
    public int drain() {
        int n = 0;
        Optional<Claim> claim;
        while ((claim = claim()).isPresent()) {
            process(claim.get());
            n++;
        }
        return n;
    }

    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                UPDATE agent_jobs SET status = 'RUNNING', lease_token = :token,
                       lease_until = now() + make_interval(secs => :lease), heartbeat_at = now(),
                       attempt_count = attempt_count + 1, started_at = coalesce(started_at, now()),
                       execution_version = execution_version + 1, updated_at = now(), version = version + 1
                 WHERE id = (SELECT id FROM agent_jobs
                              WHERE job_type = 'REPORT_EXPORT' AND attempt_count < max_attempts
                                AND ((status = 'QUEUED' AND available_at <= now())
                                     OR (status = 'RUNNING' AND lease_until < now()))
                              ORDER BY available_at, created_at
                              LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, tenant_id, input_json ->> 'reportId' AS report_id,
                          input_json ->> 'reportVersionId' AS version_id, attempt_count, max_attempts
                """).param("token", token).param("lease", LEASE_SECONDS)
                .query((rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        UUID.fromString(rs.getString("report_id")), UUID.fromString(rs.getString("version_id")), token,
                        rs.getInt("attempt_count"), rs.getInt("max_attempts")))
                .optional();
    }

    void expireExhaustedLeases() {
        jdbc.sql("""
                UPDATE agent_jobs SET status = 'FAILED', error_code = 'LEASE_EXPIRED', lease_token = NULL,
                       lease_until = NULL, completed_at = now(), updated_at = now(), version = version + 1
                 WHERE job_type = 'REPORT_EXPORT' AND status = 'RUNNING' AND lease_until < now()
                   AND attempt_count >= max_attempts
                """).update();
    }

    void process(Claim c) {
        try {
            Optional<ReportRow> report = reports.find(c.tenantId(), c.reportId(), false);
            Optional<VersionRow> version = reports.version(c.tenantId(), c.versionId());
            if (report.isEmpty() || version.isEmpty() || !"PUBLISHED".equals(report.get().status())
                    || version.get().publishedAt() == null || !version.get().reportId().equals(c.reportId())) {
                finish(c, "FAILED", "REPORT_NOT_PUBLISHED");
                return;
            }
            VersionRow v = version.get();
            if (v.pdfStorageKey() != null) {
                // a previous attempt stored and recorded it already
                finish(c, "SUCCEEDED", null);
                return;
            }
            byte[] pdf = renderer.render(input(report.get(), v));
            String sha = CanonicalJson.sha256Bytes(pdf);
            String key = storage.store(c.tenantId(), pdf);
            Boolean attached = tx.execute(s -> {
                if (!ownsLease(c)) {
                    return false;
                }
                boolean ok = reports.attachPdf(c.tenantId(), v.id(), key, sha);
                finishInTx(c, "SUCCEEDED", null);
                audit.record(AuditEntry.system(c.tenantId(), "REPORT_EXPORT", "REPORT", c.reportId(),
                        Map.of("versionNumber", v.versionNumber(), "pdfSha256", sha, "bytes", pdf.length,
                                "attached", ok)));
                return ok;
            });
            if (!Boolean.TRUE.equals(attached)) {
                storage.delete(key);
            }
        } catch (RuntimeException e) {
            log.warn("report export failed jobId={} type={}", c.jobId(), e.getClass().getSimpleName());
            retryOrFail(c);
        }
    }

    ReportPdfRenderer.Input input(ReportRow r, VersionRow v) {
        Snapshot snap = snapshots.load(r.tenantId(), v.metricSnapshotId())
                .orElseThrow(() -> new IllegalStateException("snapshot missing"));
        String scopeName = r.scopeId() == null ? reports.tenantName(r.tenantId())
                : reports.departmentName(r.tenantId(), r.scopeId()).orElse("");
        JsonNode summary = CanonicalJson.MAPPER.readTree(v.summaryJson());
        if (!ReportAgentService.contentHash(snap.checksum(), summary).equals(v.contentHash())) {
            throw new IllegalStateException("report content hash mismatch"); // fail closed: no PDF of altered content
        }
        ReportSummaryValidator.Rendered rendered = ReportSummaryValidator.render(summary,
                ReportFacts.of(snap.metrics(), scopeName));
        String approver = reports.latestApproval(r.tenantId(), r.id(), false)
                .filter(a -> "APPROVED".equals(a.status())).map(ApprovalRow::approverDisplayName).orElse("-");
        // the PDF is shared with every viewer of the published report, whose document permissions differ:
        // it names no knowledge document, only how many were used (titles are in the ACL-filtered web view)
        long documents = reports.sources(r.tenantId(), v.id()).stream()
                .filter(s -> s.documentId() != null).map(ReportRepository.SourceRow::documentId).distinct().count();
        java.util.List<String> sources = documents == 0 ? java.util.List.of()
                : java.util.List.of("知識庫政策文件 %d 份（標題見報告頁面，按閱讀權限顯示） %d knowledge-base document(s);"
                        .formatted(documents, documents) + " titles are listed in the report view per permission");
        return new ReportPdfRenderer.Input(reports.tenantName(r.tenantId()), scopeName, r.period(),
                v.versionNumber(), snap.metrics(), rendered, sources, approver, v.publishedAt(), snap.checksum(),
                v.contentHash(), businessClock.zone());
    }

    private boolean ownsLease(Claim c) {
        return jdbc.sql("""
                SELECT id FROM agent_jobs WHERE id = :id AND lease_token = :token AND status = 'RUNNING' FOR UPDATE
                """).param("id", c.jobId()).param("token", c.leaseToken()).query(UUID.class).optional().isPresent();
    }

    private void finish(Claim c, String status, String errorCode) {
        tx.executeWithoutResult(s -> finishInTx(c, status, errorCode));
    }

    private void finishInTx(Claim c, String status, String errorCode) {
        jdbc.sql("""
                UPDATE agent_jobs SET status = :s, error_code = :e, lease_token = NULL, lease_until = NULL,
                       completed_at = now(), updated_at = now(), version = version + 1
                 WHERE id = :id AND lease_token = :token AND status = 'RUNNING'
                """).param("s", status).param("e", errorCode).param("id", c.jobId()).param("token", c.leaseToken())
                .update();
    }

    private void retryOrFail(Claim c) {
        if (c.attempt() >= c.maxAttempts()) {
            finish(c, "FAILED", "REPORT_EXPORT_FAILED");
            return;
        }
        int delay = c.attempt() == 1 ? 5 : 30;
        jdbc.sql("""
                UPDATE agent_jobs SET status = 'QUEUED', lease_token = NULL, lease_until = NULL,
                       available_at = now() + make_interval(secs => :d), updated_at = now(), version = version + 1
                 WHERE id = :id AND lease_token = :token AND status = 'RUNNING'
                """).param("d", delay).param("id", c.jobId()).param("token", c.leaseToken()).update();
    }
}
