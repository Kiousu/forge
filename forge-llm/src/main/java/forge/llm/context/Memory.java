package forge.llm.context;

import java.util.List;

/**
 * What the player remembers between sessions: compressed transcripts of earlier turns, and the strategist's plans.
 *
 * @param previousTurnSummary the player's last own turn, compressed (it carries older memory forward)
 * @param instantSummary      instant-speed activity during the opponents' turns since then, compressed
 * @param gamePlan            how to pilot the deck in this game (empty until made, or if plans are off)
 * @param turnPlan            what to do in the current own turn (empty outside own turns or before it is made)
 * @param lastTurnPlan        the plan of the player's last own turn, kept through the opponents' turns that follow it
 * @param responsePlan        the plan for the other player's turn now being played (empty until one is made)
 * @param seen                what the game showed this player only, in order: revealed cards, announced values
 */
public record Memory(String previousTurnSummary, String instantSummary, String gamePlan, String turnPlan, String lastTurnPlan,
                     String responsePlan, List<String> seen) {
    public static final Memory NONE = new Memory("", "", "", "");

    public Memory(String previousTurnSummary, String instantSummary) {
        this(previousTurnSummary, instantSummary, "", "");
    }

    public Memory(String previousTurnSummary, String instantSummary, String gamePlan, String turnPlan) {
        this(previousTurnSummary, instantSummary, gamePlan, turnPlan, "", "", List.of());
    }
}
