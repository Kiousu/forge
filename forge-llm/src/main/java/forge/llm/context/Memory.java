package forge.llm.context;

import java.util.List;

/**
 * What the player remembers between sessions: its own notes of the last turn, and the strategist's plans.
 *
 * @param previousTurnNotes   what the player decided in its last own turn and why, as it was noted then
 * @param instantNotes        the same for the opponents' turns since then
 * @param gamePlan            how to pilot the deck in this game (empty until made, or if plans are off)
 * @param turnPlan            what to do in the current own turn (empty outside own turns or before it is made)
 * @param lastTurnPlan        the plan of the player's last own turn, kept through the opponents' turns that follow it
 * @param responsePlan        the plan for the other player's turn now being played (empty until one is made)
 * @param seen                what the game showed this player only, in order: revealed cards, announced values
 */
public record Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan, String lastTurnPlan,
                     String responsePlan, List<String> seen) {
    public static final Memory NONE = new Memory("", "", "", "");

    public Memory(String previousTurnNotes, String instantNotes) {
        this(previousTurnNotes, instantNotes, "", "");
    }

    public Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan) {
        this(previousTurnNotes, instantNotes, gamePlan, turnPlan, "", "", List.of());
    }
}
