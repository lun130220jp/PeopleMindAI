package com.peoplemind.ai.report;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.hr.AgentLeaveService.Reconciled;
import com.peoplemind.ai.hr.AgentLeaveService.SuspendOutcome;
import com.peoplemind.ai.hr.AgentLeaveService.SuspendResult;
import com.peoplemind.ai.identity.IdentityRepository;
import com.peoplemind.ai.job.AgentEventService;
import com.peoplemind.ai.job.AgentJobRepository;
import com.peoplemind.ai.job.AgentJobRepository.JobRow;
import com.peoplemind.ai.job.JobStatus;
import com.peoplemind.ai.job.JobType;
import com.peoplemind.ai.outbox.OutboxService;
import com.peoplemind.ai.permission.AccessEvaluator.Permission;
import com.peoplemind.ai.permission.PermissionService;
import com.peoplemind.ai.report.MetricSnapshotService.Snapshot;
import com.peoplemind.ai.report.ReportMetrics.MetricSet;
import com.peoplemind.ai.report.ReportRepository.ApprovalRow;
import com.peoplemind.ai.report.ReportRepository.ReportRow;
import com.peoplemind.ai.report.ReportRepository.SourceRow;
import com.peoplemind.ai.report.ReportRepository.VersionRow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * The Report Agent's side of the backend (ADR-018): the three report MCP tools, the REPORT_APPROVAL
 * pause, the FINALIZE_REPORT controlled action and the reconciliation of failed report jobs.
 *
 * <p>Invariants: every number of a report comes from an immutable, checksummed SQL snapshot bound to the job; the
 * writer's summary is stored only after deterministic validation; a report is published only by the resumed job of
 * the creator after an independent HR Manager (never the creator, never a service principal, never the model)
 * approved exactly the stored version; and a report never stays "in progress" next to a failed job.
 */
@Service
public class ReportAgentService {

    private static final Logger log = LoggerFactory.getLogger(ReportAgentService.class);

    static final Duration APPROVAL_TTL = Duration.ofDays(7);
    static final List<String> LIVE = List.of("QUEUED", "GENERATING", "VALIDATING", "WAITING_APPROVAL");
    static final int MAX_VERSIONS = 20;

    private final ReportRepository reports;
    private final ReportAccess access;
    private final ReportMetricsService metrics;
    private final MetricSnapshotService snapshots;
    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final IdentityRepository identities;
    private final PermissionService permissions;
    private final AuditService audit;
    private final OutboxService outbox;
    private final ContractSchemas schemas;
    private final BusinessClock businessClock;
    private final Clock clock;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public ReportAgentService(ReportRepository reports, ReportAccess access, ReportMetricsService metrics,
            MetricSnapshotService snapshots, AgentJobRepository jobs, AgentEventService events,
            IdentityRepository identities, PermissionService permissions, AuditService audit, OutboxService outbox,
            ContractSchemas schemas, BusinessClock businessClock, Clock clock, JdbcClient jdbc,
            PlatformTransactionManager txManager) {
        this.reports = reports;
        this.access = access;
        this.metrics = metrics;
        this.snapshots = snapshots;
        this.jobs = jobs;
        this.events = events;
        this.identities = identities;
        this.permissions = permissions;
        this.audit = audit;
        this.outbox = outbox;
        this.schemas = schemas;
        this.businessClock = businessClock;
        this.clock = clock;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    // ---------------------------------------------------------------------------------------------------------
    // 1. MCP get_department_statistics: SQL metrics -> immutable snapshot bound to the job's report
    // ---------------------------------------------------------------------------------------------------------

    public Map<String, Object> statistics(CurrentUser actor, JobRow job, JsonNode args) {
        YearMonth period = ReportAccess.completedPeriod(args.path("period").asString(""), businessClock.today());
        UUID departmentId = args.hasNonNull("departmentId")
                ? UUID.fromString(args.path("departmentId").asString()) : null;
        String intent = intent(job);
        ReportRow report = tx.execute(s -> bindReport(actor, job, intent, period.toString(), departmentId));
        Snapshot snap = tx.execute(s -> {
            Optional<Snapshot> existing = jobSnapshot(job.tenantId(), job.id(), report.period(), report.scopeId());
            if (existing.isPresent()) {
                return existing.get(); // a resumed / retried run reuses the numbers it already reported
            }
            return null;
        });
        if (snap == null) {
            MetricSet m = metrics.compute(job.tenantId(), period, departmentId);
            snap = tx.execute(s -> {
                // the metrics were computed outside any lock: lock the report again, then re-check its state and
                // whether a concurrent call of the same job (e.g. a stale lease) already stored a snapshot
                ReportRow locked = reports.find(job.tenantId(), report.id(), true)
                        .orElseThrow(ApiException::notFound);
                if (!List.of("QUEUED", "GENERATING", "VALIDATING").contains(locked.status())) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE",
                            "The report is no longer being drafted");
                }
                Optional<Snapshot> raced = jobSnapshot(job.tenantId(), job.id(), report.period(), report.scopeId());
                if (raced.isPresent()) {
                    return raced.get();
                }
                Snapshot created = snapshots.create(job.tenantId(), actor.userId(), job.id(), m);
                reports.transition(job.tenantId(), report.id(), List.of("QUEUED"), "GENERATING", null);
                audit.record(new AuditEntry(job.tenantId(), actor.userId(), "AGENT", "REPORT_METRICS_SNAPSHOT",
                        "REPORT", report.id(), "SUCCESS", null, Map.of("metricSnapshotId", created.id().toString(),
                                "period", report.period(), "scopeType", report.scopeType(),
                                "agentJobId", job.id().toString())));
                return created;
            });
        }
        String scopeName = scopeName(job.tenantId(), report.scopeId());
        ReportFacts facts = ReportFacts.of(snap.metrics(), scopeName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metricSnapshotId", snap.id().toString());
        out.put("checksum", snap.checksum());
        out.put("period", snap.metrics().period());
        out.put("comparisonPeriod", snap.metrics().comparisonPeriod());
        out.put("scope", scope(report.scopeId(), scopeName));
        out.put("metrics", snap.metricsJson());
        List<Map<String, Object>> list = new ArrayList<>();
        facts.all().forEach((key, f) -> {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("key", key);
            fact.put("display", f.rendered().length() > 120 ? f.rendered().substring(0, 120) : f.rendered());
            fact.put("value", f.value());
            fact.put("numeric", f.numeric());
            list.add(fact);
        });
        out.put("facts", list);
        return out;
    }

    /**
     * The report of this job, locked. A job created by the Reports API or the scheduler carries its report; a
     * chat job (REPORT_GENERATION without reportParameters) creates its report on the first statistics call -
     * after the same generate permission check the API uses. A job is bound to one period and scope for life.
     */
    private ReportRow bindReport(CurrentUser actor, JobRow job, String intent, String period, UUID departmentId) {
        Optional<ReportRow> bound = reports.ofJob(job.tenantId(), job.id(), true);
        if (bound.isPresent()) {
            ReportRow r = bound.get();
            if (!r.period().equals(period) || !Objects.equals(r.scopeId(), departmentId)) {
                throw scopeMismatch();
            }
            if (!List.of("QUEUED", "GENERATING", "VALIDATING").contains(r.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The report is no longer being drafted");
            }
            access.requireGenerate(actor, r.scopeId());
            return r;
        }
        if (!"REPORT_GENERATION".equals(intent)) {
            throw scopeMismatch(); // a status question never creates a report
        }
        access.requireGenerate(actor, departmentId);
        if (departmentId != null && reports.departmentName(job.tenantId(), departmentId).isEmpty()) {
            throw ApiException.notFound();
        }
        UUID id = UUID.randomUUID();
        reports.insert(id, job.tenantId(), actor.userId(), reports.templateId(), period, departmentId, "QUEUED",
                job.id(), "CHAT");
        audit.record(new AuditEntry(job.tenantId(), actor.userId(), "AGENT", "REPORT_CREATE", "REPORT", id,
                "SUCCESS", null, Map.of("origin", "CHAT", "period", period,
                        "scopeType", departmentId == null ? "TENANT" : "DEPARTMENT", "agentJobId", job.id().toString())));
        return reports.find(job.tenantId(), id, true).orElseThrow();
    }

    private Optional<Snapshot> jobSnapshot(UUID tenantId, UUID jobId, String period, UUID departmentId) {
        Optional<UUID> id = jdbc.sql("""
                SELECT id FROM metric_snapshots
                 WHERE tenant_id = :t AND agent_job_id = :j AND period = :p AND scope_id IS NOT DISTINCT FROM :d
                 ORDER BY generated_at DESC, id LIMIT 1
                """).param("t", tenantId).param("j", jobId).param("p", period).param("d", departmentId)
                .query(UUID.class).optional();
        return id.flatMap(x -> loadSnapshot(tenantId, x));
    }

    private Optional<Snapshot> loadSnapshot(UUID tenantId, UUID id) {
        try {
            return snapshots.load(tenantId, id);
        } catch (IllegalStateException e) {
            log.error("metric snapshot {} failed its checksum verification", id);
            throw new ApiException(HttpStatus.CONFLICT, "SNAPSHOT_INTEGRITY_FAILED",
                    "The stored metrics failed their integrity check");
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // 2. MCP get_report_status
    // ---------------------------------------------------------------------------------------------------------

    public Map<String, Object> status(CurrentUser actor, JsonNode args) {
        UUID id = UUID.fromString(args.path("reportId").asString());
        return tx.execute(s -> {
            ReportRow r = reports.find(actor.tenantId(), id, false).filter(x -> access.mayView(actor, x))
                    .orElseThrow(ApiException::notFound);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("reportId", r.id().toString());
            out.put("status", r.status());
            out.put("period", r.period());
            out.put("version", reports.latestVersion(r.tenantId(), r.id()).map(VersionRow::versionNumber).orElse(0));
            out.put("scopeType", r.scopeType());
            out.put("approvalStatus", reports.latestApproval(r.tenantId(), r.id(), false).map(ApprovalRow::status)
                    .orElse(null));
            out.put("failureReason", r.failureReason());
            return out;
        });
    }

    // ---------------------------------------------------------------------------------------------------------
    // 3. MCP prepare_report_draft: validate the writer's summary, store an immutable version (VALIDATING)
    // ---------------------------------------------------------------------------------------------------------

    public Map<String, Object> prepare(CurrentUser actor, JobRow job, JsonNode args) {
        return tx.execute(s -> prepareLocked(actor, job, args));
    }

    private Map<String, Object> prepareLocked(CurrentUser actor, JobRow job, JsonNode args) {
        ReportRow r = reports.ofJob(job.tenantId(), job.id(), true)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "REPORT_NOT_STARTED",
                        "Compute the report statistics first"));
        UUID departmentId = args.hasNonNull("departmentId")
                ? UUID.fromString(args.path("departmentId").asString()) : null;
        if (!r.period().equals(args.path("period").asString("")) || !Objects.equals(r.scopeId(), departmentId)) {
            throw scopeMismatch();
        }
        if (!List.of("GENERATING", "VALIDATING").contains(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The report is no longer being drafted");
        }
        access.requireGenerate(actor, r.scopeId());
        UUID snapshotId = UUID.fromString(args.path("metricSnapshotId").asString());
        Snapshot snap = loadSnapshot(job.tenantId(), snapshotId)
                .filter(x -> job.id().equals(x.agentJobId()) && x.metrics().period().equals(r.period())
                        && Objects.equals(x.metrics().departmentId(), r.scopeId()))
                .orElseThrow(ApiException::notFound);
        JsonNode summary = args.path("summary");
        ReportFacts facts = ReportFacts.of(snap.metrics(), scopeName(job.tenantId(), r.scopeId()));
        Set<String> errors = new LinkedHashSet<>(ReportSummaryValidator.validate(summary, facts));
        List<SourceRow> sources = new ArrayList<>();
        errors.addAll(checkSources(actor, summary.path("sourceRefs"), sources));
        int latest = reports.latestVersion(job.tenantId(), r.id()).map(VersionRow::versionNumber).orElse(0);
        if (latest >= MAX_VERSIONS) {
            errors.add("TOO_MANY_VERSIONS");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reportId", r.id().toString());
        if (!errors.isEmpty()) {
            List<String> codes = errors.stream().limit(40).toList();
            audit.record(new AuditEntry(job.tenantId(), actor.userId(), "AGENT", "REPORT_DRAFT_VALIDATE", "REPORT",
                    r.id(), "DENIED", "REPORT_VALIDATION_FAILED", Map.of("errors", codes,
                            "agentJobId", job.id().toString())));
            out.put("version", 0);
            out.put("contentHash", null);
            out.put("validationResult", Map.of("valid", false, "errors", codes));
            return out;
        }
        String hash = contentHash(snap.checksum(), summary);
        int number = latest + 1;
        UUID versionId = reports.insertVersion(job.tenantId(), r.id(), number, snap.id(), CanonicalJson.write(summary),
                hash);
        reports.insertSource(job.tenantId(), versionId, new SourceRow("METRIC_SNAPSHOT", snap.id(), null, null, null,
                "HR metrics " + r.period()));
        for (SourceRow src : sources) {
            reports.insertSource(job.tenantId(), versionId, src);
        }
        reports.transition(job.tenantId(), r.id(), List.of("GENERATING", "VALIDATING"), "VALIDATING", null);
        audit.record(new AuditEntry(job.tenantId(), actor.userId(), "AGENT", "REPORT_DRAFT_VALIDATE", "REPORT",
                r.id(), "SUCCESS", null, Map.of("versionNumber", number, "contentHash", hash,
                        "metricSnapshotId", snap.id().toString(), "sources", sources.size(),
                        "agentJobId", job.id().toString())));
        out.put("version", number);
        out.put("contentHash", hash);
        out.put("validationResult", Map.of("valid", true, "errors", List.of()));
        return out;
    }

    /** SHA-256 over the canonical {snapshotChecksum, summary}: what the approver approves. */
    static String contentHash(String snapshotChecksum, JsonNode summary) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("snapshotChecksum", snapshotChecksum);
        doc.put("summary", summary);
        return CanonicalJson.sha256(CanonicalJson.write(CanonicalJson.MAPPER.valueToTree(doc)));
    }

    /**
     * A source reference must be a chunk the job owner can read right now, of the document's active version, with
     * a classification the report may carry (at most CONFIDENTIAL). Unreadable documents and missing ones give the
     * same code (no existence oracle).
     */
    List<String> checkSources(CurrentUser actor, JsonNode refs, List<SourceRow> out) {
        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (JsonNode ref : refs) {
            String idx = Integer.toString(i++);
            UUID docId = UUID.fromString(ref.path("documentId").asString());
            UUID versionId = UUID.fromString(ref.path("documentVersionId").asString());
            int chunk = ref.path("chunkIndex").asInt();
            if (!seen.add(versionId + "#" + chunk)) {
                errors.add("SOURCE_DUPLICATE:" + idx);
                continue;
            }
            Optional<Permission> p = permissions.documentPermission(actor, docId);
            if (p.isEmpty() || !p.get().implies(Permission.READ)) {
                errors.add("SOURCE_NOT_PERMITTED:" + idx);
                continue;
            }
            record Src(String title, int versionNumber, String classification) {
            }
            Optional<Src> src = jdbc.sql("""
                    SELECT d.title, v.version_number, v.classification FROM documents d
                      JOIN document_versions v ON v.tenant_id = d.tenant_id AND v.id = d.active_version_id
                      JOIN document_chunks c ON c.tenant_id = v.tenant_id AND c.document_version_id = v.id
                     WHERE d.tenant_id = :t AND d.id = :doc AND v.id = :ver AND c.chunk_index = :chunk
                       AND d.deleted_at IS NULL
                    """).param("t", actor.tenantId()).param("doc", docId).param("ver", versionId)
                    .param("chunk", chunk)
                    .query((rs, n) -> new Src(rs.getString(1), rs.getInt(2), rs.getString(3))).optional();
            if (src.isEmpty()) {
                errors.add("SOURCE_NOT_CURRENT:" + idx);
                continue;
            }
            if (Classification.valueOf(src.get().classification()).atLeast(Classification.RESTRICTED)) {
                errors.add("SOURCE_CLASSIFICATION:" + idx);
                continue;
            }
            String title = src.get().title();
            out.add(new SourceRow("DOCUMENT_CHUNK", versionId, src.get().versionNumber(), docId, chunk,
                    title.length() > 300 ? title.substring(0, 300) : title));
        }
        return errors;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 4. the graph pauses for the independent approver (internal /suspend, fenced)
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Verifies a WAITING_APPROVAL result against the locked report, creates (or reuses) the approval of the latest
     * version and pauses the job. The caller schema-validated the result and checked its shape.
     */
    public SuspendResult suspend(JobRow job, CurrentUser actor, UUID reportId, JsonNode result) {
        return tx.execute(s -> {
            SuspendResult r = suspendLocked(job, actor, reportId, result);
            if (r.violations().isEmpty()) {
                audit.record(new AuditEntry(job.tenantId(), job.actorId(), "AGENT", "AGENT_JOB_SUSPEND", "AGENT_JOB",
                        job.id(), "SUCCESS", null, Map.of("waitFor", "REPORT_APPROVAL", "outcome", r.outcome().name(),
                                "resourceId", reportId.toString())));
            }
            return r;
        });
    }

    private SuspendResult suspendLocked(JobRow job, CurrentUser actor, UUID reportId, JsonNode result) {
        JsonNode data = result.path("data");
        Optional<ReportRow> locked = reports.find(job.tenantId(), reportId, true);
        if (locked.isEmpty() || !job.id().equals(locked.get().agentJobId())) {
            return rejected("FACT_NOT_FOUND");
        }
        ReportRow r = locked.get();
        Optional<VersionRow> version = reports.latestVersion(r.tenantId(), r.id());
        // REJECTED only for the decided-before-suspend path below (the approval of this version was rejected)
        if (version.isEmpty() || !List.of("VALIDATING", "WAITING_APPROVAL", "REJECTED").contains(r.status())) {
            return rejected("REPORT_NOT_READY");
        }
        VersionRow v = version.get();
        if (!r.period().equals(data.path("period").asString("")) || !r.scopeType().equals(data.path("scopeType")
                .asString("")) || data.path("versionNumber").asInt(-1) != v.versionNumber()) {
            return rejected("FACT_MISMATCH");
        }
        if (!access.mayGenerate(actor, r.scopeId())) {
            return rejected("REPORT_NOT_PERMITTED");
        }
        Snapshot snap = loadSnapshot(r.tenantId(), v.metricSnapshotId()).orElse(null);
        if (snap == null || !contentHash(snap.checksum(), schemas.mapper().readTree(v.summaryJson()))
                .equals(v.contentHash())) {
            return rejected("FACT_MISMATCH");
        }
        String pending = schemas.mapper().writeValueAsString(result);
        Optional<ApprovalRow> latest = reports.latestApproval(r.tenantId(), r.id(), true);
        ApprovalRow current = latest.filter(a -> a.resourceVersion() == v.versionNumber()
                && v.contentHash().equals(a.contentHash())).orElse(null);
        if (current != null && List.of("APPROVED", "REJECTED").contains(current.status())) {
            // the approver was faster than the worker (crash-resume): resume at once with the recorded decision
            if (!jobs.suspend(job.id(), job.leaseToken(), job.executionVersion(), JobStatus.WAITING_APPROVAL,
                    "REPORT_APPROVAL", r.id(), current.expiresAt(), pending,
                    schemas.mapper().writeValueAsString(decisionResume(current.id(), current.status())))) {
                throw leaseLost();
            }
            return new SuspendResult(SuspendOutcome.RESUMING, List.of());
        }
        if ("REJECTED".equals(r.status())) {
            return rejected("REPORT_NOT_READY");
        }
        if (current == null || !"PENDING".equals(current.status())) {
            // a pending approval of an older version is superseded by the new version
            latest.filter(a -> "PENDING".equals(a.status()))
                    .ifPresent(a -> reports.closeApproval(r.tenantId(), a.id(), "CANCELLED"));
            Optional<UUID> approver = reports.approverFor(r.tenantId(), r.createdBy());
            if (approver.isEmpty()) {
                reports.transition(r.tenantId(), r.id(), LIVE, "FAILED", "NO_APPROVER");
                audit.record(AuditEntry.system(r.tenantId(), "REPORT_APPROVAL_REQUEST", "REPORT", r.id(),
                        Map.of("outcome", "NO_APPROVER")));
                return rejected("NO_APPROVER");
            }
            OffsetDateTime expires = OffsetDateTime.ofInstant(clock.instant().plus(APPROVAL_TTL), ZoneOffset.UTC);
            UUID approvalId = reports.insertApproval(r.tenantId(), r.id(), v.versionNumber(), v.contentHash(),
                    r.createdBy(), approver.get(), expires);
            current = reports.approval(r.tenantId(), r.id(), approvalId, true).orElseThrow();
            outbox.publish(r.tenantId(), "REPORT_WAITING_APPROVAL", "REPORT", r.id(), Map.of(
                    "recipientUserIds", List.of(approver.get().toString()), "resourceVersion", v.versionNumber()));
            audit.record(new AuditEntry(r.tenantId(), job.actorId(), "AGENT", "REPORT_APPROVAL_REQUEST", "REPORT",
                    r.id(), "SUCCESS", null, Map.of("approvalId", approvalId.toString(),
                            "versionNumber", v.versionNumber(), "approverId", approver.get().toString())));
        }
        if (!"WAITING_APPROVAL".equals(r.status())) {
            reports.transition(r.tenantId(), r.id(), List.of("VALIDATING"), "WAITING_APPROVAL", null);
        }
        if (!jobs.suspend(job.id(), job.leaseToken(), job.executionVersion(), JobStatus.WAITING_APPROVAL,
                "REPORT_APPROVAL", r.id(), current.expiresAt(), pending, null)) {
            throw leaseLost();
        }
        events.append(job.tenantId(), job.id(), "approval_required", approvalEvent(r, v.versionNumber(), current));
        return new SuspendResult(SuspendOutcome.WAITING, List.of());
    }

    /**
     * Resume payload of a decided report approval. The publish key is derived from the approval id, so every
     * resume of the same decision - and a replayed finalize call - uses the same key (publish exactly once).
     */
    public static Map<String, Object> decisionResume(UUID approvalId, String decision) {
        Map<String, Object> resume = new LinkedHashMap<>();
        resume.put("kind", "REPORT_DECISION");
        resume.put("approvalId", approvalId.toString());
        resume.put("decision", decision);
        resume.put("idempotencyKey", "APPROVED".equals(decision) ? publishKey(approvalId).toString() : null);
        return resume;
    }

    static UUID publishKey(UUID approvalId) {
        return UUID.nameUUIDFromBytes(("REPORT_PUBLISH:" + approvalId).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> approvalEvent(ReportRow r, int versionNumber, ApprovalRow a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "REPORT_APPROVAL");
        m.put("resourceId", r.id().toString());
        m.put("approvalId", a.id().toString());
        m.put("summary", "HR 月報 %s（第 %d 版）已通過數字核對，正等待獨立 HR Manager（%s）審批；批准後才會發布。"
                .formatted(r.period(), versionNumber, a.approverDisplayName()));
        m.put("expiresAt", a.expiresAt().withOffsetSameInstant(ZoneOffset.UTC).toInstant().toString());
        return m;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 5. FINALIZE_REPORT (internal, fenced): publish the approved version, queue the PDF export
    // ---------------------------------------------------------------------------------------------------------

    public Map<String, Object> finalizeReport(UUID jobId, UUID leaseToken, long executionVersion, UUID reportId,
            UUID approvalId, UUID idempotencyKey) {
        return tx.execute(s -> finalizeLocked(jobId, leaseToken, executionVersion, reportId, approvalId,
                idempotencyKey));
    }

    private Map<String, Object> finalizeLocked(UUID jobId, UUID leaseToken, long executionVersion, UUID reportId,
            UUID approvalId, UUID idempotencyKey) {
        JobRow job = jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(ReportAgentService::leaseLost);
        JsonNode resume = job.resumeJson() == null ? null : schemas.mapper().readTree(job.resumeJson());
        if (job.jobType() != JobType.REPORT_AGENT || resume == null
                || !"REPORT_DECISION".equals(resume.path("kind").asString(""))
                || !"APPROVED".equals(resume.path("decision").asString(""))
                || !approvalId.toString().equals(resume.path("approvalId").asString(""))
                || !idempotencyKey.toString().equals(resume.path("idempotencyKey").asString(""))
                || !idempotencyKey.equals(publishKey(approvalId))) {
            throw approvalMismatch();
        }
        // lock order reports -> approval_requests -> agent_jobs
        ReportRow r = reports.find(job.tenantId(), reportId, true).filter(x -> job.id().equals(x.agentJobId()))
                .orElseThrow(ApiException::notFound);
        ApprovalRow a = reports.approval(job.tenantId(), r.id(), approvalId, true)
                .filter(x -> "APPROVED".equals(x.status()))
                .orElseThrow(ReportAgentService::approvalMismatch);
        jobs.lock(job.tenantId(), job.id()).orElseThrow(ReportAgentService::leaseLost);
        jobs.findFenced(jobId, leaseToken, executionVersion).orElseThrow(ReportAgentService::leaseLost);
        VersionRow v = reports.latestVersion(r.tenantId(), r.id()).orElseThrow(ReportAgentService::approvalMismatch);
        if (a.resourceVersion() != v.versionNumber() || !v.contentHash().equals(a.contentHash())) {
            throw approvalMismatch();
        }
        if ("PUBLISHED".equals(r.status())) {
            if (idempotencyKey.equals(v.publishIdempotencyKey())) {
                return finalizeResponse(r.id(), v.versionNumber(), true); // replay: published exactly once
            }
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The report is already published");
        }
        if (!"WAITING_APPROVAL".equals(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The report can no longer be published");
        }
        // publication re-checks everything that could have changed during the approval wait (fail closed)
        CurrentUser creator = identities.loadPrincipal(job.actorId(), job.tenantId(), job.id(), null)
                .filter(u -> u.userId().equals(r.createdBy()) && access.mayGenerate(u, r.scopeId()))
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "ACTOR_NOT_AUTHORIZED",
                        "The account is no longer allowed to run this request"));
        Snapshot snap = loadSnapshot(r.tenantId(), v.metricSnapshotId()).orElseThrow(ApiException::notFound);
        JsonNode summary = schemas.mapper().readTree(v.summaryJson());
        if (!contentHash(snap.checksum(), summary).equals(v.contentHash())
                || !checkSources(creator, summary.path("sourceRefs"), new ArrayList<>()).isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "REPORT_SOURCES_CHANGED",
                    "A report source is no longer available to the report owner");
        }
        if (!reports.publishVersion(r.tenantId(), v.id(), idempotencyKey)
                || !reports.transition(r.tenantId(), r.id(), List.of("WAITING_APPROVAL"), "PUBLISHED", null)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The report can no longer be published");
        }
        UUID exportJob = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO agent_jobs (id, tenant_id, actor_id, job_type, status, input_json, max_attempts)
                VALUES (:id, :t, :a, 'REPORT_EXPORT', 'QUEUED',
                        jsonb_build_object('reportId', CAST(:r AS text), 'reportVersionId', CAST(:v AS text)), 3)
                """).param("id", exportJob).param("t", r.tenantId()).param("a", job.actorId())
                .param("r", r.id().toString()).param("v", v.id().toString()).update();
        Set<String> recipients = new LinkedHashSet<>();
        recipients.add(a.approverId().toString());
        if (!reports.isServicePrincipal(r.tenantId(), r.createdBy())) {
            recipients.add(r.createdBy().toString());
        }
        outbox.publish(r.tenantId(), "REPORT_PUBLISHED", "REPORT", r.id(), Map.of(
                "recipientUserIds", List.copyOf(recipients), "resourceVersion", v.versionNumber()));
        audit.record(new AuditEntry(r.tenantId(), job.actorId(), "AGENT", "REPORT_PUBLISH", "REPORT", r.id(),
                "SUCCESS", null, Map.of("versionNumber", v.versionNumber(), "approvalId", a.id().toString(),
                        "approverId", a.approverId().toString(), "exportJobId", exportJob.toString(),
                        "agentJobId", job.id().toString())));
        return finalizeResponse(r.id(), v.versionNumber(), false);
    }

    private static Map<String, Object> finalizeResponse(UUID reportId, int versionNumber, boolean replayed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reportId", reportId.toString());
        m.put("reportVersion", versionNumber);
        m.put("status", "PUBLISHED");
        m.put("replayed", replayed);
        return m;
    }

    // ---------------------------------------------------------------------------------------------------------
    // 6. a report job failed or was cancelled -> report and job must not diverge
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Called right after a terminal failure of any agent job (no-op for jobs without a report). PUBLISHED /
     * REJECTED reports complete the job with a Spring-rendered result; any other live report FAILS (with the
     * job's error code) and its pending approval is cancelled - nothing is ever published without the job.
     */
    public Reconciled reconcileFailedJob(UUID tenantId, UUID jobId, boolean mayRevive) {
        try {
            Reconciled r = tx.execute(s -> reconcileLocked(tenantId, jobId, mayRevive));
            return r == null ? Reconciled.NONE : r;
        } catch (RuntimeException e) {
            log.warn("report job reconciliation failed jobId={} type={}", jobId, e.getClass().getSimpleName());
            return Reconciled.NONE;
        }
    }

    private Reconciled reconcileLocked(UUID tenantId, UUID jobId, boolean mayRevive) {
        Optional<ReportRow> own = reports.ofJob(tenantId, jobId, true);
        if (own.isEmpty()) {
            return Reconciled.NONE;
        }
        ReportRow r = own.get();
        Optional<ApprovalRow> approval = reports.latestApproval(tenantId, r.id(), true);
        JobRow job = jobs.lock(tenantId, jobId).orElse(null);
        if (job == null || job.jobType() != JobType.REPORT_AGENT) {
            return Reconciled.NONE;
        }
        if (job.status() == JobStatus.CANCELLED) {
            cancelLive(r, approval, "JOB_CANCELLED");
            return Reconciled.NONE;
        }
        if (job.status() != JobStatus.FAILED && job.status() != JobStatus.EXPIRED) {
            return Reconciled.NONE;
        }
        if (LIVE.contains(r.status())) {
            String reason = job.errorCode() == null ? "AGENT_JOB_FAILED" : job.errorCode();
            reports.transition(tenantId, r.id(), LIVE, "FAILED", reason.length() > 64 ? reason.substring(0, 64)
                    : reason);
            approval.filter(a -> "PENDING".equals(a.status()))
                    .ifPresent(a -> reports.closeApproval(tenantId, a.id(), "CANCELLED"));
            audit.record(AuditEntry.system(tenantId, "REPORT_RECONCILE", "REPORT", r.id(),
                    Map.of("agentJobId", jobId.toString(), "action", "REPORT_FAILED", "jobErrorCode", reason)));
            return Reconciled.NONE;
        }
        if (mayRevive && List.of("PUBLISHED", "REJECTED").contains(r.status())) {
            int number = reports.latestVersion(tenantId, r.id()).map(VersionRow::versionNumber).orElse(0);
            String json = validResultJson(statusResult(r, number));
            if (json == null || !jobs.completeFailedFromBusinessState(tenantId, jobId, json)) {
                return Reconciled.NONE;
            }
            events.append(tenantId, jobId, "completed", completed(jobId, "SUCCEEDED"));
            audit.record(AuditEntry.system(tenantId, "REPORT_RECONCILE", "AGENT_JOB", jobId,
                    Map.of("reportId", r.id().toString(), "action", "COMPLETED_FROM_BUSINESS_STATE",
                            "jobErrorCode", String.valueOf(job.errorCode()))));
            return Reconciled.COMPLETED;
        }
        return Reconciled.NONE;
    }

    /** Ends a live report whose job was cancelled; must run with the report locked (cancel / reconcile). */
    public void cancelLive(ReportRow r, Optional<ApprovalRow> approval, String reason) {
        if (!LIVE.contains(r.status())) {
            return;
        }
        reports.transition(r.tenantId(), r.id(), LIVE, "CANCELLED", reason);
        approval.filter(a -> "PENDING".equals(a.status()))
                .ifPresent(a -> reports.closeApproval(r.tenantId(), a.id(), "CANCELLED"));
        audit.record(AuditEntry.system(r.tenantId(), "REPORT_RECONCILE", "REPORT", r.id(),
                Map.of("action", "REPORT_CANCELLED", "reason", reason)));
    }

    /** Safety net: reports still live although their job ended (a crash between the two commits). */
    @Scheduled(fixedDelayString = "${peoplemind.agent.recovery-interval-millis:15000}",
            initialDelayString = "${peoplemind.agent.recovery-interval-millis:15000}")
    public void reconcileSweep() {
        reconcileStranded(60);
    }

    private final Map<UUID, Instant> sweepCoolDown = new java.util.concurrent.ConcurrentHashMap<>();

    public int reconcileStranded(int settleSeconds) {
        record Stranded(UUID tenantId, UUID jobId, String errorCode) {
        }
        List<Stranded> stranded = jdbc.sql("""
                SELECT j.tenant_id, j.id, j.error_code FROM reports r
                  JOIN agent_jobs j ON j.tenant_id = r.tenant_id AND j.id = r.agent_job_id
                 WHERE j.job_type = 'REPORT_AGENT'
                   AND ((j.status IN ('FAILED', 'EXPIRED', 'CANCELLED')
                         AND r.status IN ('QUEUED', 'GENERATING', 'VALIDATING', 'WAITING_APPROVAL'))
                        OR (j.status IN ('FAILED', 'EXPIRED') AND r.status IN ('PUBLISHED', 'REJECTED')
                            AND j.error_code IS DISTINCT FROM 'ACTOR_NOT_AUTHORIZED'))
                   AND COALESCE(j.completed_at, j.updated_at) <= now() - make_interval(secs => :settle)
                   AND COALESCE(j.completed_at, j.updated_at) > now() - interval '30 days'
                 ORDER BY COALESCE(j.completed_at, j.updated_at) DESC LIMIT 100
                """).param("settle", settleSeconds)
                .query((rs, n) -> new Stranded(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3))).list();
        int done = 0;
        Instant now = Instant.now();
        sweepCoolDown.values().removeIf(until -> until.isBefore(now));
        for (Stranded st : stranded) {
            if (sweepCoolDown.containsKey(st.jobId())) {
                continue;
            }
            reconcileFailedJob(st.tenantId(), st.jobId(), !"ACTOR_NOT_AUTHORIZED".equals(st.errorCode()));
            sweepCoolDown.put(st.jobId(), now.plus(Duration.ofHours(1)));
            done++;
        }
        return done;
    }

    /** TEST-ONLY: lets an integration test end the 1 h cool-down without waiting. */
    void clearSweepCoolDownForTest() {
        sweepCoolDown.clear();
    }

    // ---------------------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------------------

    private String validResultJson(Map<String, Object> result) {
        JsonNode node = schemas.mapper().valueToTree(result);
        if (!schemas.validateAgentResult(node).isEmpty()) {
            return null;
        }
        return schemas.mapper().writeValueAsString(node);
    }

    /** Spring-rendered COMPLETED result of a report job (same wording as the agent's report_graph.py). */
    static Map<String, Object> statusResult(ReportRow r, int versionNumber) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "REPORT_STATUS");
        data.put("reportId", r.id().toString());
        data.put("status", r.status());
        data.put("period", r.period());
        data.put("scopeType", r.scopeType());
        data.put("versionNumber", versionNumber);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", "1.2");
        m.put("intent", "REPORT_GENERATION");
        m.put("status", "COMPLETED");
        m.put("message", decisionMessage(r.status(), r.period(), versionNumber));
        m.put("data", data);
        m.put("citations", List.of());
        m.put("requiresApproval", false);
        m.put("warnings", List.of());
        return m;
    }

    /** Same wording as decision_message in agent-service app/graphs/report_graph.py. */
    static String decisionMessage(String status, String period, int versionNumber) {
        return "PUBLISHED".equals(status)
                ? "HR 月報 %s（第 %d 版）已獲獨立 HR Manager 批准並發布，PDF 匯出已排程。".formatted(period, versionNumber)
                : "HR 月報 %s（第 %d 版）已被 HR Manager 拒絕，報告不會發布。".formatted(period, versionNumber);
    }

    String scopeName(UUID tenantId, UUID departmentId) {
        String name = departmentId == null ? reports.tenantName(tenantId)
                : reports.departmentName(tenantId, departmentId).orElseThrow(ApiException::notFound);
        return name.length() > 120 ? name.substring(0, 120) : name;
    }

    static Map<String, Object> scope(UUID departmentId, String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", departmentId == null ? "TENANT" : "DEPARTMENT");
        m.put("departmentId", departmentId == null ? null : departmentId.toString());
        m.put("name", name);
        return m;
    }

    private String intent(JobRow job) {
        return schemas.mapper().readTree(job.inputJson()).path("intent").asString("");
    }

    private static SuspendResult rejected(String violation) {
        return new SuspendResult(SuspendOutcome.ENDED, List.of(violation));
    }

    static Map<String, Object> completed(UUID jobId, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("resultRef", "agent-job:" + jobId);
        m.put("jobId", jobId.toString());
        m.put("outcome", outcome);
        return m;
    }

    static ApiException scopeMismatch() {
        return new ApiException(HttpStatus.FORBIDDEN, "REPORT_SCOPE_MISMATCH",
                "This job is bound to another report period or scope");
    }

    static ApiException approvalMismatch() {
        return new ApiException(HttpStatus.CONFLICT, "APPROVAL_MISMATCH",
                "This execution has no matching approval for the report version");
    }

    static ApiException leaseLost() {
        return new ApiException(HttpStatus.CONFLICT, "LEASE_LOST",
                "This execution no longer owns the job (lease expired, cancelled or superseded)");
    }
}
