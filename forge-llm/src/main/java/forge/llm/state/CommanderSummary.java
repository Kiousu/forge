package forge.llm.state;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.game.Game;
import forge.game.GameType;
import forge.game.card.Card;
import forge.game.player.Player;

/**
 * Commander-specific facts for the prompt: where each player's commander is, how many times it has been cast
 * (and so what the commander tax is), and how much combat damage each player has taken from which commander.
 * All of it is public information.
 */
public final class CommanderSummary {
    /** 21 or more combat damage from a single commander loses the game. */
    public static final int LETHAL_COMMANDER_DAMAGE = 21;

    private CommanderSummary() {
    }

    public static boolean isCommanderGame(Game game) {
        return game.getRules().hasCommander();
    }

    /** Forge counts commander damage in Commander alone: the other commander formats have no such rule. */
    public static boolean countsCommanderDamage(Game game) {
        return game.getRules().hasAppliedVariant(GameType.Commander);
    }

    /** Every variant in play, by its name ("Commander, Planechase"), or the plain game type when there is none. */
    public static String formatName(Game game) {
        final List<String> names = new ArrayList<>();
        for (GameType variant : GameType.values()) {
            if (variant != game.getRules().getGameType() && game.getRules().hasAppliedVariant(variant)) {
                names.add(variant.toString());
            }
        }
        return names.isEmpty() ? game.getRules().getGameType().toString() : String.join(", ", names);
    }

    /** True for the instant or sorcery an Oathbreaker deck keeps in the command zone next to its Oathbreaker. */
    public static boolean isSignatureSpell(Card commander) {
        return commander.getGame().getRules().hasAppliedVariant(GameType.Oathbreaker) && (commander.isInstant() || commander.isSorcery());
    }

    /** Extra generic mana the next cast of this commander from the command zone costs (2 per earlier cast). */
    public static int commanderTax(Player owner, Card commander) {
        return 2 * owner.getCommanderCast(commander);
    }

    /** Lines about one player's commander(s) and the commander damage taken, for that player's block of the prompt. */
    public static List<String> linesFor(Player player) {
        final List<String> lines = new ArrayList<>();
        final boolean oathbreaker = player.getGame().getRules().hasAppliedVariant(GameType.Oathbreaker);
        for (Card commander : player.getCommanders()) {
            final String where = commander.getZone() == null ? "nowhere" : commander.getZone().getZoneType().toString();
            final int casts = player.getCommanderCast(commander);
            final String what = !oathbreaker ? "Commander" : isSignatureSpell(commander) ? "Signature spell" : "Oathbreaker";
            final StringBuilder sb = new StringBuilder(what).append(": ").append(commander.getName()).append(" (#")
                    .append(commander.getId()).append(") - in ").append(where).append(", cast ").append(casts)
                    .append(casts == 1 ? " time" : " times");
            if (casts > 0) {
                sb.append("; casting it from the command zone costs {").append(2 * casts).append("} more");
            }
            lines.add(sb.toString());
        }

        final List<String> damage = new ArrayList<>();
        for (Map.Entry<Card, Integer> e : player.getCommanderDamage()) {
            if (e.getValue() > 0 && countsCommanderDamage(player.getGame())) {
                final Player controller = e.getKey().getController();
                damage.add(e.getValue() + " from " + e.getKey().getName()
                        + (controller == null ? "" : " (" + controller.getName() + ")")
                        + (e.getValue() >= LETHAL_COMMANDER_DAMAGE ? " - LETHAL" : ""));
            }
        }
        if (!damage.isEmpty()) {
            lines.add("Commander damage taken (" + LETHAL_COMMANDER_DAMAGE + " from one commander is lethal): " + String.join("; ", damage));
        }
        return lines;
    }

    /** Short rules reminder for the first prompt of a session in a game with commanders. */
    public static String rulesReminder(Player me) {
        final Game game = me.getGame();
        final int opponents = me.getOpponents().size();
        final boolean oathbreaker = game.getRules().hasAppliedVariant(GameType.Oathbreaker);
        // Tiny Leaders gives the choice for the graveyard and exile alone: a leader put into its hand or library stays there
        final String back = game.getRules().hasAppliedVariant(GameType.TinyLeaders)
                ? "if it would go to the graveyard or exile you may put it into the command zone instead (not from your hand or library); "
                : "if it would go to your hand, library, graveyard or exile you may put it into the command zone instead; ";
        return "Commander rules: you may cast your commander from the command zone (each earlier cast adds {2}); " + back
                + (!countsCommanderDamage(game)
                ? "this format has no commander damage rule: damage from a commander is ordinary damage. "
                // with Two-Headed Giant, the format page counts it against the team, and so does Forge
                : game.getRules().hasSharedTeamTurns()
                ? "a team loses when a single commander has dealt " + LETHAL_COMMANDER_DAMAGE + " combat damage to its players together. "
                : "a player who has taken " + LETHAL_COMMANDER_DAMAGE + " combat damage from a single commander loses. ")
                + (oathbreaker ? "Your commander is your Oathbreaker, a planeswalker, and with it comes a signature spell: you may cast "
                  + "the signature spell from the command zone only while your Oathbreaker is on the battlefield under your control, "
                  + "it has its own {2} for each earlier cast, and it always goes back to the command zone. " : "")
                + (opponents > 1
                ? "There are " + opponents + " opponents: choose which one each attacker attacks, watch every opponent's "
                  + "board" + (countsCommanderDamage(game) ? " and commander damage" : "") + ", and remember anyone can become the threat."
                : "");
    }
}
