package forge.llm.tier;

/** The three models a {@link TieredAgent} can put a decision to, cheapest first. */
public enum Tier {
    /** The decision model (Jev): fast and cheap, answers with a confidence. */
    DECIDER,
    /** The small LLM (Haiku): takes what the decider is unsure of, and can pass a decision up. */
    REVIEWER,
    /** The strong LLM (Sonnet by default): plans, stack responses and everything passed up to it. */
    STRATEGIST;

    /** The next tier up; the strategist is the top. */
    public Tier above() {
        return this == STRATEGIST ? STRATEGIST : values()[ordinal() + 1];
    }
}
