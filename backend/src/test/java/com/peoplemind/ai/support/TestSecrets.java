package com.peoplemind.ai.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Generates throw-away secrets for a test JVM: an RS256 key pair written to a temp directory and random
 * service secrets. Nothing is read from the developer's .env or committed to Git.
 */
public final class TestSecrets {

    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String AGENT_SERVICE_SECRET = randomHex();
    public static final String N8N_SERVICE_SECRET = randomHex();
    public static final String N8N_WEBHOOK_SECRET = randomHex();
    public static final String RERANKER_API_SECRET = randomHex();
    private static Path privateKey;
    private static Path publicKey;
    private static Path demoCredentials;
    private static Path storageDir;
    private static final java.util.Map<String, String> DEMO_PASSWORDS = new java.util.HashMap<>();

    private TestSecrets() {
    }

    public static synchronized void register(DynamicPropertyRegistry registry) {
        ensureKeys();
        registry.add("peoplemind.security.jwt-private-key-path", privateKey::toString);
        registry.add("peoplemind.security.jwt-public-key-path", publicKey::toString);
        registry.add("peoplemind.security.agent-service-secret", () -> AGENT_SERVICE_SECRET);
        registry.add("peoplemind.security.n8n-service-secret", () -> N8N_SERVICE_SECRET);
        registry.add("peoplemind.outbox.webhook-secret", () -> N8N_WEBHOOK_SECRET);
        registry.add("peoplemind.outbox.n8n-base-url", FakeN8n::baseUrl);
        registry.add("peoplemind.retrieval.reranker.api-secret", () -> RERANKER_API_SECRET);
        registry.add("peoplemind.seed.credentials-path", demoCredentials::toString);
        registry.add("peoplemind.storage.path", storageDir::toString);
        registry.add("peoplemind.seed.data-path", () -> Path.of("..", "data").toAbsolutePath().normalize().toString());
    }

    /** Random per-JVM password of a seeded demo user ("tenant|username"). */
    public static synchronized String demoPassword(String tenant, String username) {
        ensureKeys();
        String p = DEMO_PASSWORDS.get(tenant + "|" + username);
        if (p == null) {
            throw new IllegalArgumentException("unknown demo user " + tenant + "/" + username);
        }
        return p;
    }

    private static void ensureKeys() {
        if (privateKey != null) {
            return;
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            Path dir = Files.createTempDirectory("peoplemind-test-keys");
            privateKey = dir.resolve("jwt_private.pem");
            publicKey = dir.resolve("jwt_public.pem");
            Files.writeString(privateKey, pem("PRIVATE KEY", pair.getPrivate().getEncoded()));
            Files.writeString(publicKey, pem("PUBLIC KEY", pair.getPublic().getEncoded()));
            storageDir = Files.createDirectories(dir.resolve("documents"));
            demoCredentials = dir.resolve("demo-credentials.txt");
            StringBuilder lines = new StringBuilder("# TEST-ONLY generated demo credentials\n");
            for (String user : new String[] {"apex,alice", "apex,david", "apex,peter", "apex,mary", "apex,helen",
                    "apex,sam", "apex,john", "nova,tom", "nova,jack", "nova,amy"}) {
                String password = "T" + randomHex().substring(0, 20) + "9";
                String[] parts = user.split(",");
                DEMO_PASSWORDS.put(parts[0] + "|" + parts[1], password);
                lines.append(user).append(',').append(password).append('\n');
            }
            Files.writeString(demoCredentials, lines.toString());
            demoCredentials.toFile().deleteOnExit();
            dir.toFile().deleteOnExit();
            privateKey.toFile().deleteOnExit();
            publicKey.toFile().deleteOnExit();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private static String randomHex() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
