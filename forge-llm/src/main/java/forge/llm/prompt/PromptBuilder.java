package forge.llm.prompt;

import java.util.List;

import forge.game.Game;
import forge.game.player.Player;
import forge.llm.action.ActionSet;
import forge.llm.action.GameAction;
import forge.llm.action.UnavailableAction;
import forge.llm.agent.DecisionKind;
import forge.llm.context.Memory;
import forge.llm.context.SessionState;
import forge.llm.state.CommanderSummary;
import forge.llm.state.FormatRules;
import forge.llm.state.DeckSummary;
import forge.llm.state.GameStateRenderer;
import forge.llm.state.MatchLogView;

/**
 * Renders agent prompts. The first prompt of a session carries the complete context (standing
 * instructions, memory from earlier turns, decklist, the whole match log, full board); every later prompt
 * of the same session only carries what changed (new log lines, current board, fresh option list).
 */
public final class PromptBuilder {
    private final GameStateRenderer renderer = new GameStateRenderer();
    /** The cards the seat's opponents have shown; null for a builder that is given none. */
    private forge.llm.state.ShownCards shownCards;

    /** The list of opponents' shown cards that the prompts of this builder carry from now on. */
    public void shownCards(forge.llm.state.ShownCards shown) {
        this.shownCards = shown;
    }

    private void appendShownCards(StringBuilder sb, Player me, boolean outOfSightOnly) {
        if (shownCards != null) {
            sb.append(shownCards.render(me, outOfSightOnly));
        }
    }
    private final int maxLogLines;

    public PromptBuilder(int maxLogLines) {
        this.maxLogLines = maxLogLines;
    }

    /** Log lines kept in a compact full prompt (see {@link #full}). */
    public static final int COMPACT_LOG_LINES = 40;
    /** How many of the things shown to the player a prompt lists at most (the most recent ones). */
    static final int SEEN_LINES = 30;
    static final int COMPACT_SEEN_LINES = 10;
    /**
     * How much of the notes of the last turn a prompt holds at most, in characters: a turn of very many decisions is
     * cut to its most recent notes.
     */
    static final int NOTES_CHARS = 12000;
    static final int COMPACT_NOTES_CHARS = 2000;
    private static final String SEEN_NOTE = " (cards revealed to you and choices announced; these are not in the match log)\n";

    /** The most recent whole lines of {@code notes} that fit in {@code maxChars} (the last line always), saying how many were left out. */
    static String lastPart(String notes, int maxChars) {
        if (notes.length() <= maxChars) {
            return notes;
        }
        final String[] lines = notes.split("\n", -1);
        int from = lines.length - 1;
        int size = lines[from].length();
        while (from > 0 && size + 1 + lines[from - 1].length() <= maxChars) {
            from--;
            size += 1 + lines[from].length();
        }
        return "... (" + from + " earlier lines left out)\n" + String.join("\n", java.util.Arrays.copyOfRange(lines, from, lines.length));
    }

    /**
     * The seat's own notes of its last turn and of the opponents' turns since: each decision and the reason given for
     * it, as they were written at the time. What happened is in the match log; these say why.
     */
    private static void appendNotes(StringBuilder sb, Memory memory, int maxChars) {
        sb.append("## Your previous turn: what you decided and the reason given for each, word for word\n")
                .append(blankAs(lastPart(memory.previousTurnNotes(), maxChars), "(none - this is your first turn)")).append('\n');
        sb.append("## What you decided in the opponents' turns since then, word for word\n")
                .append(blankAs(lastPart(memory.instantNotes(), maxChars), "(none)")).append('\n');
    }

    /** Lists what the player was shown from index {@code from} on, the last {@code max} of it; nothing if there is none. */
    private static void appendSeen(StringBuilder sb, String heading, List<String> seen, int from, int max) {
        final int start = Math.max(Math.max(0, from), seen.size() - max);
        if (start >= seen.size()) {
            return;
        }
        sb.append(heading);
        for (String line : seen.subList(start, seen.size())) {
            sb.append("- ").append(line).append('\n');
        }
    }

    /**
     * Prompt for the first decision of a session. Advances the session's log cursor. The standing instructions
     * ({@link SystemPrompt#TEXT}) are not part of it: the agent supplies them as its system prompt.
     *
     * @param compact shortened variant for a model whose context window overflowed: only the most recent log
     *                lines and no library listing
     */
    public String full(Player me, DecisionKind kind, ActionSet set, Memory memory, SessionState session,
                       String headline, boolean compact) {
        final Game game = me.getGame();
        final StringBuilder sb = new StringBuilder();

        appendGame(sb, me);

        sb.append("\n# MEMORY\n");
        appendNotes(sb, memory, compact ? COMPACT_NOTES_CHARS : NOTES_CHARS);
        appendPlans(sb, memory, teammatesTurn(me));
        session.teamPlansTold(teamPlans(memory));

        sb.append("\n# YOUR DECK\n").append(DeckSummary.decklist(me)).append('\n');
        if (!compact) {
            sb.append("\n## Cards still in your library\n").append(DeckSummary.libraryComposition(me)).append('\n');
        }

        final int logLines = compact ? (maxLogLines > 0 ? Math.min(maxLogLines, COMPACT_LOG_LINES) : COMPACT_LOG_LINES) : maxLogLines;
        sb.append(compact ? "\n# MATCH LOG (only the most recent events; the context window is small)\n"
                        : "\n# MATCH LOG (everything that has happened so far)\n")
                .append(MatchLogView.render(MatchLogView.since(game, 0), logLines)).append('\n');
        appendSeen(sb, "\n# SHOWN TO YOU" + SEEN_NOTE, memory.seen(), 0, compact ? COMPACT_SEEN_LINES : SEEN_LINES);
        appendShownCards(sb, me, compact);

        appendBoardAndDecision(sb, me, kind, set, session, headline, "\n# CURRENT STATE\n");
        session.promptBuilt(MatchLogView.cursor(game), memory.seen().size());
        return sb.toString();
    }

    /** Prompt for a later decision in an already-open session. Advances the session's log cursor. */
    public String delta(Player me, DecisionKind kind, ActionSet set, Memory memory, SessionState session, String headline) {
        final Game game = me.getGame();
        final StringBuilder sb = new StringBuilder();
        sb.append("# UPDATE (decision ").append(session.decisionNumber()).append(" of this session)\n");
        sb.append("## What happened since your last decision\n")
                .append(MatchLogView.render(MatchLogView.since(game, session.logCursor()), maxLogLines)).append('\n');
        appendSeen(sb, "\n## Shown to you since your last decision" + SEEN_NOTE, memory.seen(), session.seenCursor(), SEEN_LINES);
        final String team = teamPlans(memory);
        if (!team.equals(session.teamPlansTold())) {
            // a teammate's strategist wrote a plan after this conversation began
            sb.append(team.isEmpty() ? "\n## Your teammates have no plan now\n" : "\n" + team.replace(TEAM_PLANS, TEAM_PLANS_NOW));
            session.teamPlansTold(team);
        }
        appendBoardAndDecision(sb, me, kind, set, session, headline, "\n## Current state\n");
        session.promptBuilt(MatchLogView.cursor(game), memory.seen().size());
        return sb.toString();
    }

    /**
     * A self-contained view of the game for a model that keeps no conversation: the game, memory, decklist, the
     * most recent log lines, the board, the text of every card on it, and the decision. Touches no session state.
     */
    public String snapshot(Player me, DecisionKind kind, ActionSet set, Memory memory, String headline) {
        return snapshot(me, kind, set, memory, headline, false);
    }

    /**
     * The snapshot a plan is made from, at the decision the plan is made at. The strategist plans from everything the
     * seat knows, so this one is not cut down for a fast model: it has the whole match log, the notes and what the
     * seat was shown at their full length, and the cards left in the library. Touches no session state.
     */
    public String planSnapshot(Player me, DecisionKind kind, ActionSet set, Memory memory, String headline) {
        return snapshot(me, kind, set, memory, headline, true);
    }

    private String snapshot(Player me, DecisionKind kind, ActionSet set, Memory memory, String headline, boolean forAPlan) {
        final Game game = me.getGame();
        final StringBuilder sb = new StringBuilder();
        appendGame(sb, me);
        sb.append("\n# MEMORY\n");
        appendNotes(sb, memory, forAPlan ? NOTES_CHARS : COMPACT_NOTES_CHARS);
        appendPlans(sb, memory, teammatesTurn(me));
        sb.append("\n# YOUR DECK\n").append(DeckSummary.decklist(me)).append('\n');
        if (forAPlan) {
            sb.append("\n## Cards still in your library\n").append(DeckSummary.libraryComposition(me)).append('\n');
            appendWholeLog(sb, game);
        } else {
            sb.append("\n# RECENT EVENTS\n")
                    .append(MatchLogView.render(MatchLogView.since(game, 0), COMPACT_LOG_LINES)).append('\n');
        }
        appendSeen(sb, "\n# SHOWN TO YOU" + SEEN_NOTE, memory.seen(), 0, forAPlan ? SEEN_LINES : COMPACT_SEEN_LINES);
        appendShownCards(sb, me, !forAPlan);
        final GameStateRenderer.Rendered rendered = renderer.render(me);
        sb.append("\n# CURRENT STATE\n").append(rendered.board()).append('\n');
        final String reference = renderer.cardReference(rendered.mentioned(), new java.util.HashSet<>());
        if (!reference.isEmpty()) {
            sb.append("\n## Card text\n").append(reference).append('\n');
        }
        sb.append("\n# DECISION\n").append(headline).append("\n\n");
        appendOptions(sb, set);
        return sb.toString();
    }

    /**
     * The situation a plan is made from: the game, memory, decklist, what is left in the library, the whole match log
     * and the board with its card text - the plan's snapshot without a decision. Touches no session state.
     */
    public String situation(Player me, Memory memory) {
        final Game game = me.getGame();
        final StringBuilder sb = new StringBuilder();
        appendGame(sb, me);
        final Player active = game.getPhaseHandler().getPlayerTurn();
        if (active == null) {
            sb.append("The game has not started: opening hands and mulligans.\n");
        } else {
            sb.append("Turn ").append(game.getPhaseHandler().getTurn()).append(", ")
                    .append(GameStateRenderer.whoseTurn(me, " and ")).append(".\n");
        }
        sb.append("\n# MEMORY\n");
        appendNotes(sb, memory, NOTES_CHARS);
        sb.append(teamPlans(memory));
        sb.append("\n# YOUR DECK\n").append(DeckSummary.decklist(me)).append('\n');
        sb.append("\n## Cards still in your library\n").append(DeckSummary.libraryComposition(me)).append('\n');
        appendWholeLog(sb, game);
        appendSeen(sb, "\n# SHOWN TO YOU" + SEEN_NOTE, memory.seen(), 0, SEEN_LINES);
        appendShownCards(sb, me, false);
        final GameStateRenderer.Rendered rendered = renderer.render(me);
        sb.append("\n# CURRENT STATE\n").append(rendered.board()).append('\n');
        final String reference = renderer.cardReference(rendered.mentioned(), new java.util.HashSet<>());
        if (!reference.isEmpty()) {
            sb.append("\n## Card text\n").append(reference).append('\n');
        }
        return sb.toString();
    }

    /** The match log from the first line on (or its last lines, if the seat is set to a limit). */
    private void appendWholeLog(StringBuilder sb, Game game) {
        sb.append("\n# MATCH LOG (everything that has happened so far)\n")
                .append(MatchLogView.render(MatchLogView.since(game, 0), maxLogLines)).append('\n');
    }

    /** The plan a strategist just made, put in front of the next prompt of an open session. */
    public String planNotice(String turnPlan) {
        return "# YOUR PLAN FOR THIS TURN (made just now by your strategist)\n" + turnPlan.trim() + "\n\n";
    }

    /** As {@link #planNotice}, for the plan made in another player's turn. */
    public String responsePlanNotice(String plan, boolean teammatesTurn) {
        return "# YOUR PLAN FOR THE REST OF THIS " + (teammatesTurn ? "TURN OF YOUR TEAMMATE" : "OPPONENT'S TURN")
                + " (made just now by your strategist)\n" + plan.trim() + "\n\n";
    }

    /** True in a turn that a teammate of {@code me} takes without {@code me}: not the seat's own turn, and no opponent's. */
    public static boolean teammatesTurn(Player me) {
        final Player active = me.getGame().getPhaseHandler().getPlayerTurn();
        return active != null && !me.getGame().getPhaseHandler().isPlayerTurn(me) && !me.isOpponentOf(active);
    }

    static void appendPlans(StringBuilder sb, Memory memory, boolean teammatesTurn) {
        if (!memory.gamePlan().isBlank()) {
            sb.append("## Game plan (from your strategist, ")
                    .append(memory.gamePlanTurn() > 0 ? "rewritten in turn " + memory.gamePlanTurn() : "written at the start of the game")
                    .append(": its reading of the game then. What the opponents have shown since, and a chance to win or to "
                            + "prevent a loss, come before it)\n")
                    .append(memory.gamePlan().trim()).append('\n');
        }
        if (!memory.threats().isBlank()) {
            sb.append("## Threats (from your strategist, written in turn ").append(memory.threatsTurn())
                    .append(": what each opponent could do next, as it stood then; the board now decides)\n")
                    .append(memory.threats().trim()).append('\n');
        }
        if (!memory.turnPlan().isBlank()) {
            sb.append("## Plan for this turn (from your strategist)\n").append(memory.turnPlan().trim()).append('\n');
        }
        if (!memory.responsePlan().isBlank()) {
            sb.append("## Plan for this ").append(teammatesTurn ? "turn of your teammate" : "opponent's turn")
                    .append(" (from your strategist, made at your first chance to act in it)\n")
                    .append(memory.responsePlan().trim()).append('\n');
        }
        if (!memory.lastTurnPlan().isBlank()) {
            sb.append("## Plan from your last turn (from your strategist; its steps are done or past, but what it says "
                    + "about the opponents' turns - what to block with, what to keep, what to hold mana for - still holds)\n")
                    .append(memory.lastTurnPlan().trim()).append('\n');
        }
        sb.append(teamPlans(memory));
    }

    private static final String TEAM_PLANS = "'s plans (written by their strategist for their own cards; you choose only for yours)\n";
    private static final String TEAM_PLANS_NOW = "'s plans as they are now (written by their strategist for their own cards; you choose only for yours)\n";

    /**
     * The plans of the seat's teammates, each under its own heading; an empty string if there are none. Teammates may
     * talk their play through, and the plans are what each of these seats has to say about its own.
     */
    static String teamPlans(Memory memory) {
        final StringBuilder sb = new StringBuilder();
        for (Memory.TeamPlans mate : memory.team()) {
            if (mate.isEmpty()) {
                continue;
            }
            sb.append("## Your teammate ").append(mate.name()).append(TEAM_PLANS);
            appendTeamPlan(sb, "Game plan", mate.gamePlan());
            appendTeamPlan(sb, "Plan for this turn", mate.turnPlan());
            appendTeamPlan(sb, "Plan for this turn of the opponents", mate.responsePlan());
            appendTeamPlan(sb, "Plan from their last turn (its steps are done or past)", mate.lastTurnPlan());
        }
        return sb.toString();
    }

    private static void appendTeamPlan(StringBuilder sb, String label, String plan) {
        if (!plan.isBlank()) {
            sb.append("- ").append(label).append(": ").append(plan.trim()).append('\n');
        }
    }

    /**
     * Who the seat is and whom it plays with and against, and the rules of the format that the cards do not say.
     * A player of the seat's own team is a teammate, never an opponent.
     */
    private static void appendGame(StringBuilder sb, Player me) {
        final Game game = me.getGame();
        sb.append("# GAME\n");
        sb.append("You are ").append(me.getName()).append(". Format: ").append(CommanderSummary.formatName(game)).append(". ");
        sb.append("Opponents: ").append(String.join(", ", me.getOpponents().stream().map(Player::getName).toList())).append(".");
        final List<String> mates = me.getTeamMates(false).stream().map(Player::getName).toList();
        if (!mates.isEmpty()) {
            sb.append(mates.size() == 1 ? " Teammate: " : " Teammates: ").append(String.join(", ", mates)).append(".");
        }
        sb.append('\n');
        if (game.getRules().hasSharedTeamTurns()) {
            sb.append("Two-Headed Giant rules: you and your teammate take each turn together and share one life total"
                    + " (damage or life loss to either of you comes off it) and one poison total, which loses at "
                    + game.getRules().getPoisonCountersToLose() + ". Your team attacks and blocks together: each of you chooses"
                    + " for your own creatures, and either of you can block a creature that attacks the other. You see each"
                    + " other's hands. Each of you has your own cards, mana and permanents, and plays only your own.\n");
        }
        if (CommanderSummary.isCommanderGame(game)) {
            sb.append(CommanderSummary.rulesReminder(me)).append('\n');
        }
        sb.append(FormatRules.reminder(me));
    }

    /** A short reminder appended on retry when the previous answer was rejected. */
    public String retry(String problem, ActionSet set) {
        StringBuilder sb = new StringBuilder();
        sb.append("# YOUR PREVIOUS ANSWER WAS REJECTED\n").append(problem).append("\n\n");
        appendOptions(sb, set);
        return sb.toString();
    }

    private void appendBoardAndDecision(StringBuilder sb, Player me, DecisionKind kind, ActionSet set,
                                        SessionState session, String headline, String boardHeading) {
        GameStateRenderer.Rendered rendered = renderer.render(me);
        sb.append(boardHeading).append(rendered.board()).append('\n');

        String reference = renderer.cardReference(rendered.mentioned(), session.cardTextSent());
        if (!reference.isEmpty()) {
            sb.append("\n## Card text (cards not shown before in this session)\n").append(reference).append('\n');
        }

        sb.append("\n# DECISION\n").append(headline).append("\n\n");
        appendOptions(sb, set);
    }

    private void appendOptions(StringBuilder sb, ActionSet set) {
        sb.append("## AVAILABLE ACTIONS (choose from these ids only)\n");
        for (GameAction a : set.actions()) {
            sb.append(a.toPromptLine()).append('\n');
        }
        if (!set.unavailable().isEmpty()) {
            sb.append("\n## CANNOT DO RIGHT NOW (do not attempt)\n");
            for (UnavailableAction u : set.unavailable()) {
                sb.append("- ").append(u.toPromptLine()).append('\n');
            }
        }
    }


    private static String blankAs(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }
}
