package com.peoplemind.ai.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.mcp.security.DelegationTokenService;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import com.peoplemind.ai.support.TestSecrets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import com.peoplemind.ai.common.security.UserTokenService;

/** login, token validation, revocation, rate limiting and the error envelope. */
class AuthSecurityIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;
    @Autowired
    DelegationTokenService delegation;
    @Autowired
    JwtEncoder encoder;
    @Autowired
    PeopleMindProperties props;
    @Autowired
    JdbcClient jdbc;
    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port);
    }

    @Test
    void loginReturnsBearerTokenAndIdentityWithoutSecrets() {
        String token = api.token("apex", "sam");
        var me = api.get("/api/v1/auth/me", token);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().path("username").asString()).isEqualTo("sam");
        assertThat(me.json().path("tenantCode").asString()).isEqualTo("apex");
        assertThat(me.json().path("roles").toString()).contains("HR_MANAGER");
        assertThat(me.raw()).doesNotContain("password").doesNotContain("hash");
    }

    @Test
    void tenantCodeIsCaseInsensitiveAndWrongCredentialsGiveOneGenericError() {
        var ok = api.login("APEX", "Mary", TestSecrets.demoPassword("apex", "mary"));
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.json().path("tokenType").asString()).isEqualTo("Bearer");
        assertThat(ok.json().path("expiresIn").asLong()).isEqualTo(1800);

        var wrongPassword = api.login("apex", "mary", "Wrong-password-1");
        var unknownUser = api.login("apex", "nobody-here", "Wrong-password-1");
        var unknownTenant = api.login("zzz", "mary", TestSecrets.demoPassword("apex", "mary"));
        // a user of another tenant cannot log in through the wrong tenant code
        var crossTenant = api.login("nova", "mary", TestSecrets.demoPassword("apex", "mary"));
        for (var r : List.of(wrongPassword, unknownUser, unknownTenant, crossTenant)) {
            assertThat(r.status()).isEqualTo(401);
            assertThat(r.errorCode()).isEqualTo("INVALID_CREDENTIALS");
            assertThat(r.json().path("detail").asString()).isEqualTo(wrongPassword.json().path("detail").asString());
            assertThat(r.json().path("traceId").asString()).isNotBlank();
            assertThat(r.headers().getContentType().toString()).contains("application/problem+json");
        }
        Integer failures = jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'AUTH_LOGIN' AND result = 'FAILURE'")
                .query(Integer.class).single();
        assertThat(failures).isGreaterThanOrEqualTo(4);
        // the attempted password never reaches the audit trail
        Integer leaked = jdbc.sql("SELECT count(*) FROM audit_logs WHERE details::text LIKE '%Wrong-password-1%'")
                .query(Integer.class).single();
        assertThat(leaked).isZero();
    }

    @Test
    void loginIsRateLimitedPerIpAndUsername() {
        String user = "ratelimit-" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 5; i++) {
            assertThat(api.login("apex", user, "Wrong-password-1").status()).isEqualTo(401);
        }
        var limited = api.login("apex", user, "Wrong-password-1");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.errorCode()).isEqualTo("RATE_LIMITED");
        assertThat(Long.parseLong(limited.headers().getFirst("Retry-After"))).isBetween(1L, 61L);
        // a spoofed X-Forwarded-For from an untrusted peer does not reset the bucket
        var spoofed = api.send(HttpMethod.POST, "/api/v1/auth/login", null,
                Api.json(Map.of("tenantCode", "apex", "username", user, "password", "Wrong-password-1")),
                Map.of("X-Forwarded-For", "203.0.113.9"));
        assertThat(spoofed.status()).isEqualTo(429);
    }

    @Test
    void missingTamperedExpiredAndForeignTokensAreRejected() {
        assertThat(api.get("/api/v1/auth/me", null).status()).isEqualTo(401);
        var missing = api.get("/api/v1/hr/employees/me", null);
        assertThat(missing.errorCode()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(missing.headers().getFirst("WWW-Authenticate")).startsWith("Bearer");

        String good = api.token("apex", "sam");
        String[] p = good.split("\\.");
        String tampered = p[0] + "." + p[1].substring(0, p[1].length() - 3) + "abc." + p[2];
        assertThat(api.get("/api/v1/auth/me", tampered).status()).isEqualTo(401);
        assertThat(api.get("/api/v1/auth/me", "garbage").status()).isEqualTo(401);

        UUID tenant = UUID.fromString("a4bad9cb-5465-5512-8406-0a09541ccc0a");
        UUID sam = UUID.fromString("518dec50-7a5a-53d6-9c49-5a3dfd132eb2");
        var expired = new UserTokenService(encoder, props,
                Clock.fixed(Instant.now().minus(Duration.ofHours(3)), ZoneOffset.UTC)).issue(sam, tenant);
        assertThat(api.get("/api/v1/auth/me", expired.value()).status()).isEqualTo(401);

        // a delegation (MCP) token for the same user is not a web token
        String mcp = delegation.issue(UUID.randomUUID(), tenant, sam, List.of("mcp:tools")).token();
        assertThat(api.get("/api/v1/auth/me", mcp).status()).isEqualTo(401);
        // and a web token is not accepted by the MCP endpoint
        var mcpCall = api.send(HttpMethod.POST, "/internal/mcp", good,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}",
                Map.of("Accept", "application/json, text/event-stream"));
        assertThat(mcpCall.status()).isEqualTo(401);
    }

    @Test
    void tokenOfUnknownUserOrForgedTenantIsRejected() {
        UUID tenant = UUID.fromString("a4bad9cb-5465-5512-8406-0a09541ccc0a");
        UUID nova = UUID.fromString("3473066c-5cca-5f33-a348-9f6d4df399f5");
        UUID sam = UUID.fromString("518dec50-7a5a-53d6-9c49-5a3dfd132eb2");
        var service = new UserTokenService(encoder, props, Clock.systemUTC());
        assertThat(api.get("/api/v1/auth/me", service.issue(UUID.randomUUID(), tenant).value()).status()).isEqualTo(401);
        // sam's id with the Nova tenant id (signed by us) still does not resolve to an account
        assertThat(api.get("/api/v1/auth/me", service.issue(sam, nova).value()).status()).isEqualTo(401);
    }

    @Test
    void logoutRevokesTheTokenAndDisabledUsersLoseAccess() {
        var login = api.login("nova", "jack", TestSecrets.demoPassword("nova", "jack"));
        String token = login.json().path("accessToken").asString();
        assertThat(api.get("/api/v1/auth/me", token).status()).isEqualTo(200);
        assertThat(api.post("/api/v1/auth/logout", token, null).status()).isEqualTo(204);
        var after = api.get("/api/v1/auth/me", token);
        assertThat(after.status()).isEqualTo(401);

        // Nova admin creates a user, the user logs in, then gets disabled: token and login stop working
        String admin = api.token("nova", "tom");
        String uname = "temp" + UUID.randomUUID().toString().substring(0, 6);
        var created = api.post("/api/v1/users", admin, Api.json(Map.of("username", uname, "displayName", "Temp User",
                "password", "Temp-password-2026", "roles", List.of("EMPLOYEE"))));
        assertThat(created.status()).isEqualTo(201);
        String id = created.json().path("userId").asString();
        String userToken = api.login("nova", uname, "Temp-password-2026").json().path("accessToken").asString();
        assertThat(api.get("/api/v1/auth/me", userToken).status()).isEqualTo(200);
        assertThat(api.patch("/api/v1/users/" + id + "/status", admin, "{\"enabled\":false}").status()).isEqualTo(200);
        assertThat(api.get("/api/v1/auth/me", userToken).status()).isEqualTo(401);
        var disabledLogin = api.login("nova", uname, "Temp-password-2026");
        assertThat(disabledLogin.status()).isEqualTo(401);
        assertThat(disabledLogin.errorCode()).isEqualTo("INVALID_CREDENTIALS");
    }

    @Test
    void errorEnvelopeForValidationUnknownPropertiesAndMalformedJson() {
        String token = api.token("apex", "sam");
        var unknownProperty = api.post("/api/v1/hr/leave-requests/validate", token,
                "{\"leaveType\":\"ANNUAL\",\"startDate\":\"2026-12-01\",\"endDate\":\"2026-12-01\",\"employeeId\":\"x\"}");
        assertThat(unknownProperty.status()).isEqualTo(400);
        assertThat(unknownProperty.errorCode()).isEqualTo("MALFORMED_REQUEST");
        var malformed = api.post("/api/v1/hr/leave-requests/validate", token, "{not json");
        assertThat(malformed.status()).isEqualTo(400);
        var invalid = api.post("/api/v1/hr/leave-requests/validate", token,
                "{\"leaveType\":\"HOLIDAY\",\"startDate\":\"2026-12-01\",\"endDate\":\"2026-12-01\"}");
        assertThat(invalid.status()).isEqualTo(400);
        assertThat(invalid.errorCode()).isEqualTo("VALIDATION_FAILED");
        assertThat(invalid.json().path("traceId").asString()).isNotBlank();
        assertThat(invalid.json().path("type").asString()).startsWith("urn:peoplemind:error:");
        // internal details (stack traces, SQL) never leak
        assertThat(malformed.raw()).doesNotContain("Exception").doesNotContain("at com.");
    }
}
