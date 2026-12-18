package forge.llm.bridge;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostPayment;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Mana for an LLM seat, worked out from the rules alone (no part of Forge's AI): which mana abilities could help pay
 * a cost, whether a cost looks payable, how much mana is available for X, and one simple way to pay that is used as
 * a hint for the model and as the fixed default when the model gives no answer.
 *
 * <p>The payability check is an estimate: each source is counted as making its mana in one color it can produce,
 * and colored shards are matched first, most constrained first. Conditional mana, mana that only some spells can
 * spend and sources that need mana themselves can make it wrong; a cast that then fails is rolled back by the engine.
 */
public final class ManaPlanner {
    private ManaPlanner() {
    }

    /** Something that adds mana toward a cost: an ability of a source with one chosen color, or mana already in the pool. */
    public record ManaOption(Card source, SpellAbility ability, byte color, int amount, boolean fromPool) {
        public String describe() {
            final String mana = color == (byte) ManaAtom.COLORLESS ? "{C}" : "{" + MagicColor.toShortString(color) + "}";
            final String what = amount > 1 ? amount + " x " + mana : mana;
            if (fromPool) {
                return "Spend " + mana + " from your mana pool";
            }
            return source.getName() + " (#" + source.getId() + "): " + ability.getDescription().trim() + " - for " + what;
        }

        public String key() {
            return fromPool ? "pool" + color : "m" + source.getId() + "-" + ability.getId() + "-" + color;
        }
    }

    private static final byte[] COLORS = {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK, MagicColor.RED,
            MagicColor.GREEN, (byte) ManaAtom.COLORLESS};

    /** The player's untapped-or-usable mana abilities right now, on the battlefield and in hand (Spirit Guides). */
    public static List<SpellAbility> manaAbilities(Player player) {
        final List<SpellAbility> out = new ArrayList<>();
        for (ZoneType zone : List.of(ZoneType.Battlefield, ZoneType.Hand)) {
            for (Card c : player.getCardsIn(zone)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(player);
                    if (ma.canPlay() && CostPayment.canPayAdditionalCosts(ma.getPayCosts(), ma, false, player)) {
                        out.add(ma);
                    }
                }
            }
        }
        return out;
    }

    /** Ways to put mana toward {@code toPay}: mana in the pool, then each usable ability once per useful color. */
    public static List<ManaOption> options(Player player, SpellAbility paidFor, ManaCostBeingPaid toPay) {
        final List<ManaOption> out = new ArrayList<>();
        final ManaPool pool = player.getManaPool();
        for (byte color : COLORS) {
            if (pool.getAmountOfColor(color) > 0 && toPay.isAnyPartPayableWith(color, pool)) {
                out.add(new ManaOption(null, null, color, pool.getAmountOfColor(color), true));
            }
        }
        for (SpellAbility ma : manaAbilities(player)) {
            if (ma.getPayCosts().hasManaCost()) {
                continue; // filters and signets would have to be paid for first; left out to keep the question simple
            }
            final int amount = Math.max(1, ma.totalAmountOfManaGenerated(paidFor, true));
            for (byte color : COLORS) {
                if (ma.canProduce(MagicColor.toShortString(color)) && toPay.isAnyPartPayableWith(color, pool)
                        && ma.isManaAbilityFor(paidFor, color)) {
                    out.add(new ManaOption(ma.getHostCard(), ma, color, amount, false));
                }
            }
        }
        return out;
    }

    /**
     * One way to pay from the options, or null if none was found: colored shards first, most constrained shard and
     * least flexible source first, then generic. Each source is used once.
     */
    public static List<ManaOption> simplePlan(List<ManaOption> options, ManaCostBeingPaid toPay) {
        final List<ManaCostShard> shards = new ArrayList<>(toPay.getUnpaidShards());
        shards.removeIf(s -> s == ManaCostShard.X);
        final List<ManaCostShard> colored = new ArrayList<>();
        int generic = 0;
        for (ManaCostShard s : shards) {
            if (s.isGeneric()) {
                generic += 1;
            } else {
                colored.add(s);
            }
        }
        // a shard payable with fewer colors is placed first
        colored.sort((a, b) -> Integer.compare(Integer.bitCount(a.getColorMask() & 0xff), Integer.bitCount(b.getColorMask() & 0xff)));

        final Map<Card, List<ManaOption>> bySource = new LinkedHashMap<>();
        final List<ManaOption> pool = new ArrayList<>();
        for (ManaOption o : options) {
            if (o.fromPool()) {
                pool.add(o);
            } else {
                bySource.computeIfAbsent(o.source(), k -> new ArrayList<>()).add(o);
            }
        }
        final List<ManaOption> plan = new ArrayList<>();
        final Set<Card> used = new HashSet<>();
        final Map<Byte, Integer> poolLeft = new LinkedHashMap<>();
        for (ManaOption p : pool) {
            poolLeft.put(p.color(), p.amount());
        }
        int carry = 0; // mana left over from a source that makes more than one
        for (ManaCostShard shard : colored) {
            if (carry > 0 && shard.isOr2Generic()) {
                carry--;
                continue;
            }
            ManaOption pick = null;
            for (Map.Entry<Byte, Integer> e : poolLeft.entrySet()) {
                if (e.getValue() > 0 && shard.canBePaidWithManaOfColor(e.getKey())) {
                    e.setValue(e.getValue() - 1);
                    pick = new ManaOption(null, null, e.getKey(), 1, true);
                    break;
                }
            }
            if (pick == null) {
                int flex = Integer.MAX_VALUE;
                for (Map.Entry<Card, List<ManaOption>> e : bySource.entrySet()) {
                    if (used.contains(e.getKey())) {
                        continue;
                    }
                    for (ManaOption o : e.getValue()) {
                        if (shard.canBePaidWithManaOfColor(o.color()) && e.getValue().size() < flex) {
                            pick = o;
                            flex = e.getValue().size();
                        }
                    }
                }
                if (pick != null) {
                    used.add(pick.source());
                    carry += pick.amount() - 1;
                }
            }
            if (pick == null) {
                if (shard.isPhyrexian()) {
                    continue; // paid with life
                }
                return null;
            }
            plan.add(pick);
        }
        generic -= carry;
        for (Map.Entry<Byte, Integer> e : poolLeft.entrySet()) {
            while (generic > 0 && e.getValue() > 0) {
                e.setValue(e.getValue() - 1);
                generic--;
                plan.add(new ManaOption(null, null, e.getKey(), 1, true));
            }
        }
        for (Map.Entry<Card, List<ManaOption>> e : bySource.entrySet()) {
            if (generic <= 0) {
                break;
            }
            if (used.add(e.getKey())) {
                final ManaOption o = e.getValue().get(0);
                plan.add(o);
                generic -= o.amount();
            }
        }
        return generic > 0 ? null : plan;
    }

    /** The mana cost of an ability as it would be paid now (cost changes applied, X counted as {@code x}). */
    public static ManaCostBeingPaid costOf(SpellAbility sa, Player player, int x) {
        final ManaCostBeingPaid cost = new ManaCostBeingPaid(sa.getPayCosts().getTotalMana());
        if (sa.getPayCosts().hasXInAnyCostPart() && x > 0) {
            cost.setXManaCostPaid(x, sa.getXColor());
        }
        try {
            CostAdjustment.adjust(cost, sa, player, null, true, false);
        } catch (RuntimeException e) {
            // some cost changes need a cast in progress; judge by the printed cost
        }
        return cost;
    }

    /** Whether the player looks able to pay the ability's mana cost now (X counted as 0). */
    public static boolean canPay(SpellAbility sa, Player player) {
        final ManaCostBeingPaid cost = costOf(sa, player, 0);
        if (cost.isPaid()) {
            return true;
        }
        return simplePlan(options(player, sa, cost), cost) != null;
    }

    /** The most X the player looks able to pay now for the ability, from its usable sources and pool. */
    public static int maxX(SpellAbility sa, Player player) {
        final ManaCostBeingPaid base = costOf(sa, player, 0);
        int total = player.getManaPool().totalMana();
        for (SpellAbility ma : manaAbilities(player)) {
            if (!ma.getPayCosts().hasManaCost()) {
                total += Math.max(1, ma.totalAmountOfManaGenerated(sa, true));
            }
        }
        int perX = 1;
        for (ManaCostShard s : base.getUnpaidShards()) {
            if (s == ManaCostShard.X) {
                perX++;
            }
        }
        perX = Math.max(1, perX - 1);
        return Math.max(0, (total - base.getConvertedManaCost()) / perX);
    }

}
