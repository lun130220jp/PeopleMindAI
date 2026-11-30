package com.peoplemind.ai.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.peoplemind.ai.common.error.ApiException;
import org.junit.jupiter.api.Test;

class AgentJobControllerTest {

    @Test
    void lastEventIdParsing() {
        assertThat(AgentJobController.parseLastEventId(null)).isZero();
        assertThat(AgentJobController.parseLastEventId(" 17 ")).isEqualTo(17);
        assertThatThrownBy(() -> AgentJobController.parseLastEventId("-1")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> AgentJobController.parseLastEventId("abc")).isInstanceOf(ApiException.class);
    }

    @Test
    void intentsMapToJobTypes() {
        assertThat(JobType.forIntent("LEAVE_BALANCE")).isEqualTo(JobType.HR_AGENT);
        assertThat(JobType.forIntent("REPORT_STATUS")).isEqualTo(JobType.REPORT_AGENT);
        assertThatThrownBy(() -> JobType.forIntent("APPROVE_LEAVE")).isInstanceOf(IllegalArgumentException.class);
    }
}
