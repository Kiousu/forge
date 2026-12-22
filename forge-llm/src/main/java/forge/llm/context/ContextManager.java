package forge.llm.context;

import java.util.ArrayList;
import java.util.List;

import org.tinylog.Logger;

import forge.llm.agent.AgentChoice;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.PlanAnswer;
import forge.llm.agent.PlanRequest;
import forge.llm.agent.SummaryRequest;

/**
 * Owns the memory lifecycle of one LLM player:
 *
 * <ul>
 *   <li>During the player's own turn one session stays open, so the model keeps full context as the turn
 *       progresses. Every decision and its reasoning is appended to the turn transcript.</li>
 *   <li>When the turn ends, the transcript is compressed into {@code previousTurnSummary} (replacing the
 *       one from the turn before; the old one is handed to the summarizer so memory carries forward).</li>
 *   <li>During opponents' turns, instant-speed decisions go to a separate transcript and responses use
 *       sessions that only know the last-turn summary.</li>
 *   <li>When the player's next turn begins, that instant-speed transcript is compressed into
 *       {@code instantSummary}; both summaries then go into the first prompt of the new turn.</li>
 * </ul>
 *
 * The strategist's plans live here too: a game plan made once, at the first decision with cards in hand, and a turn plan
 * made at the first decision of each own turn (and again after the draw step if that decision came before it) and
 * dropped when the turn ends. Both go into later prompts. In another player's turn a response plan is made at the
 * player's first decision with something to respond with, and kept for that turn.
 *
 * No game types in here: it deals in strings and the {@link DecisionAgent} so it can be tested in isolation.
 */
public final class ContextManager {
    private static final int FALLBACK_SUMMARY_CHARS = 1200;
    private static final String MADE_BEFORE_THE_DRAW = "The plan for this turn shown above was made before your draw step."
            + " Your draw step is over now: write the plan for the rest of the turn again, with the card drawn and what has"
            + " happened since in view, and keep what still holds.";

    private final String playerName;
    private final DecisionAgent agent;

    private String previousTurnSummary = "";
    private String instantSummary = "";
    private final List<String> turnTranscript = new ArrayList<>();
    private final List<String> instantTranscript = new ArrayList<>();
    private final List<String> seen = new ArrayList<>();
    private SessionState current;
    private int summariesMade;

    private String gamePlan = "";
    private boolean gamePlanAsked;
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
        return new Memory(previousTurnSummary, instantSummary, gamePlan, turnPlan, lastTurnPlan, responsePlan, List.copyOf(seen));
    }

    public int summariesMade() {
        return summariesMade;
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

    /** Appends a line to the transcript of the own turn or of the opponents' turns. */
    /**
     * Something the game showed this player and nobody else is told of in the match log: cards revealed to it, a value
     * a player announced. It is kept for the prompts of the whole game and goes into the notes the summaries are made of.
     */
    public void sawSomething(boolean ownTurn, String line) {
        seen.add(line);
        record(ownTurn, line);
    }

    public void record(boolean ownTurn, String line) {
        (ownTurn ? turnTranscript : instantTranscript).add(line);
    }

    /** The player's turn begins: compress what they did at instant speed since their last turn. */
    public void onOwnTurnBegan() {
        onOwnTurnBegan(null);
    }

    /**
     * @param hand the cards the player holds now, as the prompts name them, or null if not known. The notes say what
     *             was done and not what is held, and a summary written from them alone guessed at the hand.
     */
    public void onOwnTurnBegan(String hand) {
        closeCurrentSession();
        turnTranscript.clear();
        turnPlan = "";
        lastTurnPlan = "";
        if (instantTranscript.isEmpty()) {
            instantSummary = "";
            return;
        }
        instantSummary = compress(SummaryRequest.Kind.INSTANT_ACTIONS,
                String.join("\n", instantTranscript) + handNote("Your hand now", hand), "");
        instantTranscript.clear();
    }

    /** The player's turn is over: compress it into the memory for next time. */
    public void onOwnTurnEnded() {
        onOwnTurnEnded(null);
    }

    /** @param hand as for {@link #onOwnTurnBegan(String)} */
    public void onOwnTurnEnded(String hand) {
        closeCurrentSession();
        lastTurnPlan = turnPlan; // the summary below is 120 words: what the plan says about blocking does not survive it
        turnPlan = "";
        if (turnTranscript.isEmpty() && instantSummary.isEmpty()) {
            return; // nothing happened that is worth a model call; last turn's summary stays as it was
        }
        StringBuilder input = new StringBuilder();
        if (!instantSummary.isEmpty()) {
            input.append("[Instant-speed activity during the opponents' turns before this turn]\n")
                    .append(instantSummary).append("\n\n");
        }
        input.append("[This turn]\n").append(String.join("\n", turnTranscript)).append(handNote("Your hand at the end of this turn", hand));
        previousTurnSummary = compress(SummaryRequest.Kind.TURN, input.toString(), previousTurnSummary);
        instantSummary = ""; // folded into the turn summary above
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

    private static String handNote(String title, String hand) {
        return hand == null ? "" : "\n\n[" + title + ": these cards and no others]\n" + (hand.isBlank() ? "(no cards)" : hand);
    }

    private String compress(SummaryRequest.Kind kind, String transcript, String prior) {
        summariesMade++;
        try {
            String s = agent.summarize(new SummaryRequest(kind, playerName, transcript, prior));
            if (s != null && !s.isBlank()) {
                return s.trim();
            }
        } catch (RuntimeException e) {
            Logger.warn(e, "summarizer failed; keeping the raw tail of the transcript instead");
        }
        // The summary is memory, not a decision: losing detail beats losing the game, so keep the tail.
        return transcript.length() <= FALLBACK_SUMMARY_CHARS ? transcript
                : "..." + transcript.substring(transcript.length() - FALLBACK_SUMMARY_CHARS);
    }
}
