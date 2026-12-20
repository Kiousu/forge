package forge.llm.tier;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import org.testng.annotations.Test;

public class PricingTest {

    @Test
    public void knownModelsHavePricesAndOthersDoNot() {
        assertEquals(Pricing.of("claude-opus-5-5").input(), 4.00);
        assertEquals(Pricing.of("claude-haiku-5-5").output(), 0.50);
        assertEquals(Pricing.of("jev-latest").input(), 0.042);
        assertEquals(Pricing.of("typesafe/jev-1.14").input(), 0.042);
        assertNull(Pricing.of("some-other-model"));
        assertNull(Pricing.of(null));
    }

    @Test
    public void theCostOfAGameAddsUpEveryTiersTokens() {
        TierSettings settings = new TierSettings();
        settings.strategistModel = "claude-opus-5-5"; // the figures below are Opus prices
        TierStats stats = new TierStats();
        stats.inputTokens.get(Tier.STRATEGIST).set(100_000);   // $0.40
        stats.outputTokens.get(Tier.STRATEGIST).set(10_000);   // $0.20
        stats.cacheReadTokens.get(Tier.STRATEGIST).set(1_000_000); // $0.20
        stats.cacheWriteTokens.get(Tier.REVIEWER).set(1_000_000);  // $0.125
        stats.inputTokens.get(Tier.DECIDER).set(1_000_000);    // $0.042
        assertEquals(stats.estimatedCostUsd(settings), 0.967, 1e-9);

        settings.reviewerModel = "some-other-model";
        assertTrue(Double.isNaN(stats.estimatedCostUsd(settings)), "a used tier with an unknown price makes the total unknown");
        settings.reviewerModel = "claude-haiku-5-5";
        stats.cacheWriteTokens.get(Tier.REVIEWER).set(0);
        settings.reviewerModel = "some-other-model";
        assertEquals(stats.estimatedCostUsd(settings), 0.842, 1e-9, "an unused tier's price does not matter");
    }
}
