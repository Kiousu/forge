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
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostPayment;
import forge.game.mana.Mana;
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
 * and colored shards are matched first, most constrained first. A source that needs mana itself (a Signet, a filter
 * land) is counted for what it adds beyond what it costs, its cost as generic mana. Conditional mana and mana that only
 * some spells can spend can make the estimate wrong; a cast that then fails is rolled back by the engine.
 */
public final class ManaPlanner {
    private ManaPlanner() {
    }

    /**
     * Something that adds mana toward a cost: an ability of a source (with the color asked for when it can make
     * several), or mana already in the pool.
     *
     * @param amount  how much mana the ability makes
     * @param costCmc how much mana the ability itself costs to activate (a Signet: 1), counted as generic
     * @param makes   what the ability makes, as printed ("W U"), when it makes a fixed set of mana
     */
    public record ManaOption(Card source, SpellAbility ability, byte color, int amount, int costCmc, String makes, boolean fromPool) {
        /** Not mana at all: 2 life for one Phyrexian mana symbol of the cost. */
        public static final ManaOption LIFE = new ManaOption(null, null, (byte) 0, 1, 0, null, false);
        /** Not a way to pay: the payment is given up, and what was being paid for is not played. */
        public static final ManaOption GIVE_UP = new ManaOption(null, null, (byte) 0, 0, 0, null, false);

        public boolean isLife() {
            return source == null && !fromPool && amount == 1;
        }

        public boolean isGiveUp() {
            return source == null && !fromPool && amount == 0;
        }

        public String describe() {
            if (isGiveUp()) {
                return "Give this payment up: what you were paying for is not played";
            }
            if (isLife()) {
                return "Pay 2 life for one Phyrexian mana symbol of the cost, instead of mana";
            }
            final String mana = symbol(color);
            if (fromPool) {
                return "Spend " + mana + " from your mana pool (" + amount + " there: pays as much of the cost as it can)";
            }
            final String what = makes == null ? "for " + (amount > 1 ? amount + " x " + mana : mana)
                    : "makes " + (amount > symbolsIn(makes) ? amount + " x " + makes : makes); // Grim Monolith: "Produced$ C", amount 3
            final String cost = costCmc > 0 ? " (it costs mana itself: you pay that next)" : "";
            return source.getName() + " (#" + source.getId() + "): " + ability.getDescription().trim() + " - " + what + cost;
        }

        private static int symbolsIn(String printed) {
            return (int) printed.chars().filter(c -> c == '{').count();
        }

        public String key() {
            return isGiveUp() ? "giveup" : isLife() ? "life" : fromPool ? "pool" + color : "m" + source.getId() + "-" + ability.getId() + "-" + color;
        }
    }

    private static String symbol(byte color) {
        return color == (byte) ManaAtom.COLORLESS ? "{C}" : "{" + MagicColor.toShortString(color) + "}";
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
                    if (ma.canPlay() && Rules.allowedByOtherCards(ma, player)
                            && CostPayment.canPayAdditionalCosts(ma.getPayCosts(), ma, false, player)) {
                        out.add(ma);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Ways to put mana toward {@code toPay}: mana in the pool, then each usable ability - once per useful color when
     * it lets you choose the color, once when it makes a fixed set of mana. The source being paid for is left out (a
     * Signet cannot pay for itself).
     */
    public static List<ManaOption> options(Player player, SpellAbility paidFor, ManaCostBeingPaid toPay) {
        return options(player, paidFor, toPay, 0);
    }

    /** How deep "can this source's own cost be paid?" is asked of the sources that would pay it. */
    private static final int OWN_COST_DEPTH = 2;

    private static List<ManaOption> options(Player player, SpellAbility paidFor, ManaCostBeingPaid toPay, int depth) {
        final List<ManaOption> out = new ArrayList<>();
        final ManaPool pool = player.getManaPool();
        for (byte color : COLORS) {
            final int usable = poolMana(pool, color, paidFor);
            if (usable > 0 && toPay.isAnyPartPayableWith(color, pool)) {
                out.add(new ManaOption(null, null, color, usable, 0, null, true));
            }
        }
        final Card payingHost = paidFor != null && paidFor.isManaAbility() ? paidFor.getHostCard() : null;
        for (SpellAbility ma : manaAbilities(player)) {
            if (payingHost != null && ma.getHostCard().equals(payingHost) || isTheSpellItself(ma, paidFor)
                    || tapsTheSourceTheCostTaps(ma, paidFor)) {
                continue;
            }
            final int amount = amountMade(ma, paidFor);
            if (amount <= 0) {
                continue; // "add {U} for each artifact you control" with no artifact: no mana at all
            }
            final int costCmc = ma.getPayCosts().hasManaCost() ? ma.getPayCosts().getTotalMana().getCMC() : 0;
            if (costCmc >= amount) {
                continue; // it adds nothing toward the cost
            }
            if (costCmc > 0 && depth < OWN_COST_DEPTH && !ownCostCanBePaid(player, ma, depth)) {
                continue; // a filter land with no mana of the colors that start it makes nothing
            }
            if (ma.getApi() == ApiType.ManaReflected) {
                // its colors are those of another card (Chrome Mox: the exiled card; Reflecting Pool: your other lands)
                final Set<String> reflected = CardUtil.getReflectableManaColors(ma);
                for (byte color : COLORS) {
                    if (reflected.contains(MagicColor.toLongString(color)) && toPay.isAnyPartPayableWith(color, pool)
                            && (paidFor == null || paidFor.allowsPayingWithShard(ma.getHostCard(), color))) {
                        out.add(new ManaOption(ma.getHostCard(), ma, color, amount, costCmc, null, false));
                    }
                }
                continue;
            }
            final boolean choosesColor = ma.getManaPart() != null && (ma.getManaPart().isAnyMana() || ma.getManaPart().isComboMana());
            final String makes = choosesColor || ma.getManaPart() == null ? null : printed(ma.getManaPart().getOrigProduced());
            for (byte color : COLORS) {
                if (ma.canProduce(MagicColor.toShortString(color)) && toPay.isAnyPartPayableWith(color, pool)
                        && ma.isManaAbilityFor(paidFor, color)) {
                    out.add(new ManaOption(ma.getHostCard(), ma, color, amount, costCmc, makes, false));
                    if (!choosesColor) {
                        break; // a fixed set of mana: one option
                    }
                }
            }
        }
        return out;
    }

    /**
     * How much mana the ability makes toward {@code paidFor}. A source that takes its colors from another card makes
     * its amount when that card gives it a color, and nothing otherwise (a Chrome Mox with no card exiled).
     */
    private static int amountMade(SpellAbility ma, SpellAbility paidFor) {
        if (ma.getApi() != ApiType.ManaReflected) {
            return ma.totalAmountOfManaGenerated(paidFor, true);
        }
        if (CardUtil.getReflectableManaColors(ma).isEmpty()
                || ma.getManaPart() != null && paidFor != null && !ma.getManaPart().meetsManaRestrictions(paidFor)) {
            return 0;
        }
        return ma.hasParam("Amount") ? AbilityUtils.calculateAmount(ma.getHostCard(), ma.getParam("Amount"), ma) : 1;
    }

    /**
     * How much mana of a color in the pool may be spent on {@code paidFor}: mana that only some spells may spend
     * (Mishra's Workshop: artifact spells) is left out for the others.
     */
    private static int poolMana(ManaPool pool, byte color, SpellAbility paidFor) {
        int n = 0;
        for (Mana mana : pool) {
            if (mana.getColor() == color && (paidFor == null || mana.meetsManaRestrictions(paidFor))) {
                n++;
            }
        }
        return n;
    }

    /** "W U" printed as "{W}{U}". */
    private static String printed(String produced) {
        if (produced == null || produced.isBlank()) {
            return null;
        }
        final StringBuilder sb = new StringBuilder();
        for (String part : produced.trim().split("\\s+")) {
            sb.append(part.startsWith("{") ? part : "{" + part + "}");
        }
        return sb.toString();
    }

    /**
     * One way to pay from the options, or null if none was found: colored shards first, most constrained shard and
     * least flexible source first, then generic. Each source is used once.
     */
    public static List<ManaOption> simplePlan(List<ManaOption> options, ManaCostBeingPaid toPay) {
        final List<ManaCostShard> colored = new ArrayList<>();
        int generic = 0;
        for (ManaCostShard s : toPay.getUnpaidShards()) {
            if (s == ManaCostShard.X) {
                continue;
            }
            if (s.isGeneric()) {
                generic += 1;
            } else {
                colored.add(s);
            }
        }
        // a shard payable with fewer colors is placed first
        colored.sort((a, b) -> Integer.compare(Integer.bitCount(a.getColorMask() & 0xff), Integer.bitCount(b.getColorMask() & 0xff)));

        final Map<Card, List<ManaOption>> bySource = new LinkedHashMap<>();
        final Map<Byte, Integer> poolLeft = new LinkedHashMap<>();
        for (ManaOption o : options) {
            if (o.fromPool()) {
                poolLeft.merge(o.color(), o.amount(), Integer::sum);
            } else {
                bySource.computeIfAbsent(o.source(), k -> new ArrayList<>()).add(o);
            }
        }
        final List<ManaOption> plan = new ArrayList<>();
        final Set<Card> used = new HashSet<>();
        int carry = 0;    // mana a source makes beyond the shard it was picked for
        int costDebt = 0; // what the picked sources that cost mana need, paid by sources that do not

        for (ManaCostShard shard : colored) {
            ManaOption pick = null;
            for (Map.Entry<Byte, Integer> e : poolLeft.entrySet()) {
                if (e.getValue() > 0 && shard.canBePaidWithManaOfColor(e.getKey())) {
                    e.setValue(e.getValue() - 1);
                    pick = new ManaOption(null, null, e.getKey(), 1, 0, null, true);
                    break;
                }
            }
            if (pick == null) {
                long flex = Long.MAX_VALUE;
                for (Map.Entry<Card, List<ManaOption>> e : bySource.entrySet()) {
                    if (used.contains(e.getKey())) {
                        continue;
                    }
                    for (ManaOption o : e.getValue()) {
                        // fewer colors first; a source that costs mana only when nothing else pays the shard
                        final long rank = e.getValue().size() + (o.costCmc() > 0 ? 100L : 0L);
                        if (pays(o, shard) && rank < flex) {
                            pick = o;
                            flex = rank;
                        }
                    }
                }
                if (pick != null) {
                    used.add(pick.source());
                    carry += pick.amount() - 1;
                    costDebt += pick.costCmc();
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

        // what is left: the spell's generic mana (part of it covered by extra mana already made) and the costs of the
        // sources that need mana, which only sources that need none can pay
        int needGeneric = Math.max(0, generic - carry);
        int needForCosts = costDebt;
        for (Map.Entry<Byte, Integer> e : poolLeft.entrySet()) {
            while (e.getValue() > 0 && (needForCosts > 0 || needGeneric > 0)) {
                e.setValue(e.getValue() - 1);
                if (needForCosts > 0) {
                    needForCosts--;
                } else {
                    needGeneric--;
                    plan.add(new ManaOption(null, null, e.getKey(), 1, 0, null, true));
                }
            }
        }
        final List<ManaOption> free = new ArrayList<>();
        final List<ManaOption> costly = new ArrayList<>();
        for (Map.Entry<Card, List<ManaOption>> e : bySource.entrySet()) {
            if (!used.contains(e.getKey())) {
                final ManaOption o = e.getValue().get(0);
                (o.costCmc() > 0 ? costly : free).add(o);
            }
        }
        int freeUsed = 0;
        for (ManaOption o : free) {
            if (needForCosts <= 0 && needGeneric <= 0) {
                break;
            }
            used.add(o.source());
            freeUsed++;
            int made = o.amount();
            final int toCosts = Math.min(made, needForCosts);
            needForCosts -= toCosts; // left untapped now, tapped while paying for a source that costs mana
            made -= toCosts;
            needGeneric -= made;
            if (made > 0) {
                plan.add(o);
            }
        }
        // a source that costs mana adds (what it makes - its cost), paid by one of the sources counted above
        for (ManaOption o : costly) {
            if (needGeneric <= 0 || needForCosts > 0 || freeUsed < o.costCmc()) {
                break;
            }
            used.add(o.source());
            plan.add(o);
            needGeneric -= o.amount() - o.costCmc();
        }
        if (needGeneric > 0 || needForCosts > 0) {
            return null;
        }
        return plan;
    }

    /** Whether the option's mana can pay the shard: for a fixed set of mana (a Signet), any color in that set. */
    private static boolean pays(ManaOption o, ManaCostShard shard) {
        if (shard.canBePaidWithManaOfColor(o.color())) {
            return true;
        }
        if (o.ability() == null || o.makes() == null) {
            return false;
        }
        for (byte color : COLORS) {
            if (o.ability().canProduce(MagicColor.toShortString(color)) && shard.canBePaidWithManaOfColor(color)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if the mana ability belongs to the very card that is being cast: a card in hand cannot pay for itself with
     * "exile this card from your hand: add {G}".
     */
    private static boolean isTheSpellItself(SpellAbility ma, SpellAbility paidFor) {
        return paidFor != null && paidFor.isSpell() && ma.getHostCard().equals(paidFor.getHostCard());
    }

    /**
     * Whether the mana a source costs itself can be made from the pool and the player's other sources: Fetid Heath
     * needs {W/B}, which Mountains cannot give.
     */
    private static boolean ownCostCanBePaid(Player player, SpellAbility ma, int depth) {
        final ManaCostBeingPaid own = new ManaCostBeingPaid(ma.getPayCosts().getTotalMana());
        return own.isPaid() || simplePlan(options(player, ma, own, depth + 1), own) != null;
    }

    /**
     * True if the mana ability taps the card whose ability is being paid for, when that ability's own cost taps the
     * card too: Cephalid Coliseum cannot make the {U} of its "{U}, {T}, sacrifice" itself.
     */
    private static boolean tapsTheSourceTheCostTaps(SpellAbility ma, SpellAbility paidFor) {
        return paidFor != null && !paidFor.isSpell() && paidFor.getPayCosts() != null && paidFor.getPayCosts().hasTapCost()
                && ma.getPayCosts() != null && ma.getPayCosts().hasTapCost() && ma.getHostCard().equals(paidFor.getHostCard());
    }

    /** The mana cost of an ability as it would be paid now (cost changes applied, X counted as {@code x}). */
    public static ManaCostBeingPaid costOf(SpellAbility sa, Player player, int x) {
        Cost costs = sa.getPayCosts();
        if (sa.getActivatingPlayer() != null) {
            // the engine notes where a spell is cast from when the cast starts, and reads commander tax from that note:
            // a spell that is only being weighed gets the note for the length of the estimate
            final Card host = sa.getHostCard();
            final boolean noteZone = sa.isSpell() && host != null && host.getCastFrom() == null && host.getZone() != null;
            if (noteZone) {
                host.setCastFrom(host.getZone());
            }
            try {
                costs = CostAdjustment.adjust(costs, sa, false); // what other cards add ("noncreature spells cost {1} more")
            } catch (RuntimeException e) {
                // judged by the cost without them
            } finally {
                if (noteZone) {
                    host.setCastFrom(null);
                }
            }
        }
        final ManaCostBeingPaid cost = new ManaCostBeingPaid(costs.getTotalMana());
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

    /**
     * The X of a cost that the ability itself fixes ("X is the number of times you have taken this action this turn"),
     * as it stands now; -1 if the cost has no X or the player chooses it.
     */
    public static int fixedX(SpellAbility sa) {
        if (sa.getPayCosts() == null || !sa.costHasManaX() || sa.isAnnouncing("X")) {
            return -1;
        }
        final String x = sa.getSVar("X");
        if (x == null || x.isBlank() || x.contains("xPaid")) {
            return -1;
        }
        try {
            return forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), "X", sa);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Whether the player looks able to pay the ability's mana cost now (an X the player chooses counted as 0). */
    public static boolean canPay(SpellAbility sa, Player player) {
        final ManaCostBeingPaid cost = costOf(sa, player, Math.max(0, fixedX(sa)));
        if (cost.isPaid()) {
            return true;
        }
        return simplePlan(options(player, sa, cost), cost) != null;
    }

    /** The most X the player looks able to pay now for the ability, from its usable sources and pool. */
    public static int maxX(SpellAbility sa, Player player) {
        final ManaCostBeingPaid base = costOf(sa, player, 0);
        final int total = manaAvailable(sa, player);
        int perX = 1;
        for (ManaCostShard s : base.getUnpaidShards()) {
            if (s == ManaCostShard.X) {
                perX++;
            }
        }
        perX = Math.max(1, perX - 1);
        return Math.max(0, (total - base.getConvertedManaCost()) / perX);
    }

    /** The mana the player would have left after paying for the ability as it stands (never below 0). */
    public static int manaLeftAfter(SpellAbility sa, Player player) {
        return Math.max(0, manaAvailable(sa, player) - costOf(sa, player, 0).getConvertedManaCost());
    }

    /** All the mana the player can make now for the ability: the pool, and each usable source once. */
    private static int manaAvailable(SpellAbility sa, Player player) {
        int total = 0;
        for (byte color : COLORS) {
            total += poolMana(player.getManaPool(), color, sa);
        }
        // a source is used once, whichever of its mana abilities is taken: count the best one of each card
        final Map<Card, Integer> bestOfSource = new LinkedHashMap<>();
        for (SpellAbility ma : manaAbilities(player)) {
            if (isTheSpellItself(ma, sa) || tapsTheSourceTheCostTaps(ma, sa)) {
                continue;
            }
            final int costCmc = ma.getPayCosts().hasManaCost() ? ma.getPayCosts().getTotalMana().getCMC() : 0;
            bestOfSource.merge(ma.getHostCard(), Math.max(0, amountMade(ma, sa) - costCmc), Math::max);
        }
        for (int mana : bestOfSource.values()) {
            total += mana;
        }
        return total;
    }

}
