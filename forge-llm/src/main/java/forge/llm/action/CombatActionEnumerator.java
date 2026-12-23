package forge.llm.action;

import java.util.ArrayList;
import java.util.List;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.player.Player;

/** Which attacks and blocks are legal for a player, straight from the engine's own combat rules. */
public final class CombatActionEnumerator {

    /** Every (creature, defender) pair that could legally be declared as an attack, and why the rest cannot attack. */
    public ActionSet attacks(Player attacker, Combat combat) {
        final List<GameAction> out = new ArrayList<>();
        final List<UnavailableAction> unavailable = new ArrayList<>();
        // creatures that an effect forces to attack ("attacks each combat if able", goad, ...): an attack that leaves them home is rejected
        final java.util.Set<Card> mandatory = combat.getAttackConstraints().getLegalAttackers().getLeft().keySet();
        for (Card creature : attacker.getCreaturesInPlay()) {
            if (!CombatUtil.canAttack(creature)) {
                unavailable.add(new UnavailableAction(PriorityActionEnumerator.cardLabel(creature) + " cannot attack",
                        whyNotAttacking(creature)));
                continue;
            }
            final List<GameEntity> defenders = new ArrayList<>();
            for (GameEntity defender : combat.getDefenders()) {
                if (CombatUtil.canAttack(creature, defender)) {
                    defenders.add(defender);
                }
            }
            final List<GameEntity> owedTo = mandatory.contains(creature)
                    ? owedTo(combat.getAttackConstraints().getRequirements().get(creature), defenders) : List.of();
            for (GameEntity defender : defenders) {
                out.add(new AttackAction(creature, defender, mandatory.contains(creature), owedTo));
            }
        }
        return new ActionSet(out, unavailable);
    }

    /**
     * The defenders a creature that must attack owes its attack to ("attacks its owner this turn if able"): those that
     * leave the fewest of its requirements unmet. Empty if every defender it can attack does equally well.
     */
    private static List<GameEntity> owedTo(forge.game.combat.AttackRequirement requirement, List<GameEntity> defenders) {
        if (requirement == null || defenders.size() < 2) {
            return List.of();
        }
        int fewest = Integer.MAX_VALUE;
        for (GameEntity defender : defenders) {
            fewest = Math.min(fewest, requirement.countOwnViolations(defender));
        }
        final List<GameEntity> best = new ArrayList<>();
        for (GameEntity defender : defenders) {
            if (requirement.countOwnViolations(defender) == fewest) {
                best.add(defender);
            }
        }
        return best.size() == defenders.size() ? List.of() : best;
    }

    /** Every (blocker, attacker) pair that could legally be declared as a block by {@code defender}, and why the rest cannot block. */
    public ActionSet blocks(Player defender, Combat combat) {
        final List<GameAction> out = new ArrayList<>();
        final List<UnavailableAction> unavailable = new ArrayList<>();
        final List<Card> attackers = new ArrayList<>();
        for (Card a : combat.getAttackers()) {
            // a player blocks what attacks them or theirs, and in a team that shares its turns what attacks a teammate (CR 805.10d)
            if (defender.sharesTeamWith(combat.getDefenderPlayerByAttacker(a))) {
                attackers.add(a);
            }
        }
        for (Card blocker : defender.getCreaturesInPlay()) {
            if (!CombatUtil.canBlock(blocker, combat)) {
                unavailable.add(new UnavailableAction(PriorityActionEnumerator.cardLabel(blocker) + " cannot block",
                        blocker.isTapped() ? "it is tapped" : "a restriction or effect prevents it from blocking"));
                continue;
            }
            boolean blocksAny = false;
            for (Card attacker : attackers) {
                if (CombatUtil.canBlock(attacker, blocker, combat)) {
                    out.add(new BlockAction(blocker, attacker, CombatUtil.getMinNumBlockersForAttacker(attacker, defender)));
                    blocksAny = true;
                }
            }
            if (!blocksAny) {
                unavailable.add(new UnavailableAction(PriorityActionEnumerator.cardLabel(blocker) + " cannot block",
                        "none of the attackers can be blocked by it (evasion such as flying/fear, or a restriction)"));
            }
        }
        return new ActionSet(out, unavailable);
    }

    private static String whyNotAttacking(Card creature) {
        if (creature.isTapped()) {
            return "it is tapped";
        }
        if (creature.isSick()) {
            return "summoning sick (it has not been under your control since your turn began)";
        }
        if (creature.hasKeyword(Keyword.DEFENDER)) {
            return "it has defender";
        }
        return "a restriction or effect prevents it from attacking";
    }
}
