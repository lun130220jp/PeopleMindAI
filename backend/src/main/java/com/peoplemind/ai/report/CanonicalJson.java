package com.peoplemind.ai.report;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Canonical JSON for checksums (metric snapshots, report version content): object keys sorted, no whitespace,
 * integers as digits, decimals in plain notation. The same bytes are produced from the in-memory value and from
 * the jsonb read back from PostgreSQL, so a checksum mismatch means the stored evidence changed.
 */
public final class CanonicalJson {

    /** Reads decimals as BigDecimal so 0.0714 round-trips exactly. */
    public static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private CanonicalJson() {
    }

    public static String write(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        append(sb, node);
        return sb.toString();
    }

    public static String write(Object value) {
        return write(MAPPER.valueToTree(value));
    }

    public static String sha256(String canonical) {
        return sha256Bytes(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Bytes(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void append(StringBuilder sb, JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            sb.append("null");
        } else if (n.isObject()) {
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>(n.properties());
            entries.sort(Map.Entry.comparingByKey());
            sb.append('{');
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(MAPPER.writeValueAsString(entries.get(i).getKey())).append(':');
                append(sb, entries.get(i).getValue());
            }
            sb.append('}');
        } else if (n.isArray()) {
            sb.append('[');
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                append(sb, n.get(i));
            }
            sb.append(']');
        } else if (n.isIntegralNumber()) {
            sb.append(n.bigIntegerValue().toString());
        } else if (n.isNumber()) {
            BigDecimal d = n.decimalValue();
            sb.append(d.toPlainString());
        } else if (n.isBoolean()) {
            sb.append(n.booleanValue());
        } else {
            sb.append(MAPPER.writeValueAsString(n.asString()));
        }
    }
}
