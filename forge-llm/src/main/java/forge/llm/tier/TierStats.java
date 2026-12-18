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
    public final AtomicLong plans = new AtomicLong();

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
                    .append(" (cache read ").append(cacheReadTokens.get(t)).append(") out ").append(outputTokens.get(t)).append('\n');
        }
        sb.append("low confidence ").append(lowConfidence).append(", unexpressible ").append(unexpressible)
                .append(", escalations ").append(escalations).append(", retries ").append(retries)
                .append(", stack responses ").append(stackResponses).append(", summaries ").append(summaries)
                .append(", plans ").append(plans);
        return sb.toString();
    }
}
