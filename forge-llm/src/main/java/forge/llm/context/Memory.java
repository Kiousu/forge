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
 * @param team                the plans of the player's teammates that are model seats too (empty outside team games)
 * @param threats             the strategist's threat note: what each opponent could do next, as it stood when written
 *                            (empty until one is made)
 * @param threatsTurn         the turn the threat note was written in
 * @param gamePlanTurn        the turn the game plan was rewritten in; 0 for the one from the start of the game
 */
public record Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan, String lastTurnPlan,
                     String responsePlan, List<String> seen, List<TeamPlans> team, String threats, int threatsTurn,
                     int gamePlanTurn) {
    public static final Memory NONE = new Memory("", "", "", "");

    /** The plans a teammate's strategist has written, as that teammate's own prompts carry them; empty strings for none. */
    public record TeamPlans(String name, String gamePlan, String turnPlan, String lastTurnPlan, String responsePlan) {
        public boolean isEmpty() {
            return gamePlan.isBlank() && turnPlan.isBlank() && lastTurnPlan.isBlank() && responsePlan.isBlank();
        }
    }

    public Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan, String lastTurnPlan,
                  String responsePlan, List<String> seen, List<TeamPlans> team) {
        this(previousTurnNotes, instantNotes, gamePlan, turnPlan, lastTurnPlan, responsePlan, seen, team, "", 0, 0);
    }

    public Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan, String lastTurnPlan,
                  String responsePlan, List<String> seen) {
        this(previousTurnNotes, instantNotes, gamePlan, turnPlan, lastTurnPlan, responsePlan, seen, List.of());
    }

    /** This memory with the plans of the player's teammates. */
    public Memory withTeam(List<TeamPlans> teammates) {
        return new Memory(previousTurnNotes, instantNotes, gamePlan, turnPlan, lastTurnPlan, responsePlan, seen,
                List.copyOf(teammates), threats, threatsTurn, gamePlanTurn);
    }

    public Memory(String previousTurnNotes, String instantNotes) {
        this(previousTurnNotes, instantNotes, "", "");
    }

    public Memory(String previousTurnNotes, String instantNotes, String gamePlan, String turnPlan) {
        this(previousTurnNotes, instantNotes, gamePlan, turnPlan, "", "", List.of());
    }
}
