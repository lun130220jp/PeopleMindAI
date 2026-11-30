package com.peoplemind.ai.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Audit AUD-B5: on Kubernetes Spring Boot switches the container's forwarded-header handling on by itself (Tomcat
 * RemoteIpValve, which trusts every private address), so any pod could claim to be 127.0.0.1. The application
 * configuration must pin the strategy to {@code none}; ClientIpResolver handles X-Forwarded-For from Nginx itself.
 */
class ForwardedHeadersConfigTest {

    @Test
    void forwardedHeaderStrategyIsPinnedToNone() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        Object strategy = sources.stream().map(s -> s.getProperty("server.request.header.forwarded.strategy"))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        assertThat(strategy).hasToString("none");
    }
}
