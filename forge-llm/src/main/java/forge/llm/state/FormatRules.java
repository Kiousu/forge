package forge.llm.state;

import java.util.ArrayList;
import java.util.List;

import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.player.Player;

/**
 * The rules of a variant that no card states: what a seat has to be told at the start of a game of Planechase,
 * Archenemy or Vanguard. One line per variant in play, as Forge plays it.
 */
public final class FormatRules {
    private FormatRules() {
    }

    /** The rules lines for the variants of {@code me}'s game, each ending in a line break; empty if none applies. */
    public static String reminder(Player me) {
        final Game game = me.getGame();
        final GameRules rules = game.getRules();
        final StringBuilder sb = new StringBuilder();
        if (rules.hasAppliedVariant(GameType.Planechase)) {
            sb.append("Planechase rules: one plane card is active at a time. Its abilities are in effect for every player, and the"
                    + " player whose turn it is controls it. In a main phase of your turn, with an empty stack, you may roll the"
                    + " planar die: the first roll of a turn is free and each further roll that turn costs {1} more than the one"
                    + " before. One face of six is the planeswalker symbol (the game moves on to the next plane), one is chaos"
                    + " (the active plane's \"Whenever chaos ensues\" ability triggers), and four do nothing.\n");
        }
        if (rules.hasAppliedVariant(GameType.Archenemy)) {
            final List<String> archenemies = new ArrayList<>();
            for (Player p : game.getPlayers()) {
                if (p.isArchenemy()) {
                    archenemies.add(p.getName());
                }
            }
            final String who = archenemies.contains(me.getName()) ? "You are the archenemy and play"
                    : String.join(" and ", archenemies) + " is the archenemy and plays";
            sb.append("Archenemy rules: ").append(who).append(" alone against the other players, who are one team. Each"
                    + " player takes their own turn. The archenemy starts at 40 life and has a deck of scheme cards: at the"
                    + " start of the archenemy's first main phase each turn, its top scheme is set in motion and what it says"
                    + " happens. An ongoing scheme stays in the archenemy's command zone, in effect, until its text says it"
                    + " is abandoned.\n");
        }
        if (rules.hasAppliedVariant(GameType.ArchenemyRumble)) {
            sb.append("Archenemy Rumble rules: every player has a scheme deck and starts at 40 life, and plays for themselves. At the"
                    + " start of your first main phase each turn, your top scheme is set in motion and what it says happens. An"
                    + " ongoing scheme stays in its owner's command zone, in effect, until its text says it is abandoned.\n");
        }
        if (rules.hasAppliedVariant(GameType.Vanguard)) {
            sb.append("Vanguard rules: each player has an avatar card in the command zone. Its abilities work from there for the"
                    + " whole game, and it has changed that player's starting life and their starting and maximum hand size.\n");
        }
        return sb.toString();
    }
}
