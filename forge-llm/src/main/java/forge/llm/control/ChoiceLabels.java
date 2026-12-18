package forge.llm.control;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.llm.action.ChoiceOption;
import forge.llm.action.GameAction;
import forge.llm.action.PriorityActionEnumerator;

/**
 * How the options of a choice are written in the prompt. A card is named with its cost, type and text, because
 * the cards of a choice (a library search, a revealed hand) are often nowhere else in the prompt.
 */
public final class ChoiceLabels {
    private static final int MAX_TEXT = 220;

    private ChoiceLabels() {
    }

    /**
     * A card option. {@code seen} says the chooser is being shown the card for this choice (a search, a reveal), so
     * its face is written even where the card would otherwise be hidden from them.
     */
    public static ChoiceOption<Card> card(Player me, Card c, boolean seen) {
        return new ChoiceOption<>(c, cardText(me, c, seen), "c" + c.getId(), PriorityActionEnumerator.targetKind(me, c));
    }

    public static <T extends GameEntity> ChoiceOption<T> entity(Player me, T e, boolean seen) {
        if (e instanceof Card c) {
            return new ChoiceOption<>(e, cardText(me, c, seen), "c" + c.getId(), PriorityActionEnumerator.targetKind(me, c));
        }
        return new ChoiceOption<>(e, PriorityActionEnumerator.targetLabel(me, e), PriorityActionEnumerator.targetKey(e),
                PriorityActionEnumerator.targetKind(me, e));
    }

    public static String cardText(Player me, Card c, boolean seen) {
        if (!seen && !c.getView().canBeShownTo(me.getView())) {
            return "a hidden card (#" + c.getId() + ")" + where(me, c);
        }
        final StringBuilder sb = new StringBuilder(PriorityActionEnumerator.cardLabel(c));
        if (c.getManaCost() != null && !c.getManaCost().isNoCost()) {
            sb.append(' ').append(c.getManaCost());
        }
        sb.append(", ").append(c.getType());
        if (c.isCreature()) {
            sb.append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
        }
        if (c.isTapped()) {
            sb.append(", tapped");
        }
        sb.append(where(me, c));
        final String text = c.getOracleText();
        if (text != null && !text.isBlank()) {
            String t = text.replace("\r", "").replace("\\n", "\n").replace("\n", " / ").trim();
            if (t.length() > MAX_TEXT) {
                t = t.substring(0, MAX_TEXT - 3) + "...";
            }
            sb.append(" | ").append(t);
        }
        return sb.toString();
    }

    private static String where(Player me, Card c) {
        if (c.getZone() == null) {
            return "";
        }
        final ZoneType zone = c.getZone().getZoneType();
        if (zone == ZoneType.Battlefield) {
            return c.getController() == null || c.getController().equals(me) ? "" : ", controlled by " + c.getController().getName();
        }
        final Player owner = c.getZone().getPlayer();
        final String whose = owner == null ? "" : owner.equals(me) ? "your " : owner.getName() + "'s ";
        return ", in " + whose + zone.name().toLowerCase();
    }

    /** A mode of a modal spell or ability, or the text of an ability. */
    public static String mode(SpellAbility mode) {
        final String d = mode.getDescription();
        return d == null || d.isBlank() ? mode.toString() : d.replace('\n', ' ').trim();
    }

    public static <T> ChoiceOption<T> plain(T payload, String label, String key) {
        return new ChoiceOption<>(payload, label, key, GameAction.TargetKind.NONE);
    }
}
