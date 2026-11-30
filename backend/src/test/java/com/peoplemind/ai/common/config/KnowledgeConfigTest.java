package com.peoplemind.ai.common.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**: inconsistent upload limits fail startup instead of silently disagreeing. */
class KnowledgeConfigTest {

    @Test
    void uploadLimitsMustAgree() {
        assertThatCode(() -> KnowledgeConfig.checkUploadLimits(DataSize.ofMegabytes(10), DataSize.ofMegabytes(10),
                DataSize.ofMegabytes(11))).doesNotThrowAnyException();
        assertThatThrownBy(() -> KnowledgeConfig.checkUploadLimits(DataSize.ofMegabytes(10), DataSize.ofMegabytes(20),
                DataSize.ofMegabytes(21))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KnowledgeConfig.checkUploadLimits(DataSize.ofMegabytes(20), DataSize.ofMegabytes(20),
                DataSize.ofMegabytes(11))).isInstanceOf(IllegalStateException.class);
    }
}
