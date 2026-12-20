package forge.llm.agent;

import java.util.function.Supplier;

/**
 * What the controller knows about a decision beyond its prompt, for agents that route decisions between models.
 *
 * @param attempt             0 for the first ask, 1 and up for re-asks after a rejected answer
 * @param turn                the game turn number
 * @param ownTurn             true if it is this player's turn
 * @param mainPhase           true in a main phase of this player's own turn
 * @param opponentItemOnStack true if the top of the stack is a spell or ability an opponent controls
 * @param headline            the decision's one-line question, as it ends the prompt
 * @param snapshot            renders a self-contained view of the game for a model that keeps no conversation
 *                            (game, deck, recent log, board, card text, the decision and its options); may be
 *                            expensive, so it is called only when needed
 * @param strategistFirst     true for a decision the controller sends straight to the strongest model: a value for
 *                            X that could be large, where a small answer wastes the spell
 */
public record DecisionContext(int attempt, int turn, boolean ownTurn, boolean mainPhase, boolean opponentItemOnStack,
                              String headline, Supplier<String> snapshot, boolean strategistFirst) {

    /** A context for a decision that takes the usual route through the models. */
    public DecisionContext(int attempt, int turn, boolean ownTurn, boolean mainPhase, boolean opponentItemOnStack,
                           String headline, Supplier<String> snapshot) {
        this(attempt, turn, ownTurn, mainPhase, opponentItemOnStack, headline, snapshot, false);
    }

    /** The context of a request that carries none: a first ask whose only state is its prompt. */
    public static final DecisionContext NONE = new DecisionContext(0, 0, false, false, false, "", () -> null);

    /** This context for re-ask number {@code n}. */
    public DecisionContext retry(int n) {
        return new DecisionContext(n, turn, ownTurn, mainPhase, opponentItemOnStack, headline, snapshot, strategistFirst);
    }

    /** This context for a decision that goes straight to the strongest model. */
    public DecisionContext forTheStrategist() {
        return new DecisionContext(attempt, turn, ownTurn, mainPhase, opponentItemOnStack, headline, snapshot, true);
    }
}
