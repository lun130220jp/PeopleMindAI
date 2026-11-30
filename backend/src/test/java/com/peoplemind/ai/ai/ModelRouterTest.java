package com.peoplemind.ai.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.ai.ModelRouter.Decision;
import com.peoplemind.ai.ai.ModelRouter.Policy;
import com.peoplemind.ai.ai.ModelRouter.Preference;
import com.peoplemind.ai.ai.ModelRouter.Provider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** static routing table, row by row (unit level of E2E-15; end to end: LocalModelUnavailableIT). */
class ModelRouterTest {

    static final Policy PUBLIC_CLOUD = new Policy(true, true);

    @ParameterizedTest
    @EnumSource(value = Classification.class, names = {"INTERNAL", "CONFIDENTIAL", "RESTRICTED"})
    void nonPublicDataNeverReachesTheCloud(Classification c) {
        // even a (misconfigured) permissive policy row cannot send non-public data to the cloud
        Decision cloud = ModelRouter.decide(c, Preference.CLOUD, PUBLIC_CLOUD, true, true);
        assertThat(cloud.allowed()).isFalse();
        assertThat(cloud.errorCode()).isEqualTo("MODEL_POLICY_DENIED");
        assertThat(cloud.status().value()).isEqualTo(403);
        Decision fallback = ModelRouter.decide(c, Preference.AUTO, PUBLIC_CLOUD, false, true);
        assertThat(fallback.allowed()).isFalse();
        assertThat(fallback.errorCode()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(ModelRouter.decide(c, Preference.AUTO, PUBLIC_CLOUD, true, true).provider()).isEqualTo(Provider.LOCAL);
    }

    @Test
    void publicDataMayUseTheCloudOnlyWhenPolicyAndConfigurationAllowIt() {
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.CLOUD, PUBLIC_CLOUD, true, true).provider())
                .isEqualTo(Provider.CLOUD);
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.CLOUD, Policy.LOCAL_ONLY, true, true).errorCode())
                .isEqualTo("MODEL_POLICY_DENIED");
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.CLOUD, PUBLIC_CLOUD, true, false).errorCode())
                .isEqualTo("MODEL_UNAVAILABLE");
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.AUTO, PUBLIC_CLOUD, false, true).provider())
                .isEqualTo(Provider.CLOUD);
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.AUTO, new Policy(true, false), false, true)
                .errorCode()).isEqualTo("MODEL_UNAVAILABLE");
    }

    @Test
    void localPreferenceNeverFallsBackToTheCloud() {
        assertThat(ModelRouter.decide(Classification.PUBLIC, Preference.LOCAL, PUBLIC_CLOUD, false, true).errorCode())
                .isEqualTo("MODEL_UNAVAILABLE");
    }

    @Test
    void missingInputsFailClosed() {
        Decision d = ModelRouter.decide(null, null, null, false, true);
        assertThat(d.allowed()).isFalse();
        assertThat(ModelRouter.decide(null, Preference.CLOUD, null, true, true).errorCode())
                .isEqualTo("MODEL_POLICY_DENIED");
    }

    @Test
    void effectiveClassificationIsTheMaximum() {
        assertThat(Classification.effective(java.util.List.of(Classification.PUBLIC, Classification.CONFIDENTIAL,
                Classification.INTERNAL))).isEqualTo(Classification.CONFIDENTIAL);
    }
}
