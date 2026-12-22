package forge.llm.tier;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Counters for a {@link TieredAgent}: who answered, who failed, and what it cost in tokens. */
public final class TierStats {
    /** Decisions each tier answered. */
    public final Map<Tier, AtomicLong> answered = counters();
    /** Calls to each tier that failed or ran out of time. */
    public final Map<Tier, AtomicLong> failures = counters();
    public final Map<Tier, AtomicLong> inputTokens = counters();
    public final Map<Tier, AtomicLong> outputTokens = counters();
    public final Map<Tier, AtomicLong> cacheReadTokens = counters();
    public final Map<Tier, AtomicLong> cacheWriteTokens = counters();
    /** Decider answers below the confidence threshold. */
    public final AtomicLong lowConfidence = new AtomicLong();
    /** Decisions the decider's question types cannot express. */
    public final AtomicLong unexpressible = new AtomicLong();
    /** Decisions the reviewer passed up. */
    public final AtomicLong escalations = new AtomicLong();
    /** Re-asks after a rejected answer. */
    public final AtomicLong retries = new AtomicLong();
    /** Opponent stack items sent straight to the strategist. */
    public final AtomicLong stackResponses = new AtomicLong();
    public final AtomicLong summaries = new AtomicLong();
    /** Dollars the decider's provider reported (OpenRouter does), in millionths; 0 if none reported. */
    public final AtomicLong reportedDeciderMicroUsd = new AtomicLong();
    public final AtomicLong plans = new AtomicLong();
    /** Decisions the strategist answered in the conversation of its plan, in the reviewer's place. */
    public final AtomicLong continued = new AtomicLong();

    /**
     * Estimated dollars spent, from the token counts and {@link Pricing}; NaN if a tier that was used runs a model
     * whose price is not known.
     */
    public double estimatedCostUsd(TierSettings settings) {
        double total = 0;
        for (Tier t : Tier.values()) {
            final long in = inputTokens.get(t).get();
            final long out = outputTokens.get(t).get();
            final long read = cacheReadTokens.get(t).get();
            final long write = cacheWriteTokens.get(t).get();
            if (in + out + read + write == 0) {
                continue;
            }
            if (t == Tier.DECIDER && reportedDeciderMicroUsd.get() > 0) {
                total += reportedDeciderMicroUsd.get() / 1_000_000.0; // what the provider billed, not an estimate
                continue;
            }
            final Pricing p = Pricing.of(modelOf(t, settings));
            if (p == null) {
                return Double.NaN;
            }
            total += p.cost(in, out, read, write);
        }
        return total;
    }

    private static String modelOf(Tier t, TierSettings settings) {
        return switch (t) {
            case DECIDER -> settings.jevModel;
            case REVIEWER -> settings.reviewerModel;
            case STRATEGIST -> settings.strategistModel;
        };
    }

    private static Map<Tier, AtomicLong> counters() {
        final Map<Tier, AtomicLong> m = new EnumMap<>(Tier.class);
        for (Tier t : Tier.values()) {
            m.put(t, new AtomicLong());
        }
        return m;
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        for (Tier t : Tier.values()) {
            sb.append(t.name().toLowerCase(java.util.Locale.ROOT)).append(": answered ").append(answered.get(t))
                    .append(", failed ").append(failures.get(t)).append(", tokens in ").append(inputTokens.get(t))
                    .append(" (cache read ").append(cacheReadTokens.get(t)).append(", cache write ").append(cacheWriteTokens.get(t)).append(") out ").append(outputTokens.get(t)).append('\n');
        }
        sb.append("low confidence ").append(lowConfidence).append(", unexpressible ").append(unexpressible)
                .append(", escalations ").append(escalations).append(", retries ").append(retries)
                .append(", stack responses ").append(stackResponses).append(", summaries ").append(summaries)
                .append(", plans ").append(plans).append(", continued by the strategist ").append(continued);
        return sb.toString();
    }
}
