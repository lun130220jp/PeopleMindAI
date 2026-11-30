package com.peoplemind.ai.job;

import java.util.List;

/**
 * Agent job types executed by the Python worker (the Java-owned DOCUMENT_INGESTION / REPORT_EXPORT jobs share the
 * table but are never claimable through the internal agent API). The scopes are the only permissions a delegation
 * token of this job type can carry; the MCP server checks them per tool.
 */
public enum JobType {
    HR_AGENT(List.of(Scopes.MCP_TOOLS, Scopes.HR_READ, Scopes.KNOWLEDGE_READ)),
    REPORT_AGENT(List.of(Scopes.MCP_TOOLS, Scopes.REPORT_READ, Scopes.KNOWLEDGE_READ));

    private final List<String> scopes;

    JobType(List<String> scopes) {
        this.scopes = scopes;
    }

    public List<String> scopes() {
        return scopes;
    }

    /**
     * Scopes of one job (ADR-017): only a LEAVE_APPLICATION job may create a leave draft, so a balance or status
     * question can never write anything, even if the model calls prepare_leave_draft. Likewise only a
     * REPORT_GENERATION job may store a report draft (ADR-018); a REPORT_STATUS job only reads.
     */
    public List<String> scopes(String intent) {
        String extra = this == HR_AGENT && "LEAVE_APPLICATION".equals(intent) ? Scopes.LEAVE_DRAFT
                : this == REPORT_AGENT && "REPORT_GENERATION".equals(intent) ? Scopes.REPORT_DRAFT : null;
        if (extra != null) {
            List<String> s = new java.util.ArrayList<>(scopes);
            s.add(extra);
            return List.copyOf(s);
        }
        return scopes;
    }

    /** Public intents (contract CreateAgentJobRequest) and the job type that executes them. */
    public static JobType forIntent(String intent) {
        return switch (intent) {
            case "LEAVE_BALANCE", "LEAVE_APPLICATION", "LEAVE_STATUS" -> HR_AGENT;
            case "REPORT_GENERATION", "REPORT_STATUS" -> REPORT_AGENT;
            default -> throw new IllegalArgumentException("unsupported intent");
        };
    }

    public static final class Scopes {
        public static final String MCP_TOOLS = "mcp:tools";
        public static final String HR_READ = "hr:read";
        public static final String KNOWLEDGE_READ = "knowledge:read";
        public static final String REPORT_READ = "report:read";
        public static final String LEAVE_DRAFT = "leave:draft";
        public static final String REPORT_DRAFT = "report:draft";

        private Scopes() {
        }
    }
}
