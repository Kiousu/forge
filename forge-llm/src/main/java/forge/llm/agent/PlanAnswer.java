package forge.llm.agent;

/**
 * A plan, and the agent's answer to the decision the plan was made at.
 *
 * @param plan   the plan as plain text; empty if the agent made none
 * @param choice the answer to {@link PlanRequest#decision()}, or null if the request held no decision or the agent
 *               answers decisions only when asked with {@link DecisionAgent#decide}
 */
public record PlanAnswer(String plan, AgentChoice choice) {
}
