package com.peoplemind.ai.observability;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Versioned model price configuration. Cost is computed from
 * the token usage the provider returned; it is never guessed:
 * <ul>
 *   <li>LOCAL: API cost 0, {@code NOT_MEASURED} (hardware and electricity cost are not measured).</li>
 *   <li>CLOUD with both token counts and a configured price: {@code ACTUAL} usage x configured price.</li>
 *   <li>CLOUD without token usage or without a configured price: no cost, {@code UNAVAILABLE}.</li>
 * </ul>
 */
@Component
public class ModelPrices {

    public record Price(String modelId, BigDecimal inputPerMillion, BigDecimal outputPerMillion, String priceSource,
            LocalDate effectiveDate) {
    }

    /** cost_status values of {@code ai_invocations} (V008 check constraint). */
    public record Cost(BigDecimal usd, String status) {
    }

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    private final String priceVersion;
    private final String currency;
    private final Map<String, Price> cloud;

    public ModelPrices() {
        this(new ClassPathResource("observability/model-prices.json"));
    }

    ModelPrices(ClassPathResource resource) {
        try (InputStream in = resource.getInputStream()) {
            JsonNode root = JsonMapper.builder().build().readTree(in);
            this.priceVersion = root.path("priceVersion").asString();
            this.currency = root.path("currency").asString();
            if (!"USD".equals(currency)) {
                throw new IllegalStateException("model-prices.json: only USD prices are supported");
            }
            Map<String, Price> m = new HashMap<>();
            for (JsonNode n : root.path("models")) {
                String id = n.path("modelId").asString().toLowerCase(Locale.ROOT);
                String source = n.path("priceSource").asString();
                if (id.isBlank() || !source.startsWith("https://") || n.path("effectiveDate").isMissingNode()) {
                    throw new IllegalStateException("model-prices.json: every price needs a model id, an https "
                            + "price source and an effective date");
                }
                m.put(id, new Price(id, n.path("inputPerMillion").decimalValue(),
                        n.path("outputPerMillion").decimalValue(), source,
                        LocalDate.parse(n.path("effectiveDate").asString())));
            }
            this.cloud = Map.copyOf(m);
        } catch (IOException e) {
            throw new IllegalStateException("observability/model-prices.json cannot be read", e);
        }
    }

    public String priceVersion() {
        return priceVersion;
    }

    public Price cloudPrice(String modelId) {
        return modelId == null ? null : cloud.get(modelId.toLowerCase(Locale.ROOT));
    }

    public Cost cost(String provider, String modelId, Integer inputTokens, Integer outputTokens) {
        if (!"CLOUD".equals(provider)) {
            return new Cost(BigDecimal.ZERO, "NOT_MEASURED");
        }
        Price p = cloudPrice(modelId);
        if (p == null || inputTokens == null || outputTokens == null) {
            return new Cost(null, "UNAVAILABLE");
        }
        BigDecimal usd = p.inputPerMillion().multiply(BigDecimal.valueOf(inputTokens))
                .add(p.outputPerMillion().multiply(BigDecimal.valueOf(outputTokens)))
                .divide(MILLION, 6, RoundingMode.HALF_UP);
        return new Cost(usd, "ACTUAL");
    }
}
