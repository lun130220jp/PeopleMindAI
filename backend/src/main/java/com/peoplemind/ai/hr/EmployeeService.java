package com.peoplemind.ai.hr;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Employee directory: HR / HR_MANAGER see the tenant, everyone sees their own record. */
@Service
public class EmployeeService {

    private static final String SELECT = """
            SELECT e.id, e.employee_no, e.full_name, d.code AS dept_code, d.name AS dept_name, e.manager_id,
                   m.full_name AS manager_name, e.hire_date, e.termination_date, e.status
              FROM employees e
              JOIN departments d ON d.tenant_id = e.tenant_id AND d.id = e.department_id
              LEFT JOIN employees m ON m.tenant_id = e.tenant_id AND m.id = e.manager_id
            """;

    private final JdbcClient jdbc;

    public EmployeeService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public EmployeeView me(CurrentUser user) {
        return jdbc.sql(SELECT + " WHERE e.tenant_id = :t AND e.user_id = :u")
                .param("t", user.tenantId()).param("u", user.userId())
                .query((rs, n) -> map(rs)).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_EMPLOYEE_RECORD",
                        "No employee record is linked to this account"));
    }

    @Transactional(readOnly = true)
    public PageResponse<EmployeeView> list(CurrentUser user, String departmentCode, String status, int page, int size) {
        if (!user.hasAny(RoleCode.HR, RoleCode.HR_MANAGER)) {
            throw ApiException.forbidden();
        }
        String where = " WHERE e.tenant_id = :t AND (CAST(:dept AS varchar) IS NULL OR d.code = :dept)"
                + " AND (CAST(:st AS varchar) IS NULL OR e.status = :st)";
        long total = jdbc.sql("SELECT count(*) FROM employees e JOIN departments d ON d.tenant_id = e.tenant_id"
                        + " AND d.id = e.department_id" + where)
                .param("t", user.tenantId()).param("dept", departmentCode).param("st", status)
                .query(Long.class).single();
        List<EmployeeView> items = jdbc.sql(SELECT + where + " ORDER BY e.employee_no LIMIT :limit OFFSET :offset")
                .param("t", user.tenantId()).param("dept", departmentCode).param("st", status)
                .param("limit", size).param("offset", (long) page * size)
                .query((rs, n) -> map(rs)).list();
        return new PageResponse<>(items, page, size, total);
    }

    private static EmployeeView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.Date term = rs.getDate("termination_date");
        return new EmployeeView(rs.getObject("id", UUID.class), rs.getString("employee_no"), rs.getString("full_name"),
                rs.getString("dept_code"), rs.getString("dept_name"), rs.getObject("manager_id", UUID.class),
                rs.getString("manager_name"), rs.getDate("hire_date").toLocalDate(),
                term == null ? null : term.toLocalDate(), rs.getString("status"));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EmployeeView(UUID id, String employeeNo, String fullName, String departmentCode,
            String departmentName, UUID managerId, String managerName, LocalDate hireDate, LocalDate terminationDate,
            String status) {
    }
}
