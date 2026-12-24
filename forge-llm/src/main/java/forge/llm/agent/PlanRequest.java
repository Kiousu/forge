package forge.llm.agent;

/**
 * Ask the agent for a plan: how to pilot the deck in this game, or what to do this turn. Plans are advice that
 * goes into every later prompt (and into the state the fast decider reads), not decisions.
 *
 * @param kind      GAME: once, at the first decision with cards in hand; TURN: at the first decision of each of the
 *                  player's turns; RESPONSE: in another player's turn, at the player's first decision with something
 *                  to respond with (the situation then ends with that decision and its options)
 * @param situation a self-contained view of the game (deck, memory, the whole match log, board)
 * @param priorPlan the game plan when a turn plan is asked for, or the previous game plan; may be empty
 * @param decision  the decision the player faces while the plan is made (the situation ends with it), for an agent
 *                  that answers it along with the plan; null if the plan is asked for on its own
 */
public record PlanRequest(Kind kind, String playerName, int turn, String situation, String priorPlan, Decision decision) {
    public enum Kind { GAME, TURN, RESPONSE }

    /**
     * A decision as an agent needs it to answer: the options, and how many ids the answer may hold.
     *
     * @param sessionKey the session the decision belongs to, for an agent that keeps the plan in that session's
     *                   conversation; null if not known
     * @param newSession true if the decision is the first of that session
     */
    public record Decision(java.util.List<forge.llm.action.GameAction> options, int minPicks, int maxPicks,
                           String sessionKey, boolean newSession) {
        public Decision(java.util.List<forge.llm.action.GameAction> options, int minPicks, int maxPicks) {
            this(options, minPicks, maxPicks, null, false);
        }
    }

    /** A plan asked for on its own. */
    public PlanRequest(Kind kind, String playerName, int turn, String situation, String priorPlan) {
        this(kind, playerName, turn, situation, priorPlan, null);
    }
}
