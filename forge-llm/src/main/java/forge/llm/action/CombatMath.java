package forge.llm.action;

import java.util.List;

import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.player.Player;

/**
 * Plain combat arithmetic for the prompts, as the cards stand: power, toughness, damage already marked, and the
 * keywords first strike, double strike, deathtouch, trample and indestructible. Nothing else is counted - no
 * prevention, protection, replacement effects or tricks - and the prompts say so. It is here, and not taken from
 * Forge's AI, because this module uses nothing of the built-in AI.
 */
public final class CombatMath {
    private CombatMath() {
    }

    /** Which of the two dies if {@code blocker} blocks {@code attacker} alone. */
    public record Duel(boolean blockerDies, boolean attackerDies) {
    }

    public static Duel duel(Card attacker, Card blocker) {
        final int a = Math.max(0, attacker.getNetCombatDamage());
        final int b = Math.max(0, blocker.getNetCombatDamage());
        // the first-strike step: creatures with first strike or double strike
        final int toBlockerFirst = strikesFirst(attacker) ? a : 0;
        final int toAttackerFirst = strikesFirst(blocker) ? b : 0;
        final boolean blockerDiesFirst = dies(blocker, toBlockerFirst, attacker);
        final boolean attackerDiesFirst = dies(attacker, toAttackerFirst, blocker);
        // the regular step: creatures still there that have no first strike, and double strikers again
        final int toBlocker = toBlockerFirst + (!attackerDiesFirst && strikesRegular(attacker) ? a : 0);
        final int toAttacker = toAttackerFirst + (!blockerDiesFirst && strikesRegular(blocker) ? b : 0);
        return new Duel(blockerDiesFirst || dies(blocker, toBlocker, attacker), attackerDiesFirst || dies(attacker, toAttacker, blocker));
    }

    /** The combat damage {@code attacker} deals to the player it attacks if nothing blocks it. */
    public static int damageIfUnblocked(Card attacker) {
        if (attacker.hasKeyword(Keyword.INFECT)) {
            return 0; // poison counters, not life
        }
        final int power = Math.max(0, attacker.getNetCombatDamage());
        return attacker.hasDoubleStrike() ? 2 * power : power;
    }

    /**
     * The combat damage the attackers deal to {@code defender} with the blocks declared in {@code combat} so far; where
     * a team shares its life total, to the players of the defender's team together.
     */
    public static int damageTo(Player defender, Combat combat) {
        int total = 0;
        for (Card attacker : combat.getAttackers()) {
            if (!(combat.getDefenderByAttacker(attacker) instanceof Player attacked) || !defender.sharesTeamWith(attacked)) {
                continue; // attacking another team, a planeswalker or a battle
            }
            final List<Card> blockers = combat.getBlockers(attacker);
            if (blockers == null || blockers.isEmpty()) {
                total += damageIfUnblocked(attacker);
            } else if (attacker.hasKeyword(Keyword.TRAMPLE) && !attacker.hasKeyword(Keyword.INFECT)) {
                total += trampleOver(attacker, blockers);
            }
        }
        return total;
    }

    /** What a blocked trampler still deals to the player: its damage beyond what kills its blockers, in each step. */
    private static int trampleOver(Card attacker, List<Card> blockers) {
        final int power = Math.max(0, attacker.getNetCombatDamage());
        int needed = 0;
        for (Card blocker : blockers) {
            needed += attacker.hasKeyword(Keyword.DEATHTOUCH) ? 1 : Math.max(0, blocker.getLethalDamage());
        }
        final int first = Math.max(0, power - needed);
        if (!attacker.hasDoubleStrike()) {
            return first;
        }
        final int stillNeeded = Math.max(0, needed - power); // what the first step left to do
        return first + Math.max(0, power - stillNeeded);
    }

    private static boolean strikesFirst(Card c) {
        return c.hasFirstStrike() || c.hasDoubleStrike();
    }

    private static boolean strikesRegular(Card c) {
        return !c.hasFirstStrike() || c.hasDoubleStrike();
    }

    private static boolean dies(Card creature, int damage, Card source) {
        if (damage <= 0 || creature.hasKeyword(Keyword.INDESTRUCTIBLE)) {
            return false;
        }
        return source.hasKeyword(Keyword.DEATHTOUCH) || damage >= creature.getLethalDamage();
    }
}
