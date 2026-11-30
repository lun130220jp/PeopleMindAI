package com.peoplemind.ai.common.idempotency;

import com.peoplemind.ai.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency records. A replay of the same key with the same request returns the stored response;
 * the same key with a different request is rejected with 409. Records are written in the same transaction as
 * the business change, so a crash never leaves a record without its effect.
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public IdempotencyService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Map<String, Object>> replay(UUID tenantId, UUID actorId, String scope, UUID key, String requestHash) {
        Optional<Stored> stored = jdbc.sql("""
                SELECT request_hash, response_json::text AS body FROM idempotency_records
                 WHERE tenant_id = :t AND actor_id = :a AND scope = :s AND idempotency_key = :k
                """)
                .param("t", tenantId).param("a", actorId).param("s", scope).param("k", key)
                .query((rs, n) -> new Stored(rs.getString("request_hash"), rs.getString("body")))
                .optional();
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        if (!stored.get().hash().equals(requestHash)) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "This idempotency key was already used for a different request");
        }
        return Optional.of(json.readValue(stored.get().body(), new TypeReference<Map<String, Object>>() { }));
    }

    public void save(UUID tenantId, UUID actorId, String scope, UUID key, String requestHash, UUID resourceId,
            Map<String, ?> response) {
        jdbc.sql("""
                INSERT INTO idempotency_records (tenant_id, actor_id, scope, idempotency_key, request_hash, resource_id, response_json)
                VALUES (:t, :a, :s, :k, :h, :r, CAST(:body AS jsonb))
                """)
                .param("t", tenantId).param("a", actorId).param("s", scope).param("k", key).param("h", requestHash)
                .param("r", resourceId).param("body", json.writeValueAsString(response))
                .update();
    }

    public static String hash(Object... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Object p : parts) {
                md.update(String.valueOf(p).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0x1f);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Stored(String hash, String body) {
    }
}
