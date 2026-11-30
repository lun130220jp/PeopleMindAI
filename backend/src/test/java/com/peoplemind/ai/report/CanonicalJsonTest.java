package com.peoplemind.ai.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class CanonicalJsonTest {

    @Test
    void keysAreSortedAndWhitespaceFree() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("b", List.of(2, "x"));
        m.put("a", Map.of("z", true, "y", new BigDecimal("0.0714")));
        m.put("c", null);
        assertThat(CanonicalJson.write(m)).isEqualTo("{\"a\":{\"y\":0.0714,\"z\":true},\"b\":[2,\"x\"],\"c\":null}");
    }

    @Test
    void reparsedJsonbHasTheSameChecksum() {
        String stored = "{ \"growth\" : 0.0714, \"headcount\": 120, \"name\": \"人事部\" }"; // as jsonb returns it
        JsonNode node = CanonicalJson.MAPPER.readTree(stored);
        Map<String, Object> inMemory = Map.of("name", "人事部", "headcount", 120, "growth", new BigDecimal("0.0714"));
        assertThat(CanonicalJson.write(node)).isEqualTo(CanonicalJson.write(inMemory));
        assertThat(CanonicalJson.sha256(CanonicalJson.write(node)))
                .isEqualTo(CanonicalJson.sha256(CanonicalJson.write(inMemory))).hasSize(64);
    }

    @Test
    void anyChangedValueChangesTheChecksum() {
        String a = CanonicalJson.sha256(CanonicalJson.write(Map.of("headcount", 120)));
        String b = CanonicalJson.sha256(CanonicalJson.write(Map.of("headcount", 121)));
        assertThat(a).isNotEqualTo(b);
    }
}
