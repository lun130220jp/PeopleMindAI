package com.peoplemind.ai.hr;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Deterministic leave business rules. Pure functions only: all inputs, including
 * "today" and the holiday calendar, are passed in so every rule is unit-testable and the LLM never decides numbers.
 */
public final class LeaveRules {

    /** Calendar span guard: no valid request (max 10 working days) can span more than this many days. */
    public static final int MAX_CALENDAR_SPAN_DAYS = 62;

    private LeaveRules() {
    }

    /** Monday–Friday, excluding the tenant's demo-calendar holidays. Inclusive range. */
    public static int workingDays(LocalDate start, LocalDate end, Set<LocalDate> holidays) {
        if (start == null || end == null || end.isBefore(start)) {
            return 0;
        }
        int days = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            DayOfWeek dow = d.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !holidays.contains(d)) {
                days++;
            }
        }
        return days;
    }

    public static Result validate(Input in) {
        List<String> violations = new ArrayList<>();
        if (!"ANNUAL".equals(in.leaveType())) {
            violations.add("UNSUPPORTED_LEAVE_TYPE");
        }
        if (in.start() == null || in.end() == null || in.end().isBefore(in.start())) {
            violations.add("INVALID_DATE_RANGE");
            return new Result(0, null, null, violations);
        }
        if (in.start().isBefore(in.today())) {
            violations.add("PAST_DATE");
        }
        if (in.start().getYear() != in.end().getYear()) {
            violations.add("CROSS_YEAR_NOT_SUPPORTED");
        }
        if (ChronoUnit.DAYS.between(in.start(), in.end()) + 1 > MAX_CALENDAR_SPAN_DAYS) {
            violations.add("EXCEEDS_MAX_PER_REQUEST");
            return new Result(0, null, null, violations);
        }
        int days = workingDays(in.start(), in.end(), in.holidays());
        if (days < 1) {
            violations.add("NO_WORKING_DAYS");
        } else if (days > in.maxDaysPerRequest()) {
            violations.add("EXCEEDS_MAX_PER_REQUEST");
        }
        Integer available = null;
        Integer after = null;
        if (in.balance() == null) {
            violations.add("NO_BALANCE_RECORD");
        } else {
            available = in.balance().available();
            after = available - days;
            if (days > available) {
                violations.add("INSUFFICIENT_BALANCE");
            }
        }
        if (in.overlapping()) {
            violations.add("OVERLAPPING_REQUEST");
        }
        if (!in.employeeActive()) {
            violations.add("EMPLOYEE_NOT_ACTIVE");
        }
        if (!in.approverAvailable()) {
            violations.add("NO_APPROVER");
        }
        return new Result(days, available, after, violations);
    }

    public record Balance(int entitlement, int approved, int reserved) {
        public int available() {
            return entitlement - approved - reserved;
        }
    }

    /**
     * @param overlapping       true if a PENDING_APPROVAL or APPROVED request of the same employee overlaps
     * @param approverAvailable true if the employee has a direct manager with an enabled user account
     */
    public record Input(String leaveType, LocalDate start, LocalDate end, LocalDate today, Set<LocalDate> holidays,
            int maxDaysPerRequest, Balance balance, boolean overlapping, boolean employeeActive,
            boolean approverAvailable) {
    }

    public record Result(int workingDays, Integer availableBefore, Integer availableAfter, List<String> violations) {
        public Result {
            violations = List.copyOf(violations);
        }

        public boolean valid() {
            return violations.isEmpty();
        }
    }
}
