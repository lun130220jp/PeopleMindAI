package com.peoplemind.ai.hr;

import java.sql.Date;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** HR queries. Every statement filters by tenant_id explicitly. */
@Repository
public class HrRepository {

    static final String LEAVE_COLUMNS = """
            lr.id, lr.employee_id, e.full_name, lr.manager_id, lr.leave_type, lr.start_date, lr.end_date,
            lr.working_days, lr.status, lr.decision_reason, lr.version, lr.agent_job_id, lr.created_by,
            lr.idempotency_key
            """;

    private final JdbcClient jdbc;

    public HrRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The caller's employee record plus whether the direct manager can currently approve. */
    public Optional<EmployeeContext> employeeOfUser(UUID tenantId, UUID userId) {
        return jdbc.sql("""
                SELECT e.id, e.status, e.manager_id, m.user_id AS manager_user_id,
                       (m.status = 'ACTIVE' AND mu.enabled AND EXISTS (
                            SELECT 1 FROM user_roles ur JOIN roles r ON r.tenant_id = ur.tenant_id AND r.id = ur.role_id
                             WHERE ur.tenant_id = e.tenant_id AND ur.user_id = mu.id AND r.code IN ('MANAGER', 'HR_MANAGER'))
                             ) or e.manager_id is null
                         AS approver_available
                  FROM employees e
                  LEFT JOIN employees m ON m.tenant_id = e.tenant_id AND m.id = e.manager_id
                  LEFT JOIN users mu ON mu.tenant_id = m.tenant_id AND mu.id = m.user_id
                 WHERE e.tenant_id = :t AND e.user_id = :u
                """)
                .param("t", tenantId).param("u", userId)
                .query((rs, n) -> new EmployeeContext(rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getObject("manager_id", UUID.class), rs.getObject("manager_user_id", UUID.class),
                        rs.getBoolean("approver_available")))
                .optional();
    }

    public Optional<Integer> maxDaysPerRequest(UUID tenantId) {
        return jdbc.sql("SELECT max_days_per_request FROM leave_policies WHERE tenant_id = :t AND leave_type = 'ANNUAL'")
                .param("t", tenantId).query(Integer.class).optional();
    }

    public Set<LocalDate> holidays(UUID tenantId, LocalDate from, LocalDate to) {
        return new HashSet<>(jdbc.sql("""
                SELECT holiday_date FROM business_holidays WHERE tenant_id = :t AND holiday_date BETWEEN :f AND :to
                """)
                .param("t", tenantId).param("f", Date.valueOf(from)).param("to", Date.valueOf(to))
                .query((rs, n) -> rs.getDate(1).toLocalDate()).list());
    }

    public Optional<BalanceRow> balance(UUID tenantId, UUID employeeId, int year, boolean forUpdate) {
        return jdbc.sql("""
                SELECT id, year, entitlement_days, approved_days, reserved_days, version FROM leave_balances
                 WHERE tenant_id = :t AND employee_id = :e AND year = :y
                """ + (forUpdate ? " FOR UPDATE" : ""))
                .param("t", tenantId).param("e", employeeId).param("y", year)
                .query((rs, n) -> new BalanceRow(rs.getObject("id", UUID.class), rs.getInt("year"),
                        rs.getInt("entitlement_days"), rs.getInt("approved_days"), rs.getInt("reserved_days"),
                        rs.getLong("version")))
                .optional();
    }

    public void adjustBalance(UUID tenantId, UUID balanceId, int approvedDelta, int reservedDelta) {
        jdbc.sql("""
                UPDATE leave_balances SET approved_days = approved_days + :a, reserved_days = reserved_days + :r,
                       version = version + 1, updated_at = now()
                 WHERE tenant_id = :t AND id = :id
                """)
                .param("a", approvedDelta).param("r", reservedDelta).param("t", tenantId).param("id", balanceId)
                .update();
    }

    public boolean overlapping(UUID tenantId, UUID employeeId, LocalDate start, LocalDate end, UUID excludeId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM leave_requests
                                WHERE tenant_id = :t AND employee_id = :e AND status IN ('PENDING_APPROVAL', 'APPROVED')
                                  AND daterange(start_date, end_date, '[]') && daterange(:s, :en, '[]')
                                  AND id <> :x)
                """)
                .param("t", tenantId).param("e", employeeId).param("s", Date.valueOf(start))
                .param("en", Date.valueOf(end)).param("x", excludeId == null ? new UUID(0, 0) : excludeId)
                .query(Boolean.class).single();
    }

    public Optional<LeaveRow> leave(UUID tenantId, UUID id, boolean forUpdate) {
        String lock = forUpdate ? " FOR UPDATE OF lr" : "";
        return jdbc.sql("SELECT " + LEAVE_COLUMNS + """
                  FROM leave_requests lr JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 WHERE lr.tenant_id = :t AND lr.id = :id
                """ + lock)
                .param("t", tenantId).param("id", id)
                .query((rs, n) -> LeaveRow.map(rs))
                .optional();
    }

    /** The leave request created by one agent job (V012 uq_leave_requests_agent_job: at most one). */
    public Optional<LeaveRow> leaveOfJob(UUID tenantId, UUID jobId, boolean forUpdate) {
        String lock = forUpdate ? " FOR UPDATE OF lr" : "";
        return jdbc.sql("SELECT " + LEAVE_COLUMNS + """
                  FROM leave_requests lr JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 WHERE lr.tenant_id = :t AND lr.agent_job_id = :j
                """ + lock)
                .param("t", tenantId).param("j", jobId)
                .query((rs, n) -> LeaveRow.map(rs))
                .optional();
    }

    public record EmployeeContext(UUID id, String status, UUID managerId, UUID managerUserId, boolean approverAvailable) {
        public boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    public record BalanceRow(UUID id, int year, int entitlement, int approved, int reserved, long version) {
        public LeaveRules.Balance rules() {
            return new LeaveRules.Balance(entitlement, approved, reserved);
        }

        public int available() {
            return entitlement - approved - reserved;
        }
    }

    public record LeaveRow(UUID id, UUID employeeId, String employeeName, UUID managerId, String leaveType,
            LocalDate startDate, LocalDate endDate, int workingDays, String status, String decisionReason, long version,
            UUID agentJobId, UUID createdBy, UUID idempotencyKey) {

        static LeaveRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
            return new LeaveRow(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                    rs.getString("full_name"), rs.getObject("manager_id", UUID.class), rs.getString("leave_type"),
                    rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate(),
                    rs.getInt("working_days"), rs.getString("status"), rs.getString("decision_reason"),
                    rs.getLong("version"), rs.getObject("agent_job_id", UUID.class), rs.getObject("created_by", UUID.class),
                    rs.getObject("idempotency_key", UUID.class));
        }

        public LeaveView view() {
            return new LeaveView(id, employeeId, employeeName, leaveType, startDate, endDate, workingDays, status,
                    decisionReason, version);
        }
    }

    /** Contract LeaveRequest schema. */
    public record LeaveView(UUID id, UUID employeeId, String employeeName, String leaveType, LocalDate startDate,
            LocalDate endDate, int workingDays, String status, String decisionReason, long version) {
    }

    List<LeaveRow> listLeaves(String whereClause, java.util.function.Consumer<JdbcClient.StatementSpec> binder,
            int limit, long offset) {
        JdbcClient.StatementSpec spec = jdbc.sql("SELECT " + LEAVE_COLUMNS + """
                  FROM leave_requests lr JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 WHERE""" + " " + whereClause + " ORDER BY lr.start_date DESC, lr.id LIMIT :limit OFFSET :offset");
        binder.accept(spec);
        return spec.param("limit", limit).param("offset", offset).query((rs, n) -> LeaveRow.map(rs)).list();
    }

    long countLeaves(String whereClause, java.util.function.Consumer<JdbcClient.StatementSpec> binder) {
        JdbcClient.StatementSpec spec = jdbc.sql("""
                SELECT count(*) FROM leave_requests lr JOIN employees e ON e.tenant_id = lr.tenant_id AND e.id = lr.employee_id
                 WHERE""" + " " + whereClause);
        binder.accept(spec);
        return spec.query(Long.class).single();
    }
}
