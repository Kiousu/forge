package forge.llm.state;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.card.Card;
import forge.game.spellability.SpellAbilityStackInstance;

/** Reads the engine's game log in chronological order, as plain lines, skipping the noisiest entry types. */
public final class MatchLogView {
    /** Mana payments and per-phase markers add volume but no information the board state does not already carry. */
    private static final Set<GameLogEntryType> SKIPPED = EnumSet.of(GameLogEntryType.MANA, GameLogEntryType.PHASE);

    /** Added to the line of a spell that is a copy: the engine's log says "cast" for a copy as for a card. */
    static final String COPY_NOTE = " [a copy made by an effect: no card was cast]";

    /** Per game, the ids of the stand-in cards of spell copies: the log entry of a copy names only that id. */
    private static final Map<Game, Set<Integer>> COPIES = Collections.synchronizedMap(new WeakHashMap<>());

    private MatchLogView() {
    }

    /**
     * Notes which spells on the stack are copies, so that their log lines can say so. Called when something is put
     * on the stack: once a copy has resolved, nothing in the game says any more that it was one.
     */
    public static void noteCopiesOnTheStack(Game game) {
        for (SpellAbilityStackInstance si : game.getStack()) {
            final Card host = si.getSourceCard();
            if (host != null && si.isSpell() && (si.getSpellAbility().isCopied() || host.isCopiedSpell())) {
                COPIES.computeIfAbsent(game, g -> Collections.synchronizedSet(new HashSet<>())).add(host.getId());
            }
        }
    }

    /**
     * The text of one log entry as the seat reads it, for a writer that takes each entry as it is made: a copy still
     * on the stack is noted first.
     */
    public static String text(Game game, GameLogEntry e) {
        if (e.type() == GameLogEntryType.STACK_ADD) {
            noteCopiesOnTheStack(game);
        }
        return line(e, COPIES.getOrDefault(game, Set.of()));
    }

    private static String line(GameLogEntry e, Set<Integer> copies) {
        if (e.type() != GameLogEntryType.STACK_ADD || e.sourceCard() == null || !copies.contains(e.sourceCard().getId())) {
            return e.message();
        }
        final int cast = e.message().indexOf(" cast ");
        return (cast < 0 ? e.message() : e.message().substring(0, cast) + " copied " + e.message().substring(cast + 6)) + COPY_NOTE;
    }

    /** Number of raw log entries so far; use as a cursor for {@link #since}. */
    public static int cursor(Game game) {
        return game.getGameLog().getAllEntries().size();
    }

    /** All log lines from raw entry index {@code cursor} on. */
    public static List<String> since(Game game, int cursor) {
        List<GameLogEntry> all = game.getGameLog().getAllEntries();
        final Set<Integer> copies = COPIES.getOrDefault(game, Set.of());
        List<String> lines = new ArrayList<>();
        for (int i = Math.max(0, cursor); i < all.size(); i++) {
            GameLogEntry e = all.get(i);
            if (!SKIPPED.contains(e.type())) {
                lines.add(line(e, copies));
            }
        }
        return lines;
    }

    /** Joins lines, keeping only the most recent {@code maxLines} (0 = unlimited) and saying so if truncated. */
    public static String render(List<String> lines, int maxLines) {
        if (lines.isEmpty()) {
            return "(nothing yet)";
        }
        StringBuilder sb = new StringBuilder();
        int from = 0;
        if (maxLines > 0 && lines.size() > maxLines) {
            from = lines.size() - maxLines;
            sb.append("... (").append(from).append(" earlier log lines omitted)\n");
        }
        for (int i = from; i < lines.size(); i++) {
            sb.append(lines.get(i)).append('\n');
        }
        return sb.toString().stripTrailing();
    }
}
