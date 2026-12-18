package forge.llm.context;

/**
 * What the player remembers between sessions: compressed transcripts of earlier turns, and the strategist's plans.
 *
 * @param previousTurnSummary the player's last own turn, compressed (it carries older memory forward)
 * @param instantSummary      instant-speed activity during the opponents' turns since then, compressed
 * @param gamePlan            how to pilot the deck in this game (empty until made, or if plans are off)
 * @param turnPlan            what to do in the current own turn (empty outside own turns or before it is made)
 */
public record Memory(String previousTurnSummary, String instantSummary, String gamePlan, String turnPlan) {
    public static final Memory NONE = new Memory("", "", "", "");

    public Memory(String previousTurnSummary, String instantSummary) {
        this(previousTurnSummary, instantSummary, "", "");
    }
}
