package com.peoplemind.ai.common.security;

import java.util.Set;
import java.util.TreeSet;

/**
 * Coarse permission strings returned by /auth/me so the frontend can hide unavailable actions. They are a UI
 * hint only: every endpoint re-checks roles, ownership and ACLs on the server.
 */
public final class RolePermissions {

    private RolePermissions() {
    }

    public static Set<String> of(Set<RoleCode> roles) {
        Set<String> p = new TreeSet<>();
        p.add("knowledge:read");
        p.add("chat:use");
        if (roles.contains(RoleCode.EMPLOYEE)) {
            p.add("leave:read:own");
            p.add("leave:submit:own");
        }
        if (roles.contains(RoleCode.MANAGER) || roles.contains(RoleCode.HR_MANAGER)) {
            p.add("approval:decide:assigned");
        }
        if (roles.contains(RoleCode.MANAGER)) {
            p.add("report:generate:department");
        }
        if (roles.contains(RoleCode.HR) || roles.contains(RoleCode.HR_MANAGER)) {
            p.add("leave:read:tenant");
            p.add("employee:read:tenant");
            p.add("knowledge:manage");
        }
        if (roles.contains(RoleCode.HR_MANAGER)) {
            // tenant-wide reports are an HR Manager action; an HR Officer cannot generate them
            p.add("report:generate:tenant");
            p.add("report:approve");
        }
        if (roles.contains(RoleCode.ADMIN)) {
            p.add("user:manage");
            p.add("group:manage");
            p.add("model-policy:manage");
            p.add("audit:read");
        }
        if (roles.contains(RoleCode.REPORT_SCHEDULER)) {
            p.add("report:schedule");
        }
        return p;
    }
}
