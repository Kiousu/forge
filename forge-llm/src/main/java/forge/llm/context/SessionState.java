package forge.llm.context;

import java.util.HashSet;
import java.util.Set;

/** Book-keeping for one agent conversation (see {@link forge.llm.agent.AgentRequest#sessionKey()}). */
public final class SessionState {
    private final String key;
    private int decisions;
    private int logCursor;
    private final Set<String> cardTextSent = new HashSet<>();

    private int seenCursor;
    private String teamPlansTold = "";

    private int savedDecisions;
    private String savedTeamPlansTold = "";
    private int savedSeenCursor;
    private int savedLogCursor;
    private Set<String> savedCardTextSent = Set.of();

    SessionState(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    /** True until a prompt of this session has been delivered to the agent. */
    public boolean isNew() {
        return decisions == 0;
    }

    public int decisionNumber() {
        return decisions + 1;
    }

    public void promptBuilt(int newLogCursor) {
        promptBuilt(newLogCursor, seenCursor);
    }

    /** A prompt was built that tells the game log up to the first index and what the player was shown up to the second. */
    public void promptBuilt(int newLogCursor, int newSeenCursor) {
        decisions++;
        logCursor = newLogCursor;
        seenCursor = newSeenCursor;
    }

    /** How many of the things shown to the player ({@link Memory#seen()}) this session has already been told. */
    public int seenCursor() {
        return seenCursor;
    }

    /** The teammates' plans as this session was last told them (empty if it was told none). */
    public String teamPlansTold() {
        return teamPlansTold;
    }

    public void teamPlansTold(String plans) {
        teamPlansTold = plans;
    }

    /** Raw game-log index up to which this session has already been told what happened. */
    public int logCursor() {
        return logCursor;
    }

    /** Card names whose oracle text this session has already received. */
    public Set<String> cardTextSent() {
        return cardTextSent;
    }

    /**
     * Call before building a prompt. If delivering that prompt then fails, {@link #rollback()} makes the
     * session behave as if it had never been built, so the next attempt sends the same context again
     * instead of an update to a conversation the model never received.
     */
    public void checkpoint() {
        savedDecisions = decisions;
        savedLogCursor = logCursor;
        savedSeenCursor = seenCursor;
        savedTeamPlansTold = teamPlansTold;
        savedCardTextSent = new HashSet<>(cardTextSent);
    }

    public void rollback() {
        decisions = savedDecisions;
        logCursor = savedLogCursor;
        seenCursor = savedSeenCursor;
        teamPlansTold = savedTeamPlansTold;
        cardTextSent.clear();
        cardTextSent.addAll(savedCardTextSent);
    }
}
