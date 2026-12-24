package forge.llm.agent;

/**
 * A plan, and the agent's answer to the decision the plan was made at.
 *
 * @param plan   the plan as plain text; empty if the agent made none
 * @param choice the answer to {@link PlanRequest#decision()}, or null if the request held no decision or the agent
 *               answers decisions only when asked with {@link DecisionAgent#decide}
 * @param threats  the threat note written with the plan (what each opponent could do next); empty to keep the note
 *                 there is, or if the agent writes none
 * @param gamePlan a game plan to take the place of the one there is, written with a turn plan; empty to keep it
 */
public record PlanAnswer(String plan, AgentChoice choice, String threats, String gamePlan) {
    public PlanAnswer(String plan, AgentChoice choice) {
        this(plan, choice, "", "");
    }
}
