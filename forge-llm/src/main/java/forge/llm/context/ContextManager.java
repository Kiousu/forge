package forge.llm.context;

import java.util.ArrayList;
import java.util.List;

import org.tinylog.Logger;

import forge.llm.agent.AgentChoice;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.PlanAnswer;
import forge.llm.agent.PlanRequest;

/**
 * Owns the memory lifecycle of one LLM player:
 *
 * <ul>
 *   <li>During the player's own turn one session stays open, so the model keeps full context as the turn
 *       progresses. Every decision and its reasoning is appended to the turn transcript.</li>
 *   <li>When the turn ends, the transcript becomes {@code previousTurnNotes} as it was written (replacing the
 *       notes of the turn before). No model retells it: the match log holds what happened, and a retelling of the
 *       notes got cards and plays wrong.</li>
 *   <li>During opponents' turns, instant-speed decisions go to a separate transcript and responses use
 *       sessions that only know the notes of the last own turn.</li>
 *   <li>When the player's next turn begins, that instant-speed transcript becomes {@code instantNotes}; both
 *       sets of notes then go into the first prompt of the new turn, and the instant-speed ones join the turn's
 *       notes when it ends.</li>
 * </ul>
 *
 * The strategist's plans live here too: a game plan made at the first decision with cards in hand (the strategist may
 * write it again with a later turn plan), and a turn plan
 * made at the first decision of each own turn (and again after the draw step if that decision came before it) and
 * dropped when the turn ends. With a turn plan comes a threat note, what each opponent could do next, which is kept
 * from turn to turn until the next one is written. Both go into later prompts. In another player's turn a response plan is made at the
 * player's first decision with something to respond with, and kept for that turn.
 *
 * No game types in here: it deals in strings and the {@link DecisionAgent} so it can be tested in isolation.
 */
public final class ContextManager {
    private static final String MADE_BEFORE_THE_DRAW = "The plan for this turn shown above was made before your draw step."
            + " Your draw step is over now: write the plan for the rest of the turn again, with the card drawn and what has"
            + " happened since in view, and keep what still holds.";

    private final String playerName;
    private final DecisionAgent agent;

    private String previousTurnNotes = "";
    private String instantNotes = "";
    private final List<String> turnTranscript = new ArrayList<>();
    private final List<String> instantTranscript = new ArrayList<>();
    private final List<String> seen = new ArrayList<>();
    private SessionState current;

    private String gamePlan = "";
    /** The turn the game plan was rewritten in; 0 while it is the one from the start of the game. */
    private int gamePlanTurn;
    private boolean gamePlanAsked;
    /** The strategist's threat note, kept from turn to turn until the next one is written, and the turn it is from. */
    private String threats = "";
    private int threatsTurn;
    private String turnPlan = "";
    /** The plan of the last own turn: what it says about the opponents' turns holds until the next own turn begins. */
    private String lastTurnPlan = "";
    private int turnPlanTurn = -1;
    /** The plan for another player's turn, and the turn it was made in. */
    private String responsePlan = "";
    private int responsePlanTurn = -1;
    private boolean turnPlanAfterDraw;
    private int plansMade;
    private AgentChoice plannedChoice;

    public ContextManager(String playerName, DecisionAgent agent) {
        this.playerName = playerName;
        this.agent = agent;
    }

    public Memory memory() {
        return new Memory(previousTurnNotes, instantNotes, gamePlan, turnPlan, lastTurnPlan, responsePlan, List.copyOf(seen),
                List.of(), threats, threatsTurn, gamePlanTurn);
    }

    /** Plans the agent returned (empty answers and failures not counted). */
    public int plansMade() {
        return plansMade;
    }

    /** True until a game plan has been asked for (whatever the answer). */
    public boolean needsGamePlan() {
        return !gamePlanAsked;
    }

    /** True until a turn plan has been asked for in own turn {@code turn} at a decision after the draw step. */
    public boolean needsTurnPlan(int turn) {
        return needsTurnPlan(turn, true);
    }

    /**
     * True if own turn {@code turn} has no plan yet, or has one made before the draw step and the draw is now past: a
     * plan made for a decision in the upkeep did not see the card drawn, so it is made once more.
     */
    public boolean needsTurnPlan(int turn, boolean afterDraw) {
        return turnPlanTurn != turn || afterDraw && !turnPlanAfterDraw;
    }

    /** Asks for the game plan (once per game). Returns it, or an empty string if the agent made none. */
    public String makeGamePlan(int turn, String situation) {
        return makeGamePlan(turn, situation, null);
    }

    /** As {@link #makeGamePlan(int, String)}, at {@code decision}: see {@link #takePlannedChoice}. */
    public String makeGamePlan(int turn, String situation, PlanRequest.Decision decision) {
        gamePlanAsked = true;
        gamePlan = askPlan(new PlanRequest(PlanRequest.Kind.GAME, playerName, turn, situation, "", decision));
        return gamePlan;
    }

    /**
     * The agent's answer to the decision the last plan was made at, if it gave one with the plan; handed out once.
     * Null if the last plan was asked for without a decision, failed, or came from an agent that plans only.
     */
    public AgentChoice takePlannedChoice() {
        final AgentChoice choice = plannedChoice;
        plannedChoice = null;
        return choice;
    }

    /** Asks for the plan of own turn {@code turn} at a decision after the draw step. */
    public String makeTurnPlan(int turn, String situation) {
        return makeTurnPlan(turn, situation, true);
    }

    /**
     * Asks for the plan of own turn {@code turn}. Returns it, or an empty string if the agent made none.
     *
     * @param afterDraw false for a plan made at a decision before the draw step is over; the plan is then asked for
     *                  again at the first decision after it, and the agent is told that the earlier plan (which the
     *                  situation shows) did not see the card drawn. If that second plan fails, the first one stays.
     */
    public String makeTurnPlan(int turn, String situation, boolean afterDraw) {
        return makeTurnPlan(turn, situation, afterDraw, null);
    }

    /** As {@link #makeTurnPlan(int, String, boolean)}, at {@code decision}: see {@link #takePlannedChoice}. */
    public String makeTurnPlan(int turn, String situation, boolean afterDraw, PlanRequest.Decision decision) {
        final boolean again = turnPlanTurn == turn && !turnPlan.isEmpty();
        turnPlanTurn = turn;
        turnPlanAfterDraw = afterDraw;
        final String plan = askPlan(new PlanRequest(PlanRequest.Kind.TURN, playerName, turn,
                again ? situation + "\n\n" + MADE_BEFORE_THE_DRAW : situation, gamePlan, decision));
        if (!again || !plan.isEmpty()) {
            turnPlan = plan;
        }
        return plan;
    }

    /** True until a plan has been asked for in turn {@code turn} of another player. */
    public boolean needsResponsePlan(int turn) {
        return responsePlanTurn != turn;
    }

    /**
     * Asks for the plan for the rest of another player's turn {@code turn}. Returns it, or an empty string if the agent
     * made none. It is kept until {@link #atTurn} is told of another turn.
     */
    public String makeResponsePlan(int turn, String situation) {
        return makeResponsePlan(turn, situation, null);
    }

    /** As {@link #makeResponsePlan(int, String)}, at {@code decision}: see {@link #takePlannedChoice}. */
    public String makeResponsePlan(int turn, String situation, PlanRequest.Decision decision) {
        responsePlanTurn = turn;
        responsePlan = askPlan(new PlanRequest(PlanRequest.Kind.RESPONSE, playerName, turn, situation, gamePlan, decision));
        return responsePlan;
    }

    /** The game is in turn {@code turn}: a plan made for another player's earlier turn is dropped. */
    public void atTurn(int turn) {
        if (responsePlanTurn != turn) {
            responsePlan = "";
        }
    }

    private String askPlan(PlanRequest request) {
        plannedChoice = null;
        try {
            final PlanAnswer answer = agent.planAndDecide(request);
            final String plan = answer == null ? null : answer.plan();
            plannedChoice = answer == null || request.decision() == null ? null : answer.choice();
            keepNotes(request, answer);
            if (plan != null && !plan.isBlank()) {
                plansMade++;
                return plan.trim();
            }
        } catch (RuntimeException e) {
            Logger.warn(e, "the {} plan failed; playing on without it", request.kind());
        }
        return "";
    }

    /**
     * What a plan's answer brings besides the plan. A threat note written with a turn plan or with a plan for another
     * player's turn takes the place of the last one; a game plan written with a turn plan takes the place of the game
     * plan. An empty field keeps what there is. The first game plan is made before there is anything to forecast.
     */
    private void keepNotes(PlanRequest request, PlanAnswer answer) {
        if (answer == null || request.kind() == PlanRequest.Kind.GAME) {
            return;
        }
        if (answer.threats() != null && !answer.threats().isBlank()) {
            threats = answer.threats().trim();
            threatsTurn = request.turn();
        }
        if (request.kind() == PlanRequest.Kind.TURN && answer.gamePlan() != null && !answer.gamePlan().isBlank()) {
            gamePlan = answer.gamePlan().trim();
            gamePlanTurn = request.turn();
        }
    }

    /**
     * Throws the open conversation away and starts a new one under the same key, for when the agent could not
     * continue it (its context window overflowed). The next prompt for it must be a full one.
     */
    public SessionState restartSession(String key) {
        closeCurrentSession();
        current = new SessionState(key);
        return current;
    }

    /** The session for {@code key}: the open one if it matches, otherwise a fresh one (closing the old). */
    public SessionState session(String key) {
        if (current != null && current.key().equals(key)) {
            return current;
        }
        closeCurrentSession();
        current = new SessionState(key);
        return current;
    }

    /**
     * Something the game showed this player and nobody else is told of in the match log: cards revealed to it, a value
     * a player announced. It is kept for the prompts of the whole game and goes into the notes of the turn.
     */
    public void sawSomething(boolean ownTurn, String line) {
        seen.add(line);
        record(ownTurn, line);
    }

    /** Appends a line to the transcript of the own turn or of the opponents' turns. */
    public void record(boolean ownTurn, String line) {
        (ownTurn ? turnTranscript : instantTranscript).add(line);
    }

    /** The player's turn begins: what they decided at instant speed since their last turn is shown from now on. */
    public void onOwnTurnBegan() {
        closeCurrentSession();
        turnTranscript.clear();
        turnPlan = "";
        lastTurnPlan = "";
        instantNotes = String.join("\n", instantTranscript);
        instantTranscript.clear();
    }

    /** The player's turn is over: its notes are the memory for next time, as they were written. */
    public void onOwnTurnEnded() {
        closeCurrentSession();
        lastTurnPlan = turnPlan; // the notes say what was done: what the plan says about blocking is not in them
        turnPlan = "";
        if (turnTranscript.isEmpty() && instantNotes.isEmpty()) {
            return; // nothing was decided: the notes of the last turn with decisions stay as they were
        }
        final StringBuilder notes = new StringBuilder();
        if (!instantNotes.isEmpty()) {
            notes.append("[Before that turn]\n").append(instantNotes);
        }
        if (!turnTranscript.isEmpty()) {
            notes.append(notes.length() == 0 ? "" : "\n\n").append("[In that turn]\n").append(String.join("\n", turnTranscript));
        }
        previousTurnNotes = notes.toString();
        instantNotes = ""; // part of the turn's notes above
        turnTranscript.clear();
    }

    /** An opponent's turn is over: its response session (if any) will not be used again. */
    public void onOtherTurnEnded() {
        closeCurrentSession();
    }

    private void closeCurrentSession() {
        if (current != null) {
            try {
                agent.endSession(current.key());
            } catch (RuntimeException e) {
                Logger.warn(e, "agent.endSession failed for {}", current.key());
            }
            current = null;
        }
    }
}
