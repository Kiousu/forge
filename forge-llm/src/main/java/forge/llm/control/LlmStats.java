package forge.llm.control;

import java.util.concurrent.atomic.AtomicInteger;

/** Counters so a test run can show how the player behaved. Thread-safe. */
public final class LlmStats {
    public final AtomicInteger consultations = new AtomicInteger();
    public final AtomicInteger autoPassedNoActions = new AtomicInteger();
    public final AtomicInteger autoPassedByGate = new AtomicInteger();
    public final AtomicInteger invalidAnswers = new AtomicInteger();
    /** Decisions the model did not make (it failed or never gave an acceptable answer), answered by the fixed default. */
    public final AtomicInteger defaults = new AtomicInteger();
    public final AtomicInteger failedExecutions = new AtomicInteger();
    public final AtomicInteger summaries = new AtomicInteger();
    public final AtomicInteger contextRestarts = new AtomicInteger();
    public final AtomicInteger plans = new AtomicInteger();
    /** Decisions answered by the strategist together with a plan, and put to no other model. */
    public final AtomicInteger decidedWithPlan = new AtomicInteger();
    /** Decisions other than priority, attacks and blocks that the model answered. */
    public final AtomicInteger choices = new AtomicInteger();
    /** Mana payments the model made. */
    public final AtomicInteger manaPayments = new AtomicInteger();
    /** Decisions the person running the game made after the model could not. */
    public final AtomicInteger decidedByPerson = new AtomicInteger();
    /** Games the seat conceded because the person chose to after the model could not decide. */
    public final AtomicInteger conceded = new AtomicInteger();
    /** Questions asked from outside the real game (another player's AI looking ahead), answered by the fixed default. */
    public final AtomicInteger hypothetical = new AtomicInteger();

    /** Share of the model's decisions that ended with the fixed default instead, 0 when it was never asked. */
    public double fallbackRate() {
        final int asked = consultations.get();
        return asked == 0 ? 0 : (double) defaults.get() / asked;
    }

    @Override
    public String toString() {
        return "consultations=" + consultations + ", autoPassedNoActions=" + autoPassedNoActions
                + ", autoPassedByGate=" + autoPassedByGate + ", invalidAnswers=" + invalidAnswers
                + ", defaults=" + defaults + ", failedExecutions=" + failedExecutions
                + ", summaries=" + summaries
                + ", contextRestarts=" + contextRestarts + ", plans=" + plans + ", decidedWithPlan=" + decidedWithPlan
                + ", choices=" + choices + ", manaPayments=" + manaPayments + ", hypothetical=" + hypothetical
                + ", decidedByPerson=" + decidedByPerson + ", conceded=" + conceded;
    }
}
