package com.peoplemind.ai.job;

import java.util.Set;

/** Contract JobStatus (V007 ck_agent_jobs_status). */
public enum JobStatus {
    QUEUED, RUNNING, WAITING_USER_CONFIRMATION, WAITING_APPROVAL, RESUMING, SUCCEEDED, FAILED, CANCELLED, EXPIRED;

    public static final Set<JobStatus> ACTIVE = Set.of(QUEUED, RUNNING, RESUMING, WAITING_USER_CONFIRMATION,
            WAITING_APPROVAL);

    /** Paused for a human (ADR-017); no worker holds the job. */
    public boolean waiting() {
        return this == WAITING_USER_CONFIRMATION || this == WAITING_APPROVAL;
    }

    public boolean terminal() {
        return !ACTIVE.contains(this);
    }
}
