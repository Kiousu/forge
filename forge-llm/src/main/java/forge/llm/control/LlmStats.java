package forge.llm.control;

import java.util.concurrent.atomic.AtomicInteger;

/** Counters so a test run can show how the player behaved. Thread-safe. */
public final class LlmStats {
    public final AtomicInteger consultations = new AtomicInteger();
    public final AtomicInteger autoPassedNoActions = new AtomicInteger();
    public final AtomicInteger autoPassedByGate = new AtomicInteger();
    public final AtomicInteger invalidAnswers = new AtomicInteger();
    public final AtomicInteger fallbacksToAi = new AtomicInteger();
    public final AtomicInteger failedExecutions = new AtomicInteger();
    public final AtomicInteger summaries = new AtomicInteger();
    public final AtomicInteger contextRestarts = new AtomicInteger();
    public final AtomicInteger plans = new AtomicInteger();
    /** Decisions other than priority, attacks and blocks that the agent answered. */
    public final AtomicInteger choices = new AtomicInteger();
    /** Mana payments whose sources the agent chose. */
    public final AtomicInteger manaPayments = new AtomicInteger();
    /** Shadow mode: decisions where the agent's answer was compared with the built-in AI's, and how many matched. */
    public final AtomicInteger shadowPriority = new AtomicInteger();
    public final AtomicInteger shadowPriorityAgreed = new AtomicInteger();
    public final AtomicInteger shadowAttacks = new AtomicInteger();
    public final AtomicInteger shadowAttacksAgreed = new AtomicInteger();
    public final AtomicInteger shadowBlocks = new AtomicInteger();
    public final AtomicInteger shadowBlocksAgreed = new AtomicInteger();

    /** Share of the agent's decisions that ended with the built-in AI deciding, 0 when it was never asked. */
    public double fallbackRate() {
        final int asked = consultations.get();
        return asked == 0 ? 0 : (double) fallbacksToAi.get() / asked;
    }

    /** Shadow mode: the agent agreed with the built-in AI in how many of the compared decisions. */
    public String shadowAgreement() {
        return "priority " + shadowPriorityAgreed + "/" + shadowPriority + ", attacks " + shadowAttacksAgreed + "/"
                + shadowAttacks + ", blocks " + shadowBlocksAgreed + "/" + shadowBlocks;
    }

    @Override
    public String toString() {
        return "consultations=" + consultations + ", autoPassedNoActions=" + autoPassedNoActions
                + ", autoPassedByGate=" + autoPassedByGate + ", invalidAnswers=" + invalidAnswers
                + ", fallbacksToAi=" + fallbacksToAi + ", failedExecutions=" + failedExecutions
                + ", summaries=" + summaries
                + ", contextRestarts=" + contextRestarts + ", plans=" + plans
                + ", choices=" + choices + ", manaPayments=" + manaPayments
                + (shadowPriority.get() + shadowAttacks.get() + shadowBlocks.get() == 0 ? "" : ", shadow agreement: " + shadowAgreement());
    }
}
