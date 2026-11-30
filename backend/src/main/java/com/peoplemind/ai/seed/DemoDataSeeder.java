package com.peoplemind.ai.seed;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.identity.PasswordPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads the synthetic demo dataset produced by data/generator/generate.py.
 * <ul>
 *   <li>Fail closed: an unknown manifest schema version or any sha256 mismatch aborts seeding.</li>
 *   <li>Non-destructive and idempotent: runs under an advisory lock and does nothing if tenant {@code apex}
 *       already exists. It never deletes or updates existing rows.</li>
 *   <li>Passwords are never in Git: demo users are created only if the locally generated credential file exists;
 *       only BCrypt hashes are stored.</li>
 * </ul>
 */
@Service
public class DemoDataSeeder {

    public static final String SUPPORTED_SCHEMA = "1.0.0";
    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);
    private static final Pattern SAFE_PATH = Pattern.compile(
            "^seed/([a-z][a-z-]*\\.(csv|json)|knowledge/[a-z]+/[a-z0-9-]+\\.(pdf|docx|md|txt))$");
    private static final long LOCK_KEY = 0x5045_4f50_4c45_4d44L; // "PEOPLEMD"

    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final PeopleMindProperties props;
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public DemoDataSeeder(JdbcClient jdbc, PasswordEncoder encoder, PeopleMindProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.props = props;
        this.clock = clock;
    }

    /** @return the outcome; throws {@link SeedException} when the dataset fails verification. */
    @Transactional
    public Outcome seed(Path dataDir, Path credentialsFile) {
        Map<String, Path> files = verifyManifest(dataDir);
        jdbc.sql("SELECT pg_advisory_xact_lock(:k)").param("k", LOCK_KEY).query(Object.class).optional();
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM tenants WHERE code = 'apex')").query(Boolean.class).single()) {
            return Outcome.ALREADY_SEEDED;
        }
        Map<String, String> passwords = readCredentials(credentialsFile);
        if (passwords.isEmpty()) {
            // Seeding HR data without login accounts would mark the DB as seeded forever (ALREADY_SEEDED), so nothing
            // is written until the credential file exists. No default passwords exist.
            log.error("demo credential file missing or empty; demo seed skipped (run scripts/generate-secrets.sh)");
            return Outcome.SKIPPED_NO_CREDENTIALS;
        }
        JsonNode tenants = readJson(files.get("seed/tenants.json")).get("tenants");
        JsonNode users = readJson(files.get("seed/users.json")).get("users");

        Map<String, UUID> tenantIds = new HashMap<>();
        Map<String, UUID> roleIds = new HashMap<>();          // tenant|code
        Map<String, UUID> deptIds = new HashMap<>();          // tenant|code
        Map<String, UUID> userIds = new HashMap<>();          // tenant|username
        Map<String, UUID> employeeIds = new HashMap<>();      // tenant|employeeNo

        for (JsonNode t : tenants) {
            String code = t.get("code").asString();
            UUID id = UUID.fromString(t.get("id").asString());
            tenantIds.put(code, id);
            jdbc.sql("INSERT INTO tenants (id, code, name, industry, timezone) VALUES (:id, :c, :n, :i, :tz)")
                    .param("id", id).param("c", code).param("n", t.get("name").asString())
                    .param("i", t.get("industry").asString()).param("tz", t.get("timezone").asString()).update();
            for (String role : List.of("EMPLOYEE", "MANAGER", "HR", "HR_MANAGER", "ADMIN", "REPORT_SCHEDULER")) {
                UUID roleId = jdbc.sql("INSERT INTO roles (tenant_id, code, name) VALUES (:t, :c, :n) RETURNING id")
                        .param("t", id).param("c", role).param("n", roleName(role)).query(UUID.class).single();
                roleIds.put(code + "|" + role, roleId);
            }
            JsonNode policy = t.get("leavePolicy");
            jdbc.sql("""
                    INSERT INTO leave_policies (tenant_id, base_days, three_year_days, five_year_days, max_days_per_request)
                    VALUES (:t, :b, :th, :f, :m)
                    """).param("t", id).param("b", policy.get("baseDays").asInt())
                    .param("th", policy.get("threeYearDays").asInt()).param("f", policy.get("fiveYearDays").asInt())
                    .param("m", policy.get("maxDaysPerRequest").asInt()).update();
            for (JsonNode d : t.get("departments")) {
                UUID deptId = UUID.fromString(d.get("id").asString());
                deptIds.put(code + "|" + d.get("code").asString(), deptId);
                jdbc.sql("INSERT INTO departments (id, tenant_id, code, name) VALUES (:id, :t, :c, :n)")
                        .param("id", deptId).param("t", id).param("c", d.get("code").asString())
                        .param("n", d.get("name").asString()).update();
            }
        }

        int createdUsers = 0;
        for (JsonNode u : users) {
            String tenant = u.get("tenantCode").asString();
            String username = u.get("username").asString();
            String password = passwords.get(tenant + "|" + username);
            if (password == null) {
                throw new SeedException("credential file has no entry for a demo user");
            }
            UUID userId = UUID.fromString(u.get("id").asString());
            jdbc.sql("""
                    INSERT INTO users (id, tenant_id, username, password_hash, display_name)
                    VALUES (:id, :t, :u, :h, :d)
                    """).param("id", userId).param("t", tenantIds.get(tenant)).param("u", username)
                    .param("h", encoder.encode(password)).param("d", u.get("displayName").asString()).update();
            for (JsonNode role : u.get("roles")) {
                jdbc.sql("INSERT INTO user_roles (tenant_id, user_id, role_id) VALUES (:t, :u, :r)")
                        .param("t", tenantIds.get(tenant)).param("u", userId)
                        .param("r", roleIds.get(tenant + "|" + role.asString())).update();
            }
            userIds.put(tenant + "|" + username, userId);
            createdUsers++;
        }

        // employees: insert managers before their reports (manager FK is not deferrable)
        List<Map<String, String>> employees = readCsv(files.get("seed/employees.csv"));
        List<Map<String, String>> pending = new ArrayList<>(employees);
        while (!pending.isEmpty()) {
            int before = pending.size();
            var it = pending.iterator();
            while (it.hasNext()) {
                Map<String, String> e = it.next();
                String tenant = e.get("tenant_code");
                String managerNo = e.get("manager_employee_no");
                if (!managerNo.isEmpty() && !employeeIds.containsKey(tenant + "|" + managerNo)) {
                    continue;
                }
                UUID id = UUID.fromString(e.get("id"));
                String username = e.get("username");
                jdbc.sql("""
                        INSERT INTO employees (id, tenant_id, user_id, employee_no, full_name, department_id, manager_id,
                                               hire_date, termination_date, status)
                        VALUES (:id, :t, :u, :no, :n, :d, :m, :h, :td, :s)
                        """).param("id", id).param("t", tenantIds.get(tenant))
                        .param("u", username.isEmpty() ? null : userIds.get(tenant + "|" + username))
                        .param("no", e.get("employee_no")).param("n", e.get("full_name"))
                        .param("d", required(deptIds, tenant + "|" + e.get("department_code")))
                        .param("m", managerNo.isEmpty() ? null : employeeIds.get(tenant + "|" + managerNo))
                        .param("h", Date.valueOf(e.get("hire_date")))
                        .param("td", e.get("termination_date").isEmpty() ? null : Date.valueOf(e.get("termination_date")))
                        .param("s", e.get("status")).update();
                employeeIds.put(tenant + "|" + e.get("employee_no"), id);
                it.remove();
            }
            if (pending.size() == before) {
                throw new SeedException("employee manager references are cyclic or dangling");
            }
        }
        for (JsonNode t : tenants) {
            String code = t.get("code").asString();
            for (JsonNode d : t.get("departments")) {
                jdbc.sql("UPDATE departments SET manager_employee_id = :m WHERE tenant_id = :t AND id = :id")
                        .param("m", required(employeeIds, code + "|" + d.get("managerEmployeeNo").asString()))
                        .param("t", tenantIds.get(code)).param("id", UUID.fromString(d.get("id").asString())).update();
            }
            for (JsonNode g : t.get("groups")) {
                UUID groupId = UUID.fromString(g.get("id").asString());
                jdbc.sql("INSERT INTO groups (id, tenant_id, name) VALUES (:id, :t, :n)")
                        .param("id", groupId).param("t", tenantIds.get(code)).param("n", g.get("name").asString()).update();
                for (JsonNode member : g.get("members")) {
                    UUID userId = userIds.get(code + "|" + member.asString());
                    if (userId != null) {
                        jdbc.sql("INSERT INTO group_members (tenant_id, group_id, user_id) VALUES (:t, :g, :u)")
                                .param("t", tenantIds.get(code)).param("g", groupId).param("u", userId).update();
                    }
                }
            }
        }

        for (Map<String, String> h : readCsv(files.get("seed/holidays.csv"))) {
            jdbc.sql("INSERT INTO business_holidays (id, tenant_id, holiday_date, name) VALUES (:id, :t, :d, :n)")
                    .param("id", UUID.fromString(h.get("id"))).param("t", tenantIds.get(h.get("tenant_code")))
                    .param("d", Date.valueOf(h.get("holiday_date"))).param("n", h.get("name")).update();
        }
        for (Map<String, String> b : readCsv(files.get("seed/leave-balances.csv"))) {
            String tenant = b.get("tenant_code");
            jdbc.sql("""
                    INSERT INTO leave_balances (id, tenant_id, employee_id, year, entitlement_days, approved_days, reserved_days)
                    VALUES (:id, :t, :e, :y, :en, :a, :r)
                    """).param("id", UUID.fromString(b.get("id"))).param("t", tenantIds.get(tenant))
                    .param("e", required(employeeIds, tenant + "|" + b.get("employee_no")))
                    .param("y", Integer.parseInt(b.get("year"))).param("en", Integer.parseInt(b.get("entitlement_days")))
                    .param("a", Integer.parseInt(b.get("approved_days")))
                    .param("r", Integer.parseInt(b.get("reserved_days"))).update();
        }

        Map<UUID, UUID> userOfEmployee = new HashMap<>();
        jdbc.sql("SELECT id, user_id FROM employees WHERE tenant_id IN (:ts) AND user_id IS NOT NULL")
                .param("ts", tenantIds.values())
                .query(rs -> {
                    userOfEmployee.put(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class));
                });
        int approvals = 0;
        for (Map<String, String> r : readCsv(files.get("seed/leave-requests.csv"))) {
            String tenant = r.get("tenant_code");
            UUID id = UUID.fromString(r.get("id"));
            UUID employeeId = required(employeeIds, tenant + "|" + r.get("employee_no"));
            UUID managerId = required(employeeIds, tenant + "|" + r.get("manager_employee_no"));
            String status = r.get("status");
            boolean submitted = !status.equals("DRAFT") && !status.equals("CANCELLED");
            OffsetDateTime createdAt = OffsetDateTime.parse(r.get("created_at"));
            String decidedAt = r.get("decided_at");
            jdbc.sql("""
                    INSERT INTO leave_requests (id, tenant_id, employee_id, manager_id, leave_type, start_date, end_date,
                                                working_days, status, idempotency_key, decision_reason, version,
                                                created_at, updated_at, submitted_at, decided_at)
                    VALUES (:id, :t, :e, :m, 'ANNUAL', :s, :en, :d, :st, :k, :reason, 1, :c, :c, :c, :dec)
                    """).param("id", id).param("t", tenantIds.get(tenant)).param("e", employeeId).param("m", managerId)
                    .param("s", Date.valueOf(r.get("start_date"))).param("en", Date.valueOf(r.get("end_date")))
                    .param("d", Integer.parseInt(r.get("working_days"))).param("st", status)
                    .param("k", submitted ? id : null)
                    .param("reason", r.get("decision_reason").isEmpty() ? null : r.get("decision_reason"))
                    .param("c", createdAt)
                    .param("dec", decidedAt.isEmpty() ? null : OffsetDateTime.parse(decidedAt)).update();
            UUID approverUser = userOfEmployee.get(managerId);
            if ("PENDING_APPROVAL".equals(status) && approverUser == null) {
                // a pending request nobody can decide would keep its reserved days forever
                throw new SeedException("pending demo leave request has no approver account");
            }
            if ("PENDING_APPROVAL".equals(status)) {
                jdbc.sql("""
                        INSERT INTO approval_requests (tenant_id, resource_type, resource_id, resource_version, requested_by,
                                                       approver_id, expires_at, created_at)
                        VALUES (:t, 'LEAVE_REQUEST', :rid, 1, :by, :ap, :exp, :c)
                        """).param("t", tenantIds.get(tenant)).param("rid", id)
                        .param("by", userOfEmployee.get(employeeId)).param("ap", approverUser)
                        .param("exp", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusDays(7))
                        .param("c", createdAt).update();
                approvals++;
            }
        }
        jdbc.sql("""
                INSERT INTO audit_logs (actor_type, action, result, details)
                VALUES ('SYSTEM', 'DEMO_SEED', 'SUCCESS', CAST(:d AS jsonb))
                """).param("d", json.writeValueAsString(Map.of("employees", employees.size(), "users", createdUsers,
                "approvals", approvals))).update();
        log.info("demo dataset loaded: tenants={} employees={} users={} approvals={}", tenantIds.size(),
                employees.size(), createdUsers, approvals);
        return Outcome.SEEDED;
    }

    Map<String, Path> verifyManifest(Path dataDir) {
        Path manifestPath = dataDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath)) {
            throw new SeedException("manifest.json not found");
        }
        JsonNode manifest = readJson(manifestPath);
        String schema = manifest.path("schemaVersion").asString("");
        if (!SUPPORTED_SCHEMA.equals(schema)) {
            throw new SeedException("unsupported manifest schemaVersion " + schema);
        }
        Map<String, Path> files = new LinkedHashMap<>();
        for (JsonNode f : manifest.get("files")) {
            String rel = f.get("path").asString();
            if (!SAFE_PATH.matcher(rel).matches()) {
                throw new SeedException("unsafe path in manifest");
            }
            Path p = dataDir.resolve(rel).normalize();
            if (!p.startsWith(dataDir.normalize()) || !Files.isRegularFile(p)) {
                throw new SeedException("missing dataset file " + rel);
            }
            if (!sha256(p).equals(f.get("sha256").asString())) {
                throw new SeedException("checksum mismatch for " + rel);
            }
            files.put(rel, p);
        }
        for (String required : List.of("seed/tenants.json", "seed/users.json", "seed/employees.csv",
                "seed/holidays.csv", "seed/leave-balances.csv", "seed/leave-requests.csv")) {
            if (!files.containsKey(required)) {
                throw new SeedException("manifest does not list " + required);
            }
        }
        return files;
    }

    private Map<String, String> readCredentials(Path file) {
        Map<String, String> result = new HashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return result;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split(",", 3);
                if (parts.length != 3 || !PasswordPolicy.acceptable(parts[2])) {
                    throw new SeedException("malformed demo credential line or password violates the password policy");
                }
                result.put(parts[0] + "|" + parts[1], parts[2]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result;
    }

    private JsonNode readJson(Path p) {
        try {
            return json.readTree(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Map<String, String>> readCsv(Path p) {
        try {
            List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
            String[] header = lines.get(0).split(",", -1);
            List<Map<String, String>> rows = new ArrayList<>();
            for (String line : lines.subList(1, lines.size())) {
                if (line.isBlank()) {
                    continue;
                }
                String[] cols = line.split(",", -1);
                if (cols.length != header.length) {
                    throw new SeedException("malformed CSV row in " + p.getFileName());
                }
                Map<String, String> row = new HashMap<>();
                for (int i = 0; i < header.length; i++) {
                    row.put(header[i], cols[i]);
                }
                rows.add(row);
            }
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(Path p) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static UUID required(Map<String, UUID> map, String key) {
        return Optional.ofNullable(map.get(key)).orElseThrow(() -> new SeedException("dangling reference " + key));
    }

    private static String roleName(String code) {
        return switch (code) {
            case "EMPLOYEE" -> "Employee";
            case "MANAGER" -> "Department Manager";
            case "HR" -> "HR Officer";
            case "HR_MANAGER" -> "HR Manager";
            case "ADMIN" -> "Tenant Administrator";
            default -> "Report Scheduler";
        };
    }

    public enum Outcome { SEEDED, SKIPPED_NO_CREDENTIALS, ALREADY_SEEDED }

    public static class SeedException extends RuntimeException {
        public SeedException(String message) {
            super(message);
        }
    }
}
