package com.peoplemind.ai.audit;

import com.peoplemind.ai.audit.AuditService.AuditEntry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Daily retention cleanup for the two 90-day tables that had no purge:
 *
 * <ul>
 * <li>{@code audit_logs}: append-only for the application role (V008 revokes UPDATE / DELETE / TRUNCATE). The only
 * deletion path is the {@code SECURITY DEFINER} function {@code purge_expired_audit_logs}, which refuses any window
 * shorter than 90 days - so even a misconfigured {@code AUDIT_RETENTION_DAYS} cannot shorten the audit trail.</li>
 * <li>{@code ai_invocations}: usage metadata (no prompts or answers), deleted after the AI metrics retention.</li>
 * </ul>
 *
 * Chat messages (30 days, {@code ConversationService}) and agent checkpoints (agent worker) have their own purges.
 * Every run that removes rows appends one SYSTEM audit record with the counts. Both statements are idempotent, so
 * several backend instances running the job at the same time remove each row once.
 */
@Service
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);
    static final int MIN_AUDIT_DAYS = 90;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final int auditDays;
    private final int aiInvocationDays;

    public RetentionService(JdbcClient jdbc, AuditService audit,
            @Value("${peoplemind.retention.audit-days:90}") int auditDays,
            @Value("${peoplemind.retention.ai-invocation-days:90}") int aiInvocationDays) {
        if (auditDays < MIN_AUDIT_DAYS) {
            throw new IllegalStateException("AUDIT_RETENTION_DAYS must be at least " + MIN_AUDIT_DAYS);
        }
        if (aiInvocationDays < 1) {
            throw new IllegalStateException("AI_INVOCATION_RETENTION_DAYS must be at least 1");
        }
        this.jdbc = jdbc;
        this.audit = audit;
        this.auditDays = auditDays;
        this.aiInvocationDays = aiInvocationDays;
    }

    @Scheduled(cron = "${peoplemind.retention.cron:0 30 3 * * *}", zone = "${peoplemind.timezone:Asia/Hong_Kong}")
    public void scheduledPurge() {
        try {
            purge();
        } catch (RuntimeException e) {
            // the next daily run retries; the failure is visible in the log and nothing is half-deleted
            log.error("retention purge failed: {}", e.getClass().getSimpleName());
        }
    }

    /** Runs one purge and returns the removed row counts by table. */
    @Transactional
    public Map<String, Integer> purge() {
        Integer auditRemoved = jdbc.sql("SELECT purge_expired_audit_logs(:d)").param("d", auditDays)
                .query(Integer.class).single();
        int invocations = jdbc.sql("DELETE FROM ai_invocations WHERE created_at < now() - make_interval(days => :d)")
                .param("d", aiInvocationDays).update();
        Map<String, Integer> removed = new LinkedHashMap<>();
        removed.put("audit_logs", auditRemoved == null ? 0 : auditRemoved);
        removed.put("ai_invocations", invocations);
        if (removed.values().stream().mapToInt(Integer::intValue).sum() > 0) {
            log.info("retention purge removed audit_logs={} ai_invocations={} (audit {} days, ai metrics {} days)",
                    removed.get("audit_logs"), invocations, auditDays, aiInvocationDays);
            Map<String, Object> details = new LinkedHashMap<>(removed);
            details.put("auditDays", auditDays);
            details.put("aiInvocationDays", aiInvocationDays);
            audit.record(AuditEntry.system(null, "RETENTION_PURGE", null, null, details));
        }
        return removed;
    }
}
