package com.peoplemind.ai.common.security;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Loads the RS256 key pair from mounted PEM files. Keys are never stored in Git. */
@Configuration
public class JwtKeyConfig {

    @Bean
    RSAPublicKey jwtPublicKey(PeopleMindProperties props) throws IOException {
        try (InputStream in = Files.newInputStream(Path.of(props.security().jwtPublicKeyPath()))) {
            return RsaKeyConverters.x509().convert(in);
        }
    }

    @Bean
    RSAPrivateKey jwtPrivateKey(PeopleMindProperties props) throws IOException {
        try (InputStream in = Files.newInputStream(Path.of(props.security().jwtPrivateKeyPath()))) {
            return RsaKeyConverters.pkcs8().convert(in);
        }
    }

    @Bean
    JwtEncoder jwtEncoder(RSAPublicKey publicKey, RSAPrivateKey privateKey) {
        RSAKey jwk = new RSAKey.Builder(publicKey).privateKey(privateKey).keyID("peoplemind-rs256-1").build();
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(jwk)));
    }
}
