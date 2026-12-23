package forge.llm.state;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.llm.action.PriorityActionEnumerator;

/**
 * Turns the live game into text from one player's point of view. Only information that player is entitled
 * to see is rendered: their own hand, but just the size of every other hand and of every library.
 */
public final class GameStateRenderer {

    /** The board text plus the distinct cards it mentions (for the oracle-text reference section). */
    public record Rendered(String board, List<Card> mentioned) {
    }

    public Rendered render(Player me) {
        final Game game = me.getGame();
        final PhaseHandler ph = game.getPhaseHandler();
        final Map<String, Card> mentioned = new LinkedHashMap<>();
        final StringBuilder sb = new StringBuilder();

        if (ph.getPlayerTurn() == null || ph.getPhase() == null) {
            sb.append("The game has not started: opening hands and mulligans.\n");
        } else {
            sb.append("Turn ").append(ph.getTurn()).append(" - ").append(turnOf(ph)).append("'s turn - ")
                    .append(ph.getPhase().nameForUi).append(" - priority: ")
                    .append(ph.getPriorityPlayer() == null ? "nobody" : ph.getPriorityPlayer().getName()).append('\n');
        }
        if (ph.getPlayerTurn() != null) {
            sb.append(ph.isPlayerTurn(me) ? "It is " + (ph.getActivePlayers().size() > 1 ? "YOUR TEAM's" : "YOUR") + " turn.\n"
                    : "It is " + (!me.isOpponentOf(ph.getPlayerTurn()) ? "your TEAMMATE's"
                    : ph.getActivePlayers().size() > 1 ? "the OPPONENTS'" : "an OPPONENT's") + " turn - you can only act at instant speed.\n");
        }
        activePlanes(sb, game, mentioned);
        sb.append("Your available mana: ").append(ManaSummary.describe(me)).append('\n');
        sb.append("Lands played this turn: ").append(me.getLandsPlayedThisTurn()).append(" of ")
                .append(me.getMaxLandPlaysInfinite() ? "unlimited" : String.valueOf(me.getMaxLandPlays())).append('\n');

        sb.append("\n## Players\n");
        playerBlock(sb, me, me, mentioned);
        for (Player p : game.getPlayers()) {
            if (!p.equals(me)) {
                playerBlock(sb, me, p, mentioned);
            }
        }

        sb.append("\n## Your hand\n");
        CardCollectionView hand = me.getCardsIn(ZoneType.Hand);
        if (hand.isEmpty()) {
            sb.append("(empty)\n");
        }
        for (Card c : hand) {
            mention(mentioned, c);
            sb.append("- ").append(c.getName()).append(" (#").append(c.getId()).append(") ").append(costOf(c))
                    .append(c.getType()).append('\n');
        }

        final List<String> waiting = inEffect(game, me);
        if (!waiting.isEmpty()) {
            sb.append("\n## In effect (left by spells and abilities that have resolved; on no card's printed text)\n");
            for (String line : waiting) {
                sb.append("- ").append(line).append('\n');
            }
        }

        sb.append("\n## Stack (top first)\n");
        if (game.getStack().isEmpty()) {
            sb.append("(empty)\n");
        } else {
            int i = 1;
            for (SpellAbilityStackInstance si : game.getStack()) {
                Card host = si.getSourceCard();
                if (host != null) {
                    mention(mentioned, host);
                }
                // a copy has its card's name and is no card: a storm copy is not a second spell cast
                final boolean copy = si.getSpellAbility().isCopied() || host != null && host.isCopiedSpell();
                sb.append(i++).append(". ").append(si.getStackDescription())
                        .append(copy ? " [a copy made by an effect: not a card, and it was not cast]" : "").append(" [controlled by ")
                        .append(si.getSpellAbility().getActivatingPlayer() == null ? "?" : si.getSpellAbility().getActivatingPlayer().getName()).append("]\n");
            }
        }

        final Combat combat = ph.getCombat();
        if (combat != null && !combat.getAttackers().isEmpty()) {
            sb.append("\n## Combat\n");
            for (Card attacker : combat.getAttackers()) {
                sb.append("- ").append(attacker.getName()).append(" (#").append(attacker.getId()).append(") ")
                        .append(pt(attacker)).append(PriorityActionEnumerator.keywordNote(attacker)).append(" attacks ")
                        .append(combat.getDefenderByAttacker(attacker));
                CardCollection blockers = combat.getBlockers(attacker);
                if (blockers != null && !blockers.isEmpty()) {
                    sb.append(", blocked by ");
                    List<String> names = new ArrayList<>();
                    for (Card b : blockers) {
                        names.add(b.getName() + " (#" + b.getId() + ") " + pt(b) + PriorityActionEnumerator.keywordNote(b));
                    }
                    sb.append(String.join(", ", names));
                } else if (ph.getPhase().isAfter(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS)) {
                    sb.append(", unblocked");
                }
                sb.append('\n');
            }
        }
        return new Rendered(sb.toString().stripTrailing(), new ArrayList<>(mentioned.values()));
    }

    /**
     * Planechase: the plane (or phenomenon) the game is on. Forge keeps it in the command zone of the player whose turn
     * it is, where it would read as that player's own card.
     */
    private static void activePlanes(StringBuilder sb, Game game, Map<String, Card> mentioned) {
        final List<Card> planes = game.getActivePlanes();
        if (planes == null) {
            return;
        }
        for (Card plane : planes) {
            mention(mentioned, plane);
            sb.append(plane.isPhenomenon() ? "Active phenomenon (it happens once, then the game moves on to the next plane): "
                    : "Active plane (in effect for every player; the player whose turn it is controls it, so \"you\" in its text is that player): ")
                    .append(plane.getName()).append(" (#").append(plane.getId()).append(")\n");
        }
    }

    /** The names of the players whose turn it is: one, or the team that takes it together. */
    private static String turnOf(PhaseHandler ph) {
        return String.join(" and ", ph.getActivePlayers().stream().map(Player::getName).toList());
    }

    /** Whose turn it is, from {@code me}'s seat: "your turn", "your team's turn" or the names of the players taking it. */
    public static String whoseTurn(Player me, String and) {
        final PhaseHandler ph = me.getGame().getPhaseHandler();
        if (ph.isPlayerTurn(me)) {
            return ph.getActivePlayers().size() > 1 ? "your team's turn" : "your turn";
        }
        return String.join(and, ph.getActivePlayers().stream().map(Player::getName).toList()) + "'s turn";
    }

    /** Oracle text for the given cards, skipping names already sent earlier in the session. */
    public String cardReference(List<Card> cards, java.util.Set<String> alreadySent) {
        final StringBuilder sb = new StringBuilder();
        for (Card c : cards) {
            if (!alreadySent.add(c.getName())) {
                continue;
            }
            String text = c.getOracleText();
            sb.append("- ").append(c.getName()).append(": ").append(costOf(c)).append(c.getType());
            if (c.isCreature()) {
                sb.append(' ').append(c.getCurrentPower()).append('/').append(c.getCurrentToughness());
            }
            if (text != null && !text.isBlank()) {
                sb.append(" | ").append(text.replace("\r", "").replace("\\n", "\n").replace("\n", " / "));
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    // ---- players and zones ------------------------------------------------------------------------------

    /**
     * What resolved spells and abilities have left behind: effects that last a while (Forge keeps each on a card in
     * the command zone that the zone listing leaves out) and delayed triggers waiting for their event. Each line names
     * the source and whose it is, since "you" in the text means that player.
     */
    private static List<String> inEffect(Game game, Player me) {
        final java.util.Set<String> lines = new java.util.LinkedHashSet<>();
        for (Player p : game.getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Command)) {
                if (!c.isImmutable() || c.isEmblem() || c.getEffectSource() == null) {
                    continue; // emblems are listed with the command zone; the rest is the game's own bookkeeping
                }
                final List<String> texts = new ArrayList<>();
                c.getTriggers().forEach(t -> texts.add(t.toString()));
                c.getStaticAbilities().forEach(s -> texts.add(s.toString()));
                c.getReplacementEffects().forEach(r -> texts.add(r.getDescription()));
                for (String text : texts) {
                    addInEffect(lines, me, c.getEffectSource(), p, text);
                }
            }
        }
        for (forge.game.trigger.Trigger t : game.getTriggerHandler().getDelayedTriggers()) {
            final forge.game.spellability.SpellAbility from = t.getSpawningAbility();
            final Card host = t.getHostCard();
            String text = t.toString();
            if ((text == null || text.isBlank()) && from != null) {
                text = from.getDescription();
            }
            final Player whose = from != null && from.getActivatingPlayer() != null ? from.getActivatingPlayer()
                    : host == null ? null : host.getController();
            addInEffect(lines, me, host, whose, text);
        }
        return new ArrayList<>(lines);
    }

    private static void addInEffect(java.util.Set<String> lines, Player me, Card source, Player whose, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        final String from = source == null ? "an effect" : source.getName() + " (#" + source.getId() + ")";
        final String owner = whose == null ? "" : whose.equals(me) ? ", yours" : ", " + whose.getName() + "'s (\"you\" in it is "
                + whose.getName() + ")";
        lines.add(from + owner + ": " + text.replace("\r", "").replace("\\n", " / ").replace("\n", " / ").trim());
    }

    private void playerBlock(StringBuilder sb, Player me, Player p, Map<String, Card> mentioned) {
        sb.append("\n### ").append(p.equals(me) ? "YOU" : me.isOpponentOf(p) ? "OPPONENT" : "TEAMMATE").append(": ").append(p.getName())
                .append(" | life ").append(p.getLife());
        if (p.getPoisonCounters() > 0) {
            sb.append(" | poison ").append(p.getPoisonCounters());
        }
        sb.append(" | hand ").append(p.getCardsIn(ZoneType.Hand).size())
                .append(" | library ").append(p.getCardsIn(ZoneType.Library).size())
                .append(" | graveyard ").append(p.getCardsIn(ZoneType.Graveyard).size())
                .append(" | exile ").append(p.getCardsIn(ZoneType.Exile).size()).append('\n');

        CardCollectionView battlefield = p.getCardsIn(ZoneType.Battlefield);
        CardCollectionView creatures = CardLists.filter(battlefield, Card::isCreature);
        CardCollectionView lands = CardLists.filter(battlefield, c -> c.isLand() && !c.isCreature());
        CardCollectionView others = CardLists.filter(battlefield, c -> !c.isCreature() && !c.isLand());

        if (!p.equals(me)) {
            // cards of another player's hand the rules let this seat see: a teammate's whole hand in Two-Headed Giant
            final CardCollectionView visible = CardLists.filter(p.getCardsIn(ZoneType.Hand), c -> c.getView().canBeShownTo(me.getView()));
            if (!visible.isEmpty()) {
                final int hidden = p.getCardsIn(ZoneType.Hand).size() - visible.size();
                zoneLine(sb, "Hand", visible, me, mentioned);
                if (hidden > 0) {
                    sb.setLength(sb.length() - 1);
                    sb.append(" and ").append(hidden).append(" you cannot see\n");
                }
            }
        }
        sb.append("Battlefield:\n");
        if (battlefield.isEmpty()) {
            sb.append("  (nothing)\n");
        }
        permanents(sb, "Creatures", creatures, me, mentioned);
        permanents(sb, "Other permanents", others, me, mentioned);
        landLine(sb, lands, mentioned);

        zoneLine(sb, "Graveyard", p.getCardsIn(ZoneType.Graveyard), me, mentioned);
        zoneLine(sb, "Exile", p.getCardsIn(ZoneType.Exile), me, mentioned);
        // the engine parks its own bookkeeping effects in the command zone too; only real cards and emblems matter
        zoneLine(sb, "Command zone", CardLists.filter(p.getCardsIn(ZoneType.Command),
                c -> (!c.isImmutable() || c.isEmblem()) && !c.isPlane() && !c.isPhenomenon()), me, mentioned);
        if (CommanderSummary.isCommanderGame(p.getGame())) {
            for (String line : CommanderSummary.linesFor(p)) {
                sb.append(line).append('\n');
            }
        }
    }

    private void permanents(StringBuilder sb, String label, CardCollectionView cards, Player me, Map<String, Card> mentioned) {
        if (cards.isEmpty()) {
            return;
        }
        sb.append("  ").append(label).append(":\n");
        for (Card c : cards) {
            if (!c.getView().canBeShownTo(me.getView())) {
                // no id either: ids are handed out in decklist order, so one next to known cards would hint at identity
                sb.append("    - a face-down permanent controlled by ").append(c.getController().getName()).append('\n');
                continue;
            }
            mention(mentioned, c);
            sb.append("    - ").append(c.getName()).append(" (#").append(c.getId()).append(")");
            if (c.isCreature()) {
                sb.append(' ').append(pt(c));
                if (c.getDamage() > 0) {
                    sb.append(" (").append(c.getDamage()).append(" damage)");
                }
            }
            sb.append(" [").append(c.getType()).append(']');
            sb.append(c.isTapped() ? " TAPPED" : " untapped");
            final String keywords = PriorityActionEnumerator.keywords(c);
            if (!keywords.isEmpty()) {
                sb.append(", keywords now: ").append(keywords);
            }
            if (c.isCreature() && c.isSick() && c.getGame().getPhaseHandler().isPlayerTurn(c.getController())) {
                sb.append(", summoning sick");
            }
            if (c.isToken()) {
                sb.append(", token");
            }
            String counters = counters(c);
            if (!counters.isEmpty()) {
                sb.append(", counters: ").append(counters);
            }
            if (c.getAttachedTo() != null) {
                sb.append(", attached to ").append(c.getAttachedTo());
            }
            if (c.getAttachedCards() != null && !c.getAttachedCards().isEmpty()) {
                List<String> names = new ArrayList<>();
                for (Card a : c.getAttachedCards()) {
                    names.add(a.getName() + " (#" + a.getId() + ")");
                }
                sb.append(", attached: ").append(String.join(", ", names));
            }
            sb.append('\n');
        }
    }

    private void landLine(StringBuilder sb, CardCollectionView lands, Map<String, Card> mentioned) {
        if (lands.isEmpty()) {
            return;
        }
        Map<String, int[]> grouped = new LinkedHashMap<>(); // name -> {total, untapped}
        for (Card c : lands) {
            mention(mentioned, c);
            int[] n = grouped.computeIfAbsent(c.getName(), k -> new int[2]);
            n[0]++;
            if (!c.isTapped()) {
                n[1]++;
            }
        }
        List<String> parts = new ArrayList<>();
        grouped.forEach((name, n) -> parts.add(name + " x" + n[0] + " (" + n[1] + " untapped)"));
        sb.append("  Lands: ").append(String.join(", ", parts)).append('\n');
    }

    private void zoneLine(StringBuilder sb, String label, CardCollectionView cards, Player me, Map<String, Card> mentioned) {
        if (cards.isEmpty()) {
            return;
        }
        List<String> names = new ArrayList<>();
        for (Card c : cards) {
            if (!c.getView().canBeShownTo(me.getView())) {
                names.add("a face-down card");
                continue;
            }
            mention(mentioned, c);
            names.add(c.getName() + " (#" + c.getId() + ")");
        }
        sb.append(label).append(": ").append(String.join(", ", names)).append('\n');
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static void mention(Map<String, Card> mentioned, Card c) {
        mentioned.putIfAbsent(c.getName(), c);
    }

    private static String pt(Card c) {
        return c.getNetPower() + "/" + c.getNetToughness();
    }

    private static String costOf(Card c) {
        return c.getManaCost() == null || c.getManaCost().isNoCost() ? "" : c.getManaCost() + " ";
    }

    private static String counters(Card c) {
        StringBuilder sb = new StringBuilder();
        for (com.google.common.collect.Multiset.Entry<CounterType> e : c.getCounters().entrySet()) {
            if (e.getCount() > 0) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(e.getElement().getCounterOnCardDisplayName()).append(" x").append(e.getCount());
            }
        }
        return sb.toString();
    }
}
