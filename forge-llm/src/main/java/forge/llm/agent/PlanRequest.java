package forge.llm.agent;

/**
 * Ask the agent for a plan: how to pilot the deck in this game, or what to do this turn. Plans are advice that
 * goes into every later prompt (and into the state the fast decider reads), not decisions.
 *
 * @param kind      GAME: once, at the first decision with cards in hand; TURN: at the start of each of the player's turns
 * @param situation a self-contained view of the game (deck, memory, recent events, board)
 * @param priorPlan the game plan when a turn plan is asked for, or the previous game plan; may be empty
 */
public record PlanRequest(Kind kind, String playerName, int turn, String situation, String priorPlan) {
    public enum Kind { GAME, TURN }
}
