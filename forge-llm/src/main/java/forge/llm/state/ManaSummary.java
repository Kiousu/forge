package forge.llm.state;

import java.util.ArrayList;
import java.util.List;

import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.game.card.Card;
import forge.game.mana.Mana;
import forge.game.mana.ManaPool;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/** One-line description of the mana a player could produce right now. */
public final class ManaSummary {
    private ManaSummary() {
    }

    public static String describe(Player player) {
        final List<String> sources = new ArrayList<>();
        for (Card c : player.getCardsIn(ZoneType.Battlefield)) {
            if (c.isTapped()) {
                continue;
            }
            for (SpellAbility ma : c.getManaAbilities()) {
                final boolean needsTap = ma.getPayCosts() != null && ma.getPayCosts().hasTapCost();
                if (needsTap && c.isCreature() && c.isSick()) {
                    continue;
                }
                sources.add(c.getName() + " (" + String.join("/", c.getProducibleColors()) + ")");
                break;
            }
        }
        final StringBuilder sb = new StringBuilder();
        if (sources.isEmpty()) {
            sb.append("no untapped mana sources");
        } else {
            sb.append(sources.size()).append(" untapped mana source").append(sources.size() == 1 ? "" : "s").append(": ")
                    .append(String.join(", ", sources));
        }
        final String floating = floating(player.getManaPool());
        if (!floating.isEmpty()) {
            sb.append("; floating in your mana pool: ").append(floating)
                    .append(" (it is lost when this step or phase ends if you do not spend it)");
        }
        return sb.toString();
    }

    /** The mana in the pool by color, as "34 x {W}, 2 x {C}"; mana only some spells may spend is marked. Empty for an empty pool. */
    private static String floating(ManaPool pool) {
        final List<String> parts = new ArrayList<>();
        for (byte color : new byte[] {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK, MagicColor.RED, MagicColor.GREEN,
                (byte) ManaAtom.COLORLESS}) {
            int amount = 0;
            boolean restricted = false;
            for (Mana mana : pool) {
                if (mana.getColor() == color) {
                    amount++;
                    restricted |= mana.isRestricted();
                }
            }
            if (amount > 0) {
                parts.add(amount + " x {" + (color == (byte) ManaAtom.COLORLESS ? "C" : MagicColor.toShortString(color)) + "}"
                        + (restricted ? " [only for the spells its source allows]" : ""));
            }
        }
        return String.join(", ", parts);
    }
}
