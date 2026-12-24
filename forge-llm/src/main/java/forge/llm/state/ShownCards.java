package forge.llm.state;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The cards each opponent of one seat has shown in the course of the game: every card of theirs the seat has seen in a
 * public zone or had revealed to it, by card id, with where it was last seen. A model reads from it what an opponent's
 * deck has been shown to hold and where those cards are now; what is left in a library stays the model's own guess.
 *
 * <p>Only what a player at the table has seen is recorded, and too little rather than too much. The seat looks at the
 * table each time it gets priority: nothing is half-resolved then, so what is face up is face up. The game's event for
 * a card changing zones cannot be used for that, because an effect that exiles a card face down turns it face down
 * only after the move. The event is used for one thing: where a card already on record went when it left sight.</p>
 */
public final class ShownCards {
    /** Zones every player sees into. */
    private static final Set<ZoneType> IN_SIGHT = EnumSet.of(ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
            ZoneType.Stack, ZoneType.Command);

    /** One card: where it was last seen and in which turn; {@code inSight} false once it has left the public zones. */
    private record Seen(String name, String owner, ZoneType where, int turn, boolean inSight, boolean revealed) { }

    private record Move(ZoneType to, int turn) { }

    private final Map<Integer, Seen> seen = new LinkedHashMap<>();
    /** Moves out of sight since the last look, by card id. */
    private final Map<Integer, Move> left = new HashMap<>();

    /** A card changed zones (the game's event; any thread). Only a move out of the zones in sight is kept. */
    public synchronized void moved(int cardId, ZoneType from, ZoneType to, int turn) {
        if (to != null && IN_SIGHT.contains(to)) {
            left.remove(cardId); // back in sight: the next look finds it
        } else if (from != null && IN_SIGHT.contains(from)) {
            left.put(cardId, new Move(to, turn));
        }
    }

    /** The seat has priority: every card of an opponent that is face up in a public zone is on record from now on. */
    public synchronized void look(Player me) {
        final Game game = me.getGame();
        final int turn = game.getPhaseHandler().getTurn();
        final Set<Integer> inSight = new HashSet<>();
        final List<Card> cards = new ArrayList<>();
        game.getCardsIncludePhasingIn(ZoneType.Battlefield).forEach(cards::add);
        game.getCardsIn(List.of(ZoneType.Graveyard, ZoneType.Exile, ZoneType.Stack, ZoneType.Command)).forEach(cards::add);
        for (Card c : cards) {
            if (!shownTo(me, c)) {
                continue;
            }
            inSight.add(c.getId());
            final ZoneType zone = c.getZone() == null ? null : c.getZone().getZoneType();
            final Seen before = seen.get(c.getId());
            if (before == null || !before.inSight() || before.where() != zone) {
                seen.put(c.getId(), new Seen(nameOf(c), c.getOwner().getName(), zone, turn, true, false));
            }
        }
        for (Map.Entry<Integer, Seen> e : seen.entrySet()) {
            final Seen s = e.getValue();
            if (!s.inSight() || inSight.contains(e.getKey())) {
                continue;
            }
            final Move move = left.get(e.getKey());
            e.setValue(new Seen(s.name(), s.owner(), move == null ? null : move.to(), move == null ? turn : move.turn(), false, false));
        }
        left.clear(); // a move of a card that was never on record is of a card the seat did not see
    }

    /** Cards revealed to the seat from a zone it does not see into. */
    public synchronized void revealed(Player me, Iterable<Card> cards, ZoneType zone) {
        if (cards == null || zone == null || IN_SIGHT.contains(zone)) {
            return; // a card revealed in a public zone is found by the next look
        }
        final int turn = me.getGame().getPhaseHandler().getTurn();
        for (Card c : cards) {
            if (c == null || c.isToken() || c.getOwner() == null || !c.getOwner().isOpponentOf(me)) {
                continue;
            }
            seen.put(c.getId(), new Seen(nameOf(c), c.getOwner().getName(), zone, turn, false, true));
        }
    }

    private static boolean shownTo(Player me, Card c) {
        if (c.isToken() || c.isCopiedSpell() || c.getOwner() == null || !c.getOwner().isOpponentOf(me) || c.getZone() == null) {
            return false;
        }
        if (c.isFaceDown() && c.getZone().getZoneType() != ZoneType.Exile) {
            return false; // a face-down permanent or spell; in exile the view says whether the seat may look at it
        }
        return c.getView().canBeShownTo(me.getView());
    }

    /** The printed name: a card that is a copy of another while on the battlefield is still the card it is. */
    private static String nameOf(Card c) {
        return c.getPaperCard() != null ? c.getPaperCard().getName() : c.getName();
    }

    /**
     * The list as a section of a prompt, or an empty string if there is nothing to list.
     *
     * @param outOfSightOnly only the cards that have left the public zones: for a model that reads the board anyway
     *                       and must be given little
     */
    public synchronized String render(Player me, boolean outOfSightOnly) {
        // opponent -> card name -> where each copy is
        final Map<String, Map<String, List<Seen>>> byOwner = new LinkedHashMap<>();
        for (Player p : me.getGame().getRegisteredPlayers()) {
            if (p.isOpponentOf(me)) {
                byOwner.put(p.getName(), new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
            }
        }
        for (Seen s : seen.values()) {
            if (outOfSightOnly && s.inSight()) {
                continue;
            }
            final Map<String, List<Seen>> cards = byOwner.get(s.owner());
            if (cards != null) {
                cards.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
            }
        }
        final StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Map<String, List<Seen>>> owner : byOwner.entrySet()) {
            if (owner.getValue().isEmpty()) {
                continue;
            }
            sb.append("## ").append(owner.getKey()).append('\n');
            for (Map.Entry<String, List<Seen>> card : owner.getValue().entrySet()) {
                sb.append("- ").append(card.getKey()).append(" x").append(card.getValue().size()).append(": ")
                        .append(places(card.getValue())).append('\n');
            }
        }
        if (sb.length() == 0) {
            return "";
        }
        return (outOfSightOnly
                ? "\n# CARDS OF YOUR OPPONENTS NO LONGER IN SIGHT (seen earlier in this game, by name, with the number of "
                        + "different copies and where each went; a card that went to a hand or library may have moved on since)\n"
                : "\n# CARDS YOUR OPPONENTS HAVE SHOWN (every card of theirs you have seen in this game, in a public zone or "
                        + "revealed to you, by name, with the number of different copies and where each was last seen; a card "
                        + "that went to a hand or library may have moved on since. What else their decks hold is not known)\n")
                + sb;
    }

    /** "battlefield x2, hand (went there in turn 9)": equal places are counted together. */
    private static String places(List<Seen> copies) {
        final Map<String, Integer> counts = new LinkedHashMap<>();
        for (boolean inSight : new boolean[] {true, false}) { // the copies on the table first
            for (Seen s : copies) {
                if (s.inSight() == inSight) {
                    counts.merge(place(s), 1, Integer::sum);
                }
            }
        }
        final List<String> parts = new ArrayList<>();
        counts.forEach((place, n) -> parts.add(n > 1 ? place + " x" + n : place));
        return String.join(", ", parts);
    }

    private static String place(Seen s) {
        if (s.inSight()) {
            return switch (s.where()) {
                case Stack -> "on the stack";
                case Command -> "command zone";
                default -> s.where().name().toLowerCase(java.util.Locale.ROOT);
            };
        }
        if (s.where() == null) {
            return "out of sight since turn " + s.turn();
        }
        final String zone = s.where().name().toLowerCase(java.util.Locale.ROOT);
        return zone + (s.revealed() ? " (revealed to you in turn " : " (went there in turn ") + s.turn() + ")";
    }
}
