package forge.llm.agent;

/**
 * The seam between the game and the LLM. Everything Forge-side talks to this interface only, so the
 * stub implementations and a model-backed one are interchangeable.
 *
 * Implementations are called on the game thread and may block; they should enforce their own timeout and
 * throw (or return an invalid choice) on failure - the caller uses its fixed default.
 */
public interface DecisionAgent {

    AgentChoice decide(AgentRequest request);

    /** Compress transcript into a short memory. Callers fall back to a naive truncation if this throws. */
    String summarize(SummaryRequest request);

    /**
     * A plan for the game or the turn, as plain text, or an empty string if this agent makes none (the default).
     * Callers treat a failure as "no plan".
     */
    default String plan(PlanRequest request) {
        return "";
    }

    /**
     * A plan, and with it the answer to the decision the plan is made at ({@link PlanRequest#decision()}), for an
     * agent whose planner can give both at once. The default makes the plan only: the decision is then asked with
     * {@link #decide} as usual.
     */
    default PlanAnswer planAndDecide(PlanRequest request) {
        return new PlanAnswer(plan(request), null);
    }

    /**
     * The decision of {@code request} was answered with a plan ({@link #planAndDecide}) and is not put to
     * {@link #decide}: an agent that keeps conversations notes it here, so that they stay complete.
     */
    default void noteDecided(AgentRequest request, AgentChoice choice) {
    }

    /** The conversation with this key will not be used again; implementations may free resources. */
    default void endSession(String sessionKey) {
    }
}
