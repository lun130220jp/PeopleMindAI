package com.peoplemind.ai.common.security;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.mcp.security.DelegationTokenService;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.AbstractPreAuthenticatedProcessingFilter;

/**
 * Security filter chains. Order matters: the most specific matcher first.
 * <ol>
 *   <li>/internal/mcp — delegation tokens only (aud=peoplemind-mcp).</li>
 *   <li>/internal/v1 — service credentials only.</li>
 *   <li>/api/v1 — user access tokens only (aud=peoplemind-web), principal reloaded from the DB per request.</li>
 *   <li>everything else — deny by default.</li>
 * </ol>
 */
@Configuration
@EnableConfigurationProperties(PeopleMindProperties.class)
@org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public JwtDecoder delegationTokenDecoder(RSAPublicKey publicKey, PeopleMindProperties props) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        // Spring fills a missing iat with exp-1s, so presence of iat/exp is checked on the raw claims.
        MappedJwtClaimSetConverter defaults = MappedJwtClaimSetConverter.withDefaults(Map.of());
        decoder.setClaimSetConverter(raw -> {
            if (!raw.containsKey("iat") || !raw.containsKey("exp")) {
                throw new BadJwtException("exp and iat are required");
            }
            return defaults.convert(raw);
        });
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(props.security().issuer()),
                // exactly the MCP audience: a token that is also valid for the web audience is rejected (L5)
                new JwtClaimValidator<java.util.List<String>>("aud",
                        aud -> aud != null && aud.equals(java.util.List.of(DelegationTokenService.MCP_AUDIENCE))),
                new JwtClaimValidator<String>("tenant_id", v -> v != null && !v.isBlank()),
                new JwtClaimValidator<String>("job_id", v -> v != null && !v.isBlank()),
                new JwtClaimValidator<String>("jti", v -> v != null && !v.isBlank()),
                // exp and iat are mandatory and the lifetime may not exceed the configured TTL (+5 s skew).
                maxLifetimeValidator(props.security().delegationTokenTtlSeconds() + 5));
        decoder.setJwtValidator(validator);
        return decoder;
    }

    /**
     * Decoder for user access tokens on /api/v1. The audience must be exactly peoplemind-web and a
     * delegation token (job_id claim) is never accepted here, so an MCP token cannot be replayed against /api.
     */
    @Bean
    public JwtDecoder userTokenDecoder(RSAPublicKey publicKey, PeopleMindProperties props) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        MappedJwtClaimSetConverter defaults = MappedJwtClaimSetConverter.withDefaults(Map.of());
        decoder.setClaimSetConverter(raw -> {
            if (!raw.containsKey("iat") || !raw.containsKey("exp") || !raw.containsKey("jti") || !raw.containsKey("sub")) {
                throw new BadJwtException("sub, jti, exp and iat are required");
            }
            if (raw.containsKey("job_id") || raw.containsKey("scope")) {
                throw new BadJwtException("delegation tokens are not accepted for user APIs");
            }
            return defaults.convert(raw);
        });
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(props.security().issuer()),
                new JwtClaimValidator<java.util.List<String>>("aud",
                        aud -> aud != null && aud.equals(java.util.List.of(props.security().audience()))),
                new JwtClaimValidator<String>("tenant_id", v -> v != null && !v.isBlank()),
                maxLifetimeValidator(props.security().tokenTtlSeconds() + 5)));
        return decoder;
    }

    static OAuth2TokenValidator<Jwt> maxLifetimeValidator(long maxSeconds) {
        return jwt -> {
            if (jwt.getExpiresAt() == null || jwt.getIssuedAt() == null) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "exp and iat are required", null));
            }
            long lifetime = jwt.getExpiresAt().getEpochSecond() - jwt.getIssuedAt().getEpochSecond();
            return lifetime > 0 && lifetime <= maxSeconds
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "token lifetime too long", null));
        };
    }

    @Bean
    @Order(1)
    SecurityFilterChain mcpChain(HttpSecurity http, @Qualifier("delegationTokenDecoder") JwtDecoder delegationTokenDecoder) throws Exception {
        http.securityMatcher("/internal/mcp", "/internal/mcp/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().hasAuthority("SCOPE_mcp:tools"))
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(delegationTokenDecoder)));
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain internalServiceChain(HttpSecurity http, PeopleMindProperties props) throws Exception {
        Map<String, String> principalSecrets = new HashMap<>();
        principalSecrets.put("AGENT_SERVICE", props.security().agentServiceSecret());
        principalSecrets.put("N8N_SERVICE", props.security().n8nServiceSecret());
        http.securityMatcher("/internal/v1/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(ServiceCredentialFilter.fromPrincipalSecrets(principalSecrets), AbstractPreAuthenticatedProcessingFilter.class)
                .exceptionHandling(e -> e.authenticationEntryPoint(
                        new org.springframework.security.web.authentication.HttpStatusEntryPoint(
                                org.springframework.http.HttpStatus.UNAUTHORIZED)))
                // Each principal may only reach its own endpoint family.
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/internal/v1/jobs/**", "/internal/v1/model/**").hasRole("AGENT_SERVICE")
                        .requestMatchers("/internal/v1/workflow/**").hasRole("N8N_SERVICE")
                        .anyRequest().denyAll());
        return http.build();
    }

    @Bean
    @Order(3)
    SecurityFilterChain userApiChain(HttpSecurity http, @Qualifier("userTokenDecoder") JwtDecoder userTokenDecoder,
            UserJwtAuthenticationConverter converter, SecurityProblemHandlers problems) throws Exception {
        http.securityMatcher("/api/v1/**")
                // stateless bearer-token API: no cookies are used, so CSRF does not apply (ADR-004)
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .exceptionHandling(e -> e.authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied()))
                .authorizeHttpRequests(a -> a
                        // the completion dispatch of an SSE response that was already authorised on REQUEST dispatch
                        .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers("/api/v1/users/**", "/api/v1/users", "/api/v1/roles",
                                "/api/v1/groups", "/api/v1/groups/**", "/api/v1/audit-logs", "/api/v1/audit-logs/**",
                                "/api/v1/model-policies", "/api/v1/outbox-events", "/api/v1/outbox-events/**",
                                "/api/v1/ai-usage", "/api/v1/evaluation-runs")
                        .hasRole("ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(o -> o
                        .authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied())
                        .jwt(j -> j.decoder(userTokenDecoder).jwtAuthenticationConverter(converter)));
        return http.build();
    }

    @Bean
    @Order(10)
    SecurityFilterChain defaultChain(HttpSecurity http, MetricsScrapeAccess metricsAccess) throws Exception {
        http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        // error dispatches carry no data (include-message/stacktrace=never) and must not
                        // mask the real status of the original request with a 403
                        .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/health").permitAll()
                        // Metrics contain no business content and nginx blocks /actuator. Inside the network only
                        // Prometheus (bearer METRICS_SCRAPE_TOKEN) or loopback may read them (audit AUD-B1).
                        .requestMatchers("/actuator/prometheus").access(metricsAccess)
                        .anyRequest().denyAll());
        return http.build();
    }
}
