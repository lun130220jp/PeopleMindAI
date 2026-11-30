package com.peoplemind.ai.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.peoplemind.ai.common.config.PeopleMindProperties;
import com.peoplemind.ai.mcp.security.DelegationTokenService;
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
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Unit tests for the /api/v1 user token decoder using throw-away keys. */
class UserTokenDecoderTest {

    static final PeopleMindProperties PROPS = new PeopleMindProperties("Asia/Hong_Kong", false, null,
            new PeopleMindProperties.Security(null, null, "peoplemind", "peoplemind-web", 1800, 300, null, null, null,
                    5, List.of(), 12),
            new PeopleMindProperties.Ai(false, 120, 60), null);
    static RSAPublicKey publicKey;
    static JwtEncoder encoder;
    static JwtEncoder otherKeyEncoder;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        publicKey = (RSAPublicKey) kp.getPublic();
        encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(
                new RSAKey.Builder(publicKey).privateKey((RSAPrivateKey) kp.getPrivate()).keyID(UserTokenService.KEY_ID).build())));
        KeyPair other = g.generateKeyPair();
        otherKeyEncoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(
                new RSAKey.Builder((RSAPublicKey) other.getPublic()).privateKey((RSAPrivateKey) other.getPrivate())
                        .keyID(UserTokenService.KEY_ID).build())));
    }

    JwtDecoder decoder() {
        return new SecurityConfig().userTokenDecoder(publicKey, PROPS);
    }

    JwtClaimsSet.Builder valid(Instant now) {
        return JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-web"))
                .subject(UUID.randomUUID().toString()).issuedAt(now).expiresAt(now.plusSeconds(1800))
                .id(UUID.randomUUID().toString()).claim("tenant_id", UUID.randomUUID().toString());
    }

    String sign(JwtEncoder e, JwtClaimsSet claims) {
        return e.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }

    @Test
    void issuedUserTokenIsAccepted() {
        var issued = new UserTokenService(encoder, PROPS, Clock.systemUTC()).issue(UUID.randomUUID(), UUID.randomUUID());
        var jwt = decoder().decode(issued.value());
        assertThat(jwt.getAudience()).containsExactly("peoplemind-web");
        assertThat(jwt.getClaimAsString("job_id")).isNull();
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofSeconds(1800));
        assertThat(jwt.getId()).isEqualTo(issued.jti().toString());
    }

    @Test
    void delegationTokenIsRejected() {
        var issued = new DelegationTokenService(encoder, PROPS, Clock.systemUTC())
                .issue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of("mcp:tools"));
        assertThatThrownBy(() -> decoder().decode(issued.token())).isInstanceOf(JwtException.class);
    }

    @Test
    void webTokenCarryingJobIdOrExtraAudienceIsRejected() {
        Instant now = Instant.now();
        assertThatThrownBy(() -> decoder().decode(sign(encoder, valid(now).claim("job_id", "j").build())))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder().decode(sign(encoder,
                valid(now).audience(List.of("peoplemind-web", "peoplemind-mcp")).build())))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTamperedForeignKeyAndWrongIssuerAreRejected() {
        Instant now = Instant.now();
        var expired = new UserTokenService(encoder, PROPS, Clock.fixed(now.minus(Duration.ofHours(2)), ZoneOffset.UTC))
                .issue(UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> decoder().decode(expired.value())).isInstanceOf(JwtException.class);

        String good = sign(encoder, valid(now).build());
        String[] parts = good.split("\\.");
        String tampered = parts[0] + "." + parts[1].substring(0, parts[1].length() - 2) + "AA." + parts[2];
        assertThatThrownBy(() -> decoder().decode(tampered)).isInstanceOf(JwtException.class);

        assertThatThrownBy(() -> decoder().decode(sign(otherKeyEncoder, valid(now).build())))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder().decode(sign(encoder, valid(now).issuer("evil").build())))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder().decode("not-a-jwt")).isInstanceOf(JwtException.class);
    }

    @Test
    void missingJtiIatOrTenantAndOverlongLifetimeAreRejected() {
        Instant now = Instant.now();
        String noJti = sign(encoder, JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-web"))
                .subject("s").issuedAt(now).expiresAt(now.plusSeconds(60)).claim("tenant_id", "t").build());
        String noIat = sign(encoder, JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-web"))
                .subject("s").id("x").expiresAt(now.plusSeconds(60)).claim("tenant_id", "t").build());
        String noTenant = sign(encoder, JwtClaimsSet.builder().issuer("peoplemind").audience(List.of("peoplemind-web"))
                .subject("s").id("x").issuedAt(now).expiresAt(now.plusSeconds(60)).build());
        String tooLong = sign(encoder, valid(now).expiresAt(now.plusSeconds(86_400)).build());
        for (String t : List.of(noJti, noIat, noTenant, tooLong)) {
            assertThatThrownBy(() -> decoder().decode(t)).isInstanceOf(JwtException.class);
        }
    }
}
