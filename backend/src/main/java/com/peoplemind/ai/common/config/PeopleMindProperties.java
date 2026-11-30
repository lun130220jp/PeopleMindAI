package com.peoplemind.ai.common.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Application-level configuration, bound from {@code peoplemind.*}. */
@ConfigurationProperties(prefix = "peoplemind")
public record PeopleMindProperties(String timezone, boolean demoMode, String demoClockDate,
        Security security, Ai ai, Seed seed) {

    public record Security(String jwtPrivateKeyPath, String jwtPublicKeyPath, String issuer, String audience,
            long tokenTtlSeconds, long delegationTokenTtlSeconds, String agentServiceSecret,
            String n8nServiceSecret, String corsAllowedOrigins, int loginAttemptsPerMinute,
            List<String> trustedProxyHosts, int bcryptStrength) {
    }

    public record Ai(boolean cloudEnabled, int localTimeoutSeconds, int cloudTimeoutSeconds) {
    }

    /**
     * Demo dataset loading. Only active when {@code demoMode} is true.
     *
     * @param dataPath        directory containing manifest.json and seed/
     * @param credentialsPath locally generated demo credential file (never in Git)
     */
    public record Seed(boolean enabled, String dataPath, String credentialsPath) {
    }
}
