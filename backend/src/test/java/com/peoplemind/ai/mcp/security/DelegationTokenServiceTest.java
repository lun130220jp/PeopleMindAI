package com.peoplemind.ai.mcp.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.common.security.SecurityConfig;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

class DelegationTokenServiceTest {

    static RSAPublicKey publicKey;
    static RSAPrivateKey privateKey;
    static NimbusJwtEncoder encoder;
    static final PeopleMindProperties PROPS = new PeopleMindProperties("Asia/Hong_Kong", false, null,
            new PeopleMindProperties.Security(null, null, "peoplemind", "peoplemind-web", 1800, 300, null, null, null,
                    5, java.util.List.of(), 12),
            new PeopleMindProperties.Ai(false, 120, 60), null);

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        publicKey = (RSAPublicKey) kp.getPublic();
        privateKey = (RSAPrivateKey) kp.getPrivate();
        encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(
                new RSAKey.Builder(publicKey).privateKey(privateKey).keyID("t").build())));
    }

    JwtDecoder decoder() {
        return new SecurityConfig().delegationTokenDecoder(publicKey, PROPS);
    }

    @Test
    void issuedTokenCarriesBindingsAndShortTtl() {
        Clock clock = Clock.systemUTC();
        var service = new DelegationTokenService(encoder, PROPS, clock);
        UUID job = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var issued = service.issue(job, tenant, actor, List.of("mcp:tools", "hr:leave:draft"));
        var jwt = decoder().decode(issued.token());
        assertThat(jwt.getAudience()).containsExactly("peoplemind-mcp");
        assertThat(jwt.getClaimAsString("tenant_id")).isEqualTo(tenant.toString());
        assertThat(jwt.getClaimAsString("job_id")).isEqualTo(job.toString());
        assertThat(jwt.getSubject()).isEqualTo(actor.toString());
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("mcp:tools hr:leave:draft");
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofSeconds(300));
        assertThat(jwt.getId()).isNotBlank();
    }

    @Test
    void userAudienceTokenIsRejectedByMcpDecoder() {
        String token = sign(JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-web"))
                .subject("u").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                .claim("tenant_id", "t").claim("job_id", "j").build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
    }

    /** L5: a token carrying both audiences must not be accepted by the MCP endpoint. */
    @Test
    void tokenWithWebAndMcpAudienceIsRejectedByMcpDecoder() {
        Instant now = Instant.now();
        String token = sign(validMcpClaims(now, now.plusSeconds(60)).audience(List.of("peoplemind-mcp", "peoplemind-web"))
                .id("x").build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenWithoutTenantOrJobIsRejected() {
        String token = sign(JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-mcp"))
                .subject("u").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);
        var issued = new DelegationTokenService(encoder, PROPS, past)
                .issue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of("mcp:tools"));
        assertThatThrownBy(() -> decoder().decode(issued.token())).isInstanceOf(JwtException.class);
    }

    @Test
    void wrongIssuerIsRejected() {
        String token = sign(JwtClaimsSet.builder().issuer("evil").audience(List.of("peoplemind-mcp"))
                .subject("u").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                .claim("tenant_id", "t").claim("job_id", "j").build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
    }

    JwtClaimsSet.Builder validMcpClaims(Instant iat, Instant exp) {
        return JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-mcp")).subject("u")
                .issuedAt(iat).expiresAt(exp).claim("tenant_id", "t").claim("job_id", "j");
    }

    @Test
    void tokenWithoutJtiIsRejected() {
        String token = sign(validMcpClaims(Instant.now(), Instant.now().plusSeconds(60)).build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenWithoutExpOrIatIsRejected() {
        String noExp = sign(JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-mcp")).subject("u")
                .issuedAt(Instant.now()).id("x").claim("tenant_id", "t").claim("job_id", "j").build());
        String noIat = sign(JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-mcp")).subject("u")
                .expiresAt(Instant.now().plusSeconds(60)).id("x").claim("tenant_id", "t").claim("job_id", "j").build());
        assertThatThrownBy(() -> decoder().decode(noExp)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder().decode(noIat)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenLivingLongerThanTtlIsRejected() {
        Instant now = Instant.now();
        String token = sign(validMcpClaims(now, now.plusSeconds(3600)).id("x").build());
        assertThatThrownBy(() -> decoder().decode(token)).isInstanceOf(JwtException.class);
        // control: the same token with the configured TTL is accepted
        assertThat(decoder().decode(sign(validMcpClaims(now, now.plusSeconds(300)).id("y").build())).getId())
                .isEqualTo("y");
    }

    String sign(JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
                .getTokenValue();
    }
}
