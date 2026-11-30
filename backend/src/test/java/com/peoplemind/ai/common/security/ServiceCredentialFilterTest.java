package com.peoplemind.ai.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class ServiceCredentialFilterTest {

    static final String AGENT = "a".repeat(64);
    static final String N8N = "b".repeat(64);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    Authentication run(ServiceCredentialFilter filter, String header) throws Exception {
        var request = new MockHttpServletRequest("POST", "/internal/v1/x");
        if (header != null) {
            request.addHeader("Authorization", header);
        }
        final Authentication[] seen = new Authentication[1];
        var chain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seen[0] = SecurityContextHolder.getContext().getAuthentication();
            }
        };
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        return seen[0];
    }

    ServiceCredentialFilter filter() {
        return ServiceCredentialFilter.fromPrincipalSecrets(Map.of("AGENT_SERVICE", AGENT, "N8N_SERVICE", N8N));
    }

    @Test
    void eachSecretMapsToItsOwnPrincipalOnly() throws Exception {
        assertThat(run(filter(), "Service " + AGENT).getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_AGENT_SERVICE");
        SecurityContextHolder.clearContext();
        assertThat(run(filter(), "Service " + N8N).getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_N8N_SERVICE");
    }

    @Test
    void missingWrongOrDifferentSchemeIsNotAuthenticated() throws Exception {
        assertThat(run(filter(), null)).isNull();
        assertThat(run(filter(), "Service wrong")).isNull();
        assertThat(run(filter(), "Bearer " + AGENT)).isNull();
        assertThat(run(filter(), "Service " + AGENT.substring(1))).isNull();
    }

    @Test
    void blankSecretDisablesThePrincipal() throws Exception {
        var m = new HashMap<String, String>();
        m.put("AGENT_SERVICE", AGENT);
        m.put("N8N_SERVICE", "");
        var f = ServiceCredentialFilter.fromPrincipalSecrets(m);
        assertThat(run(f, "Service ")).isNull();
    }

    @Test
    void sharedSecretIsRejectedAtStartup() {
        assertThatThrownBy(() -> ServiceCredentialFilter.fromPrincipalSecrets(
                Map.of("AGENT_SERVICE", AGENT, "N8N_SERVICE", AGENT)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("different secrets");
    }

    @Test
    void shortSecretIsRejectedAtStartup() {
        assertThatThrownBy(() -> ServiceCredentialFilter.fromPrincipalSecrets(Map.of("AGENT_SERVICE", "short")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shorter");
    }
}
