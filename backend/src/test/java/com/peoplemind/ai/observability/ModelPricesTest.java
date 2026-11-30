package com.peoplemind.ai.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** cost rules: versioned prices with a source, local cost 0 / NOT_MEASURED, never a guessed price. */
class ModelPricesTest {

    private final ModelPrices prices = new ModelPrices();

    @Test
    void configuredCloudPriceHasSourceAndDate() {
        ModelPrices.Price p = prices.cloudPrice("GPT-4.1-mini");
        assertThat(p).isNotNull();
        assertThat(p.priceSource()).startsWith("https://platform.openai.com/");
        assertThat(p.effectiveDate()).isEqualTo(LocalDate.of(2026, 11, 26));
        assertThat(prices.priceVersion()).isNotBlank();
    }

    @Test
    void cloudCostIsUsageTimesConfiguredPrice() {
        // 1M input x 0.40 + 0.5M output x 1.60 = 0.40 + 0.80
        ModelPrices.Cost c = prices.cost("CLOUD", "gpt-4.1-mini", 1_000_000, 500_000);
        assertThat(c.status()).isEqualTo("ACTUAL");
        assertThat(c.usd()).isEqualByComparingTo(new BigDecimal("1.200000"));
        assertThat(prices.cost("CLOUD", "gpt-4.1-mini", 812, 120).usd()).isEqualByComparingTo("0.000517");
    }

    @Test
    void localModelHasZeroApiCostAndUnmeasuredHardwareCost() {
        ModelPrices.Cost c = prices.cost("LOCAL", "qwen3:4b", 812, 120);
        assertThat(c.usd()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(c.status()).isEqualTo("NOT_MEASURED");
    }

    @Test
    void missingTokensOrUnknownModelIsUnavailableNeverGuessed() {
        assertThat(prices.cost("CLOUD", "gpt-4.1-mini", null, 120)).isEqualTo(new ModelPrices.Cost(null, "UNAVAILABLE"));
        assertThat(prices.cost("CLOUD", "gpt-unknown", 10, 10)).isEqualTo(new ModelPrices.Cost(null, "UNAVAILABLE"));
    }
}
