package com.peoplemind.ai.job;

import com.peoplemind.ai.hr.AgentLeaveService;
import com.peoplemind.ai.hr.AgentLeaveService.Reconciled;
import com.peoplemind.ai.report.ReportAgentService;
import java.util.UUID;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Called right after any terminal failure of an agent job: a failed job must never diverge from its business
 * object (leave request, report). Each service only acts on its own job type and returns NONE otherwise.
 */
@Component
public class JobReconciliation {

    private final AgentLeaveService agentLeave;
    private final ReportAgentService reportAgent;

    public JobReconciliation(@Lazy AgentLeaveService agentLeave, @Lazy ReportAgentService reportAgent) {
        this.agentLeave = agentLeave;
        this.reportAgent = reportAgent;
    }

    public Reconciled reconcileFailedJob(UUID tenantId, UUID jobId, boolean mayRevive) {
        Reconciled r = agentLeave.reconcileFailedJob(tenantId, jobId, mayRevive);
        if (r != Reconciled.NONE) {
            return r;
        }
        return reportAgent.reconcileFailedJob(tenantId, jobId, mayRevive);
    }
}
