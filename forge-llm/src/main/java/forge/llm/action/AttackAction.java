package forge.llm.action;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;

/** Attack a specific player/planeswalker/battle with one creature. */
public final class AttackAction extends GameAction {
    private final Card attacker;
    private final GameEntity defender;
    private final boolean mustAttack;
    private final java.util.List<GameEntity> owedTo;

    AttackAction(Card attacker, GameEntity defender, boolean mustAttack) {
        this(attacker, defender, mustAttack, java.util.List.of());
    }

    /**
     * @param owedTo the players or permanents the creature must attack if it can ("attacks you this turn if able"); empty
     *               when any attack meets what the creature must do
     */
    AttackAction(Card attacker, GameEntity defender, boolean mustAttack, java.util.List<GameEntity> owedTo) {
        this.attacker = attacker;
        this.defender = defender;
        this.mustAttack = mustAttack;
        this.owedTo = java.util.List.copyOf(owedTo);
    }

    @Override
    public Type type() {
        return Type.ATTACK;
    }

    public Card attacker() {
        return attacker;
    }

    public GameEntity defender() {
        return defender;
    }

    /** True if an effect makes this creature attack this turn if it can ("attacks each combat if able", goad). */
    public boolean mustAttack() {
        return mustAttack;
    }

    @Override
    public String describe() {
        return "Attack with " + PriorityActionEnumerator.cardLabel(attacker) + " " + attacker.getNetPower() + "/"
                + attacker.getNetToughness() + PriorityActionEnumerator.keywordNote(attacker) + " -> " + defenderLabel(defender)
                + (!mustAttack ? "" : owedTo.isEmpty() ? " [this creature must attack this turn if it can]"
                : meetsRequirement() ? " [this creature must attack " + owed() + " this turn if it can]"
                : " [this is not the attack this creature owes: it must attack " + owed() + " this turn if it can]");
    }

    /** False if the creature must attack someone else than this option's defender. */
    public boolean meetsRequirement() {
        return !mustAttack || owedTo.isEmpty() || owedTo.contains(defender);
    }

    /** Whom the creature must attack, in words; empty if anyone will do. */
    public String owed() {
        return String.join(" or ", owedTo.stream().map(AttackAction::defenderLabel).toList());
    }

    @Override
    public String key() {
        return "atk|" + attacker.getId() + "|" + defender.getId();
    }

    static String defenderLabel(GameEntity defender) {
        if (defender instanceof Player p) {
            return "player " + p.getName();
        }
        if (defender instanceof Card c) {
            return PriorityActionEnumerator.cardLabel(c) + " controlled by " + c.getController().getName();
        }
        return defender.toString();
    }
}
