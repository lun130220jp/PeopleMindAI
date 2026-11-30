package com.peoplemind.ai.common.security;

/** Tenant role codes (contract RoleCode). HR = HR Officer. */
public enum RoleCode {
    EMPLOYEE, MANAGER, HR, HR_MANAGER, ADMIN, REPORT_SCHEDULER;

    public String authority() {
        return "ROLE_" + name();
    }
}
