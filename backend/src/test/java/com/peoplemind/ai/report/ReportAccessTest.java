package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** View permission is re-read on every request, also for the creator and the approver. */
class ReportAccessTest {

    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID DEPT = UUID.randomUUID();
    private static final UUID EMPLOYEE = UUID.randomUUID();

    private final ReportRepository repo = mock(ReportRepository.class); // TEST-ONLY stub of the repository
    private final ReportAccess access = new ReportAccess(repo);

    private static CurrentUser user(UUID id, RoleCode... roles) {
        return new CurrentUser(id, TENANT, "apex", "u", "U", EMPLOYEE, Set.of(roles), Set.of(), Set.of(),
                UUID.randomUUID(), Instant.now().plusSeconds(600));
    }

    private static ReportRepository.ReportRow report(UUID creator, UUID scope, String status) {
        return new ReportRepository.ReportRow(UUID.randomUUID(), TENANT, creator, UUID.randomUUID(), "HR_MONTHLY",
                "2026-10", scope == null ? "TENANT" : "DEPARTMENT", scope, status, UUID.randomUUID(), "USER", null,
                1, OffsetDateTime.now(), OffsetDateTime.now());
    }

    @Test
    void creatorWhoNoLongerManagesTheDepartmentLosesAccessToTheDraft() {
        UUID john = UUID.randomUUID();
        var draft = report(john, DEPT, "WAITING_APPROVAL");
        when(repo.managedDepartments(TENANT, EMPLOYEE)).thenReturn(java.util.List.of(DEPT));
        assertThat(access.mayView(user(john, RoleCode.MANAGER), draft)).isTrue();
        when(repo.managedDepartments(TENANT, EMPLOYEE)).thenReturn(java.util.List.of());
        assertThat(access.mayView(user(john, RoleCode.MANAGER), draft)).isFalse();
        assertThat(access.mayView(user(john, RoleCode.EMPLOYEE), draft)).isFalse();
    }

    @Test
    void approverWhoLostTheHrManagerRoleLosesAccessToTheDraft() {
        UUID sam = UUID.randomUUID();
        var draft = report(UUID.randomUUID(), null, "WAITING_APPROVAL");
        when(repo.isApproverOf(any(), any(), any())).thenReturn(true);
        assertThat(access.mayView(user(sam, RoleCode.HR_MANAGER), draft)).isTrue();
        assertThat(access.mayView(user(sam, RoleCode.HR), draft)).isFalse();
    }

    @Test
    void anotherTenantNeverSeesTheReport() {
        UUID helen = UUID.randomUUID();
        var published = report(helen, null, "PUBLISHED");
        var foreign = new CurrentUser(helen, UUID.randomUUID(), "nova", "u", "U", EMPLOYEE,
                Set.of(RoleCode.HR_MANAGER), Set.of(), Set.of(), UUID.randomUUID(), Instant.now().plusSeconds(600));
        assertThat(access.mayView(foreign, published)).isFalse();
    }
}
