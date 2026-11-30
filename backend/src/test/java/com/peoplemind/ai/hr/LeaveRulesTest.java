package com.peoplemind.ai.hr;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Leave business rules against the demo calendar; "today" = 2026-11-24 as in the demo clock. */
class LeaveRulesTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 24);
    static final Set<LocalDate> HOLIDAYS = Set.of(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 28));
    static final LeaveRules.Balance DAVID = new LeaveRules.Balance(15, 3, 0); // 12 available (H01)

    LeaveRules.Result run(LocalDate s, LocalDate e) {
        return run("ANNUAL", s, e, DAVID, false);
    }

    LeaveRules.Result run(String type, LocalDate s, LocalDate e, LeaveRules.Balance b, boolean overlap) {
        return LeaveRules.validate(new LeaveRules.Input(type, s, e, TODAY, HOLIDAYS, 10, b, overlap, true, true));
    }

    @Test
    void h02ThreeWorkingDaysAcrossMonthEnd() {
        var r = run(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 2));
        assertThat(r.valid()).isTrue();
        assertThat(r.workingDays()).isEqualTo(3);
        assertThat(r.availableBefore()).isEqualTo(12);
        assertThat(r.availableAfter()).isEqualTo(9);
    }

    @Test
    void h05WeekendIsExcluded() {
        var r = run(LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 30));
        assertThat(r.valid()).isTrue();
        assertThat(r.workingDays()).isEqualTo(2);
    }

    @Test
    void h03PastDateIsRejectedButTodayIsAllowed() {
        assertThat(run(LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 20)).violations()).containsExactly("PAST_DATE");
        assertThat(run(TODAY, TODAY).valid()).isTrue();
    }

    @Test
    void h04FifteenWorkingDaysExceedTheLimit() {
        // 2026-12-01 .. 2026-12-21 = 15 working days, no holidays in range
        var r = run("ANNUAL", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 21), new LeaveRules.Balance(20, 0, 0), false);
        assertThat(r.workingDays()).isEqualTo(15);
        assertThat(r.violations()).containsExactly("EXCEEDS_MAX_PER_REQUEST");
    }

    @Test
    void holidaysAreExcludedAndAllHolidayRangeHasNoWorkingDays() {
        assertThat(LeaveRules.workingDays(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 29), HOLIDAYS)).isEqualTo(2);
        var r = run(LocalDate.of(2026, 12, 26), LocalDate.of(2026, 12, 28));
        assertThat(r.violations()).containsExactly("NO_WORKING_DAYS");
    }

    @Test
    void insufficientBalanceAndMissingBalance() {
        var low = run("ANNUAL", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 2), new LeaveRules.Balance(15, 13, 0), false);
        assertThat(low.violations()).containsExactly("INSUFFICIENT_BALANCE");
        var reserved = run("ANNUAL", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 2), new LeaveRules.Balance(15, 10, 3), false);
        assertThat(reserved.violations()).containsExactly("INSUFFICIENT_BALANCE");
        var none = run("ANNUAL", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 2), null, false);
        assertThat(none.violations()).containsExactly("NO_BALANCE_RECORD");
    }

    @Test
    void overlapTypeRangeYearAndPeopleRules() {
        assertThat(run("ANNUAL", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 2), DAVID, true).violations())
                .containsExactly("OVERLAPPING_REQUEST");
        assertThat(run("SICK", LocalDate.of(2026, 11, 30), LocalDate.of(2026, 11, 30), DAVID, false).violations())
                .containsExactly("UNSUPPORTED_LEAVE_TYPE");
        assertThat(run(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 11, 30)).violations()).containsExactly("INVALID_DATE_RANGE");
        assertThat(run(null, LocalDate.of(2026, 11, 30)).violations()).containsExactly("INVALID_DATE_RANGE");
        assertThat(run(LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 4)).violations()).contains("CROSS_YEAR_NOT_SUPPORTED");
        assertThat(run(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 12, 31)).violations()).contains("EXCEEDS_MAX_PER_REQUEST");
        var inactive = LeaveRules.validate(new LeaveRules.Input("ANNUAL", LocalDate.of(2026, 11, 30),
                LocalDate.of(2026, 11, 30), TODAY, HOLIDAYS, 10, DAVID, false, false, false));
        assertThat(inactive.violations()).containsExactly("EMPLOYEE_NOT_ACTIVE", "NO_APPROVER");
    }

    @Test
    void hugeRangeIsRejectedWithoutIteratingEveryDay() {
        var r = run(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 25).plusYears(1000));
        assertThat(r.violations()).contains("CROSS_YEAR_NOT_SUPPORTED", "EXCEEDS_MAX_PER_REQUEST");
        assertThat(r.workingDays()).isZero();
    }

    @Test
    void exactlyTenWorkingDaysIsAllowed() {
        // 2026-11-30 .. 2026-12-11 = 10 working days
        assertThat(run(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 11)).valid()).isTrue();
    }
}
