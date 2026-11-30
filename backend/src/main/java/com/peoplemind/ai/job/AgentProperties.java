package com.peoplemind.ai.job;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * agent runtime settings, bound from {@code peoplemind.agent}.
 *
 * @param leaseSeconds             worker lease (JOB_LEASE_SECONDS, 180)
 * @param maxAttempts              claims per job (JOB_MAX_ATTEMPTS, 3)
 * @param hrMaxRunSeconds          maximum active run of an HR job (10 min)
 * @param reportMaxRunSeconds      maximum active run of a report job (15 min)
 * @param queueTtlSeconds          a job nobody claims within this time expires (no worker running)
 * @param maxToolCallsPerRun       MCP tool calls per execution (12), enforced by the MCP server
 * @param maxModelCallsPerRun      Model Gateway calls per execution (router + one repair + report writer x2)
 * @param maxActiveJobsPerUser     queued / running jobs per user (resource limit)
 * @param maxStreamsPerUser        concurrent SSE event streams per user
 * @param sseHeartbeatSeconds      SSE heartbeat (15 s)
 * @param ssePollMillis            how often an open event stream looks for new events
 * @param sseTimeoutSeconds        maximum lifetime of one event stream (clients reconnect with Last-Event-ID)
 * @param recoveryIntervalMillis   lease-recovery sweep interval
 * @param maxModelPromptChars      upper bound for system + user prompt sent through the internal gateway
 * @param maxModelOutputTokens     upper bound for maxOutputTokens requested by the worker
 * @param maxResponseSchemaBytes   upper bound for the JSON schema the worker may request
 */
@ConfigurationProperties(prefix = "peoplemind.agent")
public record AgentProperties(int leaseSeconds, int maxAttempts, int hrMaxRunSeconds, int reportMaxRunSeconds,
        int queueTtlSeconds, int maxToolCallsPerRun, int maxModelCallsPerRun, int maxActiveJobsPerUser,
        int maxStreamsPerUser, int sseHeartbeatSeconds, int ssePollMillis, int sseTimeoutSeconds,
        long recoveryIntervalMillis, int maxModelPromptChars, int maxModelOutputTokens, int maxResponseSchemaBytes) {

    public AgentProperties {
        if (leaseSeconds < 30 || maxAttempts < 1 || maxAttempts > 3 || maxToolCallsPerRun < 1
                || maxModelCallsPerRun < 1 || maxActiveJobsPerUser < 1 || sseHeartbeatSeconds < 1) {
            throw new IllegalArgumentException("invalid peoplemind.agent settings");
        }
    }

    public int maxRunSeconds(JobType type) {
        return type == JobType.REPORT_AGENT ? reportMaxRunSeconds : hrMaxRunSeconds;
    }
}
