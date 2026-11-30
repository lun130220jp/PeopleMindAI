package com.peoplemind.ai.report;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.BusinessClock;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.idempotency.IdempotencyService;
import com.peoplemind.ai.common.schema.ContractSchemas;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import com.peoplemind.ai.job.AgentEventService;
import com.peoplemind.ai.job.AgentJobRepository;
import com.peoplemind.ai.job.AgentProperties;
import com.peoplemind.ai.job.JobType;
import com.peoplemind.ai.knowledge.FileStorage;
import com.peoplemind.ai.permission.PermissionService;
import com.peoplemind.ai.report.MetricSnapshotService.Snapshot;
import com.peoplemind.ai.report.ReportRepository.ApprovalRow;
import com.peoplemind.ai.report.ReportRepository.ReportRow;
import com.peoplemind.ai.report.ReportRepository.SourceRow;
import com.peoplemind.ai.report.ReportRepository.VersionRow;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Public report API and the n8n monthly schedule. Creating a
 * report only queues it: the numbers are computed by SQL inside the Report Agent job, the narrative is validated
 * against them, and publication needs an independent HR Manager approval (ADR-018).
 */
@Service
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    public static final String SCHEDULER_USERNAME = "report-scheduler";
    static final String CREATE_SCOPE = "REPORT_CREATE";

    private final ReportRepository reports;
    private final ReportAccess access;
    private final MetricSnapshotService snapshots;
    private final AgentJobRepository jobs;
    private final AgentEventService events;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final AgentProperties props;
    private final ContractSchemas schemas;
    private final BusinessClock businessClock;
    private final PermissionService permissions;
    private final FileStorage storage;
    private final PasswordEncoder encoder;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public ReportService(ReportRepository reports, ReportAccess access, MetricSnapshotService snapshots,
            AgentJobRepository jobs, AgentEventService events, IdempotencyService idempotency, AuditService audit,
            AgentProperties props, ContractSchemas schemas, BusinessClock businessClock, PermissionService permissions,
            FileStorage storage, PasswordEncoder encoder, JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.reports = reports;
        this.access = access;
        this.snapshots = snapshots;
        this.jobs = jobs;
        this.events = events;
        this.idempotency = idempotency;
        this.audit = audit;
        this.props = props;
        this.schemas = schemas;
        this.businessClock = businessClock;
        this.permissions = permissions;
        this.storage = storage;
        this.encoder = encoder;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    public record CreateRequest(String template, String period, UUID departmentId) {
    }

    public record ListItem(UUID id, String templateCode, String period, String status, long version, String scopeType,
            UUID departmentId, String origin, int versionNumber, boolean pdfAvailable, OffsetDateTime createdAt) {
    }

    public record Pdf(String filename, byte[] content) {
    }

    // ---------------------------------------------------------------------------------------------------------
    // create
    // ---------------------------------------------------------------------------------------------------------

    @Transactional
    public Map<String, Object> create(CurrentUser user, CreateRequest body, UUID idempotencyKey, String traceId) {
        if (body == null || !ReportRepository.TEMPLATE.equals(body.template()) || body.period() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "template and period are required",
                    List.of(new ApiException.Violation("template", "INVALID")));
        }
        YearMonth period = ReportAccess.completedPeriod(body.period(), businessClock.today());
        if (!access.mayGenerate(user, body.departmentId())) {
            // independent transaction: the exception below rolls this one back
            audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "REPORT_CREATE", "REPORT", null,
                    "DENIED", "REPORT_NOT_PERMITTED", Map.of("period", period.toString(),
                            "scopeType", body.departmentId() == null ? "TENANT" : "DEPARTMENT")));
            throw ReportAccess.notPermitted();
        }
        if (body.departmentId() != null && reports.departmentName(user.tenantId(), body.departmentId()).isEmpty()) {
            throw ApiException.notFound();
        }
        String requestHash = IdempotencyService.hash(body.template(), period.toString(), body.departmentId());
        // serialise creates of one user (cap + Idempotency-Key cannot be raced; same pattern as agent jobs)
        jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND id = :u FOR UPDATE")
                .param("t", user.tenantId()).param("u", user.userId()).query(UUID.class).optional();
        if (idempotencyKey != null) {
            Optional<Map<String, Object>> replay = idempotency.replay(user.tenantId(), user.userId(), CREATE_SCOPE,
                    idempotencyKey, requestHash);
            if (replay.isPresent()) {
                return replay.get();
            }
        }
        if (jobs.countActive(user.tenantId(), user.userId()) >= props.maxActiveJobsPerUser()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ACTIVE_JOBS",
                    "Too many agent requests are still running; wait for one to finish");
        }
        Map<String, Object> response = createReportJob(user.tenantId(), user.userId(), period.toString(),
                body.departmentId(), "USER", traceId);
        if (idempotencyKey != null) {
            idempotency.save(user.tenantId(), user.userId(), CREATE_SCOPE, idempotencyKey, requestHash,
                    UUID.fromString((String) response.get("reportId")), response);
        }
        return response;
    }

    /** Report row (QUEUED) + its REPORT_AGENT job, in the caller's transaction. */
    private Map<String, Object> createReportJob(UUID tenantId, UUID actorId, String period, UUID departmentId,
            String origin, String traceId) {
        UUID jobId = UUID.randomUUID();
        UUID reportId = UUID.randomUUID();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("reportId", reportId.toString());
        params.put("template", ReportRepository.TEMPLATE);
        params.put("period", period);
        params.put("departmentId", departmentId == null ? null : departmentId.toString());
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("intent", "REPORT_GENERATION");
        input.put("message", "生成 %s HR 月報".formatted(period));
        input.put("conversationId", null);
        input.put("reportParameters", params);
        jobs.insert(jobId, tenantId, actorId, null, JobType.REPORT_AGENT, schemas.mapper().writeValueAsString(input),
                props.maxAttempts(), traceId);
        reports.insert(reportId, tenantId, actorId, reports.templateId(), period, departmentId, "QUEUED", jobId,
                origin);
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("requestId", jobId.toString());
        started.put("traceId", traceId);
        events.append(tenantId, jobId, "request_started", started);
        audit.record(new AuditEntry(tenantId, actorId, "SCHEDULE".equals(origin) ? "SERVICE" : "USER",
                "REPORT_CREATE", "REPORT", reportId, "SUCCESS", null, Map.of("origin", origin, "period", period,
                        "scopeType", departmentId == null ? "TENANT" : "DEPARTMENT", "agentJobId", jobId.toString())));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reportId", reportId.toString());
        response.put("jobId", jobId.toString());
        return response;
    }

    // ---------------------------------------------------------------------------------------------------------
    // n8n WF-03: monthly schedule (previous month, every ACTIVE tenant, idempotent per tenant + period)
    // ---------------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> scheduleMonthly(String traceId) {
        String period = YearMonth.from(businessClock.today()).minusMonths(1).toString();
        List<UUID> tenants = jdbc.sql("SELECT id FROM tenants WHERE status = 'ACTIVE' ORDER BY code")
                .query(UUID.class).list();
        List<Map<String, Object>> out = new ArrayList<>();
        for (UUID tenantId : tenants) {
            Map<String, Object> r;
            try {
                r = tx.execute(s -> scheduleTenant(tenantId, period, traceId));
            } catch (DuplicateKeyException e) {
                // a concurrent trigger created it first (uq_reports_scheduled): report the existing one
                r = tx.execute(s -> existingScheduled(tenantId, period));
            } catch (RuntimeException e) {
                // one tenant's failure must not stop the others; the trigger is idempotent, so a retry is safe
                log.error("monthly report schedule failed for tenant {} type={}", tenantId,
                        e.getClass().getSimpleName());
                r = outcome(tenantId, period, null, null, "ERROR");
            }
            out.add(r);
        }
        log.info("monthly report schedule for {}: {} tenant(s)", period, out.size());
        return out;
    }

    private Map<String, Object> scheduleTenant(UUID tenantId, String period, String traceId) {
        jdbc.sql("SELECT id FROM tenants WHERE id = :t FOR UPDATE").param("t", tenantId).query(UUID.class).single();
        Optional<UUID> scheduler = schedulerPrincipal(tenantId);
        if (scheduler.isEmpty()) {
            return outcome(tenantId, period, null, null, "SCHEDULER_UNAVAILABLE");
        }
        Optional<ReportRow> live = reports.liveScheduled(tenantId, reports.templateId(), period);
        if (live.isPresent()) {
            return outcome(tenantId, period, live.get().id(), live.get().agentJobId(), "EXISTING");
        }
        Map<String, Object> created = createReportJob(tenantId, scheduler.get(), period, null, "SCHEDULE", traceId);
        return outcome(tenantId, period, UUID.fromString((String) created.get("reportId")),
                UUID.fromString((String) created.get("jobId")), "CREATED");
    }

    private Map<String, Object> existingScheduled(UUID tenantId, String period) {
        ReportRow r = reports.liveScheduled(tenantId, reports.templateId(), period).orElse(null);
        return outcome(tenantId, period, r == null ? null : r.id(), r == null ? null : r.agentJobId(),
                r == null ? "SCHEDULER_UNAVAILABLE" : "EXISTING");
    }

    private Map<String, Object> outcome(UUID tenantId, String period, UUID reportId, UUID jobId, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantCode", jdbc.sql("SELECT code FROM tenants WHERE id = :t").param("t", tenantId)
                .query(String.class).single());
        m.put("period", period);
        m.put("status", status);
        m.put("reportId", reportId == null ? null : reportId.toString());
        m.put("jobId", jobId == null ? null : jobId.toString());
        return m;
    }

    /**
     * The tenant's Report Scheduler (a dedicated service principal with tenant-scope HR_MONTHLY generate
     * permission only). Created on first use with an unusable random password - SERVICE principals can never log
     * in - and the REPORT_SCHEDULER role. A disabled scheduler (admin kill switch) or a human account holding the
     * reserved username stops the schedule for that tenant (fail closed).
     */
    private Optional<UUID> schedulerPrincipal(UUID tenantId) {
        record Row(UUID id, String type, boolean enabled) {
        }
        Optional<Row> row = jdbc.sql("""
                SELECT id, principal_type, enabled FROM users WHERE tenant_id = :t AND username = :u
                """).param("t", tenantId).param("u", SCHEDULER_USERNAME)
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3))).optional();
        if (row.isEmpty()) {
            byte[] secret = new byte[32];
            random.nextBytes(secret);
            UUID id = jdbc.sql("""
                    INSERT INTO users (tenant_id, username, password_hash, display_name, principal_type)
                    VALUES (:t, :u, :h, 'Report Scheduler', 'SERVICE') RETURNING id
                    """).param("t", tenantId).param("u", SCHEDULER_USERNAME)
                    .param("h", encoder.encode(HexFormat.of().formatHex(secret))).query(UUID.class).single();
            jdbc.sql("""
                    INSERT INTO user_roles (tenant_id, user_id, role_id)
                    SELECT :t, :u, r.id FROM roles r WHERE r.tenant_id = :t AND r.code = 'REPORT_SCHEDULER'
                    """).param("t", tenantId).param("u", id).update();
            jdbc.sql("UPDATE tenants SET permission_version = permission_version + 1 WHERE id = :t")
                    .param("t", tenantId).update();
            audit.record(AuditEntry.system(tenantId, "SERVICE_PRINCIPAL_CREATE", "USER", id,
                    Map.of("username", SCHEDULER_USERNAME, "roles", List.of(RoleCode.REPORT_SCHEDULER.name()))));
            return Optional.of(id);
        }
        Row r = row.get();
        if (!"SERVICE".equals(r.type()) || !r.enabled()) {
            log.warn("report scheduler of tenant {} is unavailable (type={}, enabled={})", tenantId, r.type(),
                    r.enabled());
            return Optional.empty();
        }
        return Optional.of(r.id());
    }

    // ---------------------------------------------------------------------------------------------------------
    // read
    // ---------------------------------------------------------------------------------------------------------

    public record Department(UUID id, String code, String name) {
    }

    public record Scopes(boolean tenant, List<Department> departments) {
    }

    /** Report scopes the caller may generate (Reports page filter); same rule as {@link ReportAccess#mayGenerate}. */
    @Transactional(readOnly = true)
    public Scopes scopes(CurrentUser user) {
        boolean all = user.has(RoleCode.HR_MANAGER);
        List<UUID> managed = !all && user.has(RoleCode.MANAGER)
                ? reports.managedDepartments(user.tenantId(), user.employeeId()) : List.of();
        if (!all && managed.isEmpty()) {
            return new Scopes(false, List.of());
        }
        var q = jdbc.sql("SELECT id, code, name FROM departments WHERE tenant_id = :t"
                + (all ? "" : " AND id IN (:ids)") + " ORDER BY code").param("t", user.tenantId());
        if (!all) {
            q = q.param("ids", managed);
        }
        return new Scopes(all, q.query((rs, n) -> new Department(rs.getObject("id", UUID.class), rs.getString("code"),
                rs.getString("name"))).list());
    }

    @Transactional(readOnly = true)
    public PageResponse<ListItem> list(CurrentUser user, String period, String status, Integer page, Integer size) {
        int p = PageResponse.clampPage(page);
        int s = PageResponse.clampSize(size);
        List<UUID> managed = user.has(RoleCode.MANAGER)
                ? reports.managedDepartments(user.tenantId(), user.employeeId()) : List.of();
        StringBuilder where = new StringBuilder("""
                 WHERE r.tenant_id = :t AND (r.created_by = :u
                       OR EXISTS (SELECT 1 FROM approval_requests a WHERE a.tenant_id = r.tenant_id
                                     AND a.resource_type = 'REPORT' AND a.resource_id = r.id AND a.approver_id = :u)
                """);
        if (user.has(RoleCode.HR_MANAGER)) {
            where.append(" OR r.status = 'PUBLISHED'");
        } else if (!managed.isEmpty()) {
            where.append(" OR (r.status = 'PUBLISHED' AND r.scope_id IN (:managed))");
        }
        where.append(")");
        if (period != null) {
            where.append(" AND r.period = :period");
        }
        if (status != null) {
            where.append(" AND r.status = :status");
        }
        var count = jdbc.sql("SELECT count(*) FROM reports r" + where).param("t", user.tenantId())
                .param("u", user.userId());
        var items = jdbc.sql("""
                SELECT r.id, t.code, r.period, r.status, r.version, r.scope_type, r.scope_id, r.origin, r.created_at,
                       COALESCE(v.version_number, 0) AS version_number, (v.pdf_storage_key IS NOT NULL) AS pdf
                  FROM reports r JOIN report_templates t ON t.id = r.template_id
                  LEFT JOIN LATERAL (SELECT version_number, pdf_storage_key FROM report_versions rv
                                      WHERE rv.tenant_id = r.tenant_id AND rv.report_id = r.id
                                      ORDER BY version_number DESC LIMIT 1) v ON true
                """ + where + " ORDER BY r.created_at DESC, r.id LIMIT :l OFFSET :o")
                .param("t", user.tenantId()).param("u", user.userId()).param("l", s).param("o", (long) p * s);
        if (!managed.isEmpty() && !user.has(RoleCode.HR_MANAGER)) {
            count = count.param("managed", managed);
            items = items.param("managed", managed);
        }
        if (period != null) {
            count = count.param("period", period);
            items = items.param("period", period);
        }
        if (status != null) {
            count = count.param("status", status);
            items = items.param("status", status);
        }
        long total = count.query(Long.class).single();
        List<ListItem> list = items.query((rs, n) -> new ListItem(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getLong(5), rs.getString(6), rs.getObject(7, UUID.class),
                rs.getString(8), rs.getInt(10), rs.getBoolean(11), rs.getObject(9, OffsetDateTime.class))).list();
        return new PageResponse<>(list, p, s, total);
    }

    /** The report view (contract report.schema.json); anything not visible is 404. */
    @Transactional(readOnly = true)
    public Map<String, Object> get(CurrentUser user, UUID id) {
        ReportRow r = visible(user, id);
        Optional<VersionRow> version = reports.latestVersion(r.tenantId(), r.id());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reportId", r.id().toString());
        m.put("templateCode", r.templateCode());
        m.put("period", r.period());
        m.put("comparisonPeriod", YearMonth.parse(r.period()).minusMonths(1).toString());
        String scopeName = scopeName(r);
        m.put("scope", ReportAgentService.scope(r.scopeId(), scopeName));
        m.put("status", r.status());
        m.put("version", r.version());
        m.put("origin", r.origin());
        // the job is the creator's; nobody else can open it, so its id is only shown to the creator
        m.put("jobId", r.createdBy().equals(user.userId()) && r.agentJobId() != null ? r.agentJobId().toString()
                : null);
        m.put("createdAt", iso(r.createdAt()));
        m.put("failureReason", r.failureReason());
        m.put("versionNumber", version.map(VersionRow::versionNumber).orElse(null));
        m.put("metricSnapshotId", null);
        m.put("metricSnapshotChecksum", null);
        m.put("contentHash", version.map(VersionRow::contentHash).orElse(null));
        m.put("metrics", null);
        m.put("summary", null);
        m.put("rendered", null);
        List<Map<String, Object>> sources = new ArrayList<>();
        if (version.isPresent()) {
            VersionRow v = version.get();
            Snapshot snap = snapshot(r.tenantId(), v.metricSnapshotId());
            JsonNode summary = schemas.mapper().readTree(v.summaryJson());
            // defence in depth (fail closed): the stored summary must still hash to what was validated and approved
            if (!ReportAgentService.contentHash(snap.checksum(), summary).equals(v.contentHash())) {
                log.error("report version {} failed its content hash verification", v.id());
                throw new ApiException(HttpStatus.CONFLICT, "REPORT_INTEGRITY_FAILED",
                        "The report content failed its integrity check");
            }
            ReportFacts facts = ReportFacts.of(snap.metrics(), scopeName);
            ReportSummaryValidator.Rendered rendered = ReportSummaryValidator.render(summary, facts);
            sources = visibleSources(user, r.tenantId(), v.id());
            m.put("metricSnapshotId", snap.id().toString());
            m.put("metricSnapshotChecksum", snap.checksum());
            m.put("metrics", snap.metricsJson());
            m.put("summary", withVisibleSourceRefs(summary, sources));
            m.put("rendered", Map.of("headline", rendered.headline(), "keyFindings", rendered.keyFindings(),
                    "risks", rendered.risks()));
        }
        m.put("sources", sources);
        m.put("approval", reports.latestApproval(r.tenantId(), r.id(), false).map(ReportService::approvalView)
                .orElse(null));
        m.put("publishedAt", version.map(VersionRow::publishedAt).map(ReportService::iso).orElse(null));
        m.put("pdfAvailable", version.map(v -> v.pdfStorageKey() != null).orElse(false));
        return m;
    }

    /** Not read-only: every successful download writes a REPORT_DOWNLOAD audit row. */
    @Transactional
    public Pdf download(CurrentUser user, UUID id) {
        ReportRow r = visible(user, id);
        VersionRow v = reports.latestVersion(r.tenantId(), r.id())
                .filter(x -> "PUBLISHED".equals(r.status()) && x.pdfStorageKey() != null)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "REPORT_PDF_NOT_READY",
                        "The PDF of this report is not available yet"));
        byte[] pdf = storage.read(r.tenantId(), v.pdfStorageKey());
        if (!CanonicalJson.sha256Bytes(pdf).equals(v.pdfSha256())) {
            log.error("report pdf {} failed its checksum verification", v.id());
            throw new ApiException(HttpStatus.CONFLICT, "REPORT_PDF_NOT_READY",
                    "The PDF of this report is not available yet");
        }
        audit.record(AuditEntry.user(r.tenantId(), user.userId(), "REPORT_DOWNLOAD", "REPORT", r.id(), "SUCCESS",
                null, Map.of("versionNumber", v.versionNumber())));
        return new Pdf("HR_MONTHLY_%s_v%d.pdf".formatted(r.period(), v.versionNumber()), pdf);
    }

    private ReportRow visible(CurrentUser user, UUID id) {
        return reports.find(user.tenantId(), id, false).filter(r -> access.mayView(user, r))
                .orElseThrow(ApiException::notFound);
    }

    private Snapshot snapshot(UUID tenantId, UUID id) {
        try {
            return snapshots.load(tenantId, id).orElseThrow(ApiException::notFound);
        } catch (IllegalStateException e) {
            log.error("metric snapshot {} failed its checksum verification", id);
            throw new ApiException(HttpStatus.CONFLICT, "SNAPSHOT_INTEGRITY_FAILED",
                    "The stored metrics failed their integrity check");
        }
    }

    /**
     * The stored summary with its {@code sourceRefs} reduced to the documents this viewer may read (the same ACL as
     * {@code sources}), so a viewer never learns the ids of documents outside their permission.
     */
    static JsonNode withVisibleSourceRefs(JsonNode summary, List<Map<String, Object>> visible) {
        Set<String> readable = new java.util.HashSet<>();
        visible.forEach(s -> {
            if (s.get("documentId") != null) {
                readable.add((String) s.get("documentId"));
            }
        });
        tools.jackson.databind.node.ObjectNode copy = (tools.jackson.databind.node.ObjectNode) summary.deepCopy();
        tools.jackson.databind.node.ArrayNode refs = copy.putArray("sourceRefs");
        summary.path("sourceRefs").forEach(ref -> {
            if (readable.contains(ref.path("documentId").asString(""))) {
                refs.add(ref);
            }
        });
        return copy;
    }

    /** Document sources are re-checked against the viewer's current ACL (an approver may see fewer than the creator). */
    private List<Map<String, Object>> visibleSources(CurrentUser user, UUID tenantId, UUID versionId) {
        List<SourceRow> rows = reports.sources(tenantId, versionId);
        Set<UUID> readable = permissions.readableDocuments(user, rows.stream().map(SourceRow::documentId)
                .filter(java.util.Objects::nonNull).toList());
        List<Map<String, Object>> out = new ArrayList<>();
        for (SourceRow s : rows) {
            if (s.documentId() != null && !readable.contains(s.documentId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceType", s.sourceType());
            m.put("sourceId", s.sourceId().toString());
            m.put("sourceVersion", s.sourceVersion());
            m.put("title", s.title());
            m.put("documentId", s.documentId() == null ? null : s.documentId().toString());
            m.put("chunkIndex", s.chunkIndex());
            out.add(m);
        }
        return out;
    }

    private String scopeName(ReportRow r) {
        String name = r.scopeId() == null ? reports.tenantName(r.tenantId())
                : reports.departmentName(r.tenantId(), r.scopeId()).orElse("");
        return name.length() > 120 ? name.substring(0, 120) : name;
    }

    private static Map<String, Object> approvalView(ApprovalRow a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvalId", a.id().toString());
        m.put("status", a.status());
        m.put("approverDisplayName", a.approverDisplayName());
        m.put("decisionAt", a.decisionAt() == null ? null : iso(a.decisionAt()));
        m.put("expiresAt", a.expiresAt() == null ? null : iso(a.expiresAt()));
        return m;
    }

    static String iso(OffsetDateTime t) {
        return t.withOffsetSameInstant(ZoneOffset.UTC).toInstant().toString();
    }
}
