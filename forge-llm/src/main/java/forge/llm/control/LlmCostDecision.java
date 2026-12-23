package forge.llm.control;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import forge.card.CardType;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntityCounterTable;
import forge.game.ability.AbilityUtils;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.cost.CostAddMana;
import forge.game.cost.CostBehold;
import forge.game.cost.CostBeholdExile;
import forge.game.cost.CostBlight;
import forge.game.cost.CostChooseColor;
import forge.game.cost.CostChooseCreatureType;
import forge.game.cost.CostCollectEvidence;
import forge.game.cost.CostDamage;
import forge.game.cost.CostDecisionMakerBase;
import forge.game.cost.CostDiscard;
import forge.game.cost.CostDraw;
import forge.game.cost.CostEnlist;
import forge.game.cost.CostExert;
import forge.game.cost.CostExile;
import forge.game.cost.CostExileFromStack;
import forge.game.cost.CostExiledMoveToGrave;
import forge.game.cost.CostFlipCoin;
import forge.game.cost.CostForage;
import forge.game.cost.CostGainControl;
import forge.game.cost.CostGainLife;
import forge.game.cost.CostMill;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayEnergy;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostPayShards;
import forge.game.cost.CostPromiseGift;
import forge.game.cost.CostPutCardToLib;
import forge.game.cost.CostPutCounter;
import forge.game.cost.CostPutCounterYou;
import forge.game.cost.CostRemoveAnyCounter;
import forge.game.cost.CostRemoveCounter;
import forge.game.cost.CostRemoveStoredRoll;
import forge.game.cost.CostReturn;
import forge.game.cost.CostReveal;
import forge.game.cost.CostRevealChosen;
import forge.game.cost.CostRollDice;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.cost.CostTapType;
import forge.game.cost.CostUnattach;
import forge.game.cost.CostUntap;
import forge.game.cost.CostUntapType;
import forge.game.cost.PaymentDecision;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.llm.action.ChoiceOption;
import forge.llm.action.PriorityActionEnumerator;
import forge.util.Aggregates;
import forge.util.Expressions;
import forge.util.TextUtil;

/**
 * Pays the non-mana costs of an LLM-controlled player's spells and abilities, and the costs it is offered by effects
 * ("unless you pay..."). Adapted from {@code forge.player.HumanCostDecision}: the rules are the same (which cards,
 * counters and players are valid, the amounts, the {@link PaymentDecision} built), but every choice the human would
 * make in the GUI is put to the model through the {@link Asker}. Forge's built-in AI is never consulted.
 *
 * <p>Where the human could cancel, the model may decline (pick nothing, or answer no), which leaves the cost unpaid.
 * When the model gives no answer, a fixed default is used: not paying where the human could cancel, otherwise the
 * first valid options or the minimum.
 */
public class LlmCostDecision extends CostDecisionMakerBase {
    private final Asker asker;
    private final String orString;
    private boolean mandatory;

    public LlmCostDecision(Asker asker, Player p, SpellAbility sa, boolean effect, String orString) {
        super(p, effect, sa, sa.getHostCard());
        this.asker = asker;
        this.mandatory = sa.getPayCosts().isMandatory();
        this.orString = orString;
    }

    // asking

    private String about() {
        return asker.about(ability);
    }

    /** What happens if the cost is not paid, as the engine words it (" (or: ...)"); empty if nothing is said. */
    private String or() {
        return orString == null ? "" : orString;
    }

    private String declineHint() {
        return isEffect() ? " Or pick nothing to not pay this cost" + or() + "."
                : " Or pick nothing to not pay, and the spell or ability is not played.";
    }

    private static String plural(int n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    private static String name(Card c) {
        return PriorityActionEnumerator.cardLabel(c);
    }

    private static String zoneName(ZoneType z) {
        return z.name().toLowerCase();
    }

    /**
     * A yes-or-no question about paying (the human's confirmPayment). Without an answer from the model the cost is
     * paid only if it is mandatory.
     */
    private boolean confirm(String subject, String question) {
        if (!isEffect() && asker.committedTo(ability)) {
            return true;
        }
        final String no = isEffect() ? "Don't pay" + or() : "Don't pay (the spell or ability is not played)";
        final Boolean yes = asker.ask(subject, () -> asker.yesNo(subject + about(),
                question + " This pays a cost" + about() + ".", "Pay", no), () -> mandatory);
        return yes != null && yes;
    }

    private List<Card> chooseCards(String subject, String question, Collection<Card> valid, int min, int max,
                                   boolean cancel) {
        return chooseCards(subject, question, valid, min, max, cancel, null, null);
    }

    private List<Card> chooseCards(String subject, String question, Collection<Card> valid, int min, int max,
                                   boolean cancel, Function<List<Card>, String> check, Supplier<List<Card>> fallback) {
        return choose(subject, question, asker.cardOptions(valid, false), min, max, cancel, check, fallback);
    }

    /**
     * Has the model pick {@code min} to {@code max} options (both cut to the number of options, as the human's list
     * input does). With {@code cancel} the model may pick nothing to decline, as the human could cancel.
     *
     * @param check an extra rule on the picks (null if none): null if they are acceptable, else the problem
     * @param fallback the pick when the model gives no answer and declining is not allowed (null: the first options)
     * @return the picks, or null if the cost is not paid
     */
    private <T> List<T> choose(String subject, String question, List<ChoiceOption<T>> options, int min, int max,
                               boolean cancel, Function<List<T>, String> check, Supplier<List<T>> fallback) {
        // the model chose to play this ability, so its own costs are paid, not declined; costs of effects may be
        final boolean mayDecline = cancel && (isEffect() || !asker.committedTo(ability));
        final int hi = Math.min(max, options.size());
        final int lo = Math.min(min, hi);
        if (options.isEmpty()) {
            return cancel ? null : new ArrayList<>();
        }
        if (!mayDecline && check == null && lo == options.size()) {
            return payloads(options, lo); // no choice left
        }
        final Optional<List<T>> answer = asker.ask(subject, () -> {
            final List<T> picked = asker.pick(subject + about(), question + (mayDecline ? declineHint() : ""), options,
                    mayDecline ? 0 : lo, hi, list -> {
                        if (mayDecline && list.isEmpty()) {
                            return null;
                        }
                        if (list.size() < lo) {
                            return "Pick at least " + lo + (mayDecline ? ", or nothing to not pay." : ".");
                        }
                        return check == null ? null : check.apply(list);
                    });
            if (picked == null) {
                return null;
            }
            return mayDecline && picked.isEmpty() ? Optional.<List<T>>empty() : Optional.of(picked);
        }, () -> {
            if (mayDecline) {
                return Optional.<List<T>>empty();
            }
            return Optional.ofNullable(fallback != null ? fallback.get() : payloads(options, lo));
        });
        return answer == null ? null : answer.orElse(null);
    }

    private static <T> List<T> payloads(List<ChoiceOption<T>> options, int n) {
        final List<T> out = new ArrayList<>();
        for (int i = 0; i < n && i < options.size(); i++) {
            out.add(options.get(i).payload());
        }
        return out;
    }

    /** One valid option, or null: the first if declining is not allowed. */
    private <T> T chooseOne(String subject, String question, List<ChoiceOption<T>> options, boolean cancel) {
        final List<T> picked = choose(subject, question, options, 1, 1, cancel, null, null);
        return picked == null || picked.isEmpty() ? null : picked.get(0);
    }

    private List<ChoiceOption<Player>> playerOptions(Collection<Player> players) {
        final List<ChoiceOption<Player>> options = new ArrayList<>();
        for (Player p : players) {
            options.add(ChoiceLabels.entity(player, p, false));
        }
        return options;
    }

    /** A check that every picked card {@code fits} the first one picked. */
    private static Function<List<Card>, String> fitsFirst(BiPredicate<Card, Card> fits, String rule) {
        return list -> {
            for (int i = 1; i < list.size(); i++) {
                if (!fits.test(list.get(0), list.get(i))) {
                    return rule;
                }
            }
            return null;
        };
    }

    /** The first group of {@code n} cards that all fit one first card, or null if there is none. */
    private static List<Card> firstGroup(Collection<Card> valid, int n, BiPredicate<Card, Card> fits) {
        for (Card first : valid) {
            final List<Card> group = new ArrayList<>();
            group.add(first);
            for (Card c : valid) {
                if (group.size() >= n) {
                    break;
                }
                if (c != first && fits.test(first, c)) {
                    group.add(c);
                }
            }
            if (group.size() >= n) {
                return group;
            }
        }
        return null;
    }

    private static Function<List<Card>, String> differentNames() {
        return list -> {
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    if (list.get(i).sharesNameWith(list.get(j))) {
                        return "The cards must all have different names.";
                    }
                }
            }
            return null;
        };
    }

    // costs

    @Override
    public PaymentDecision visit(final CostAddMana cost) {
        return PaymentDecision.number(cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostChooseColor cost) {
        final int c = cost.getAbilityAmount(ability);
        final List<ChoiceOption<MagicColor.Color>> options = new ArrayList<>();
        for (MagicColor.Color color : ColorSet.WUBRG) {
            options.add(ChoiceLabels.plain(color, color.getName(), "k" + color.getShortName()));
        }
        final List<MagicColor.Color> picked = choose("Color for a cost",
                "Choose " + plural(c, "color") + " to pay a cost" + about() + ".", options, c, c, false, null, null);
        return PaymentDecision.colors(ColorSet.fromEnums(picked == null ? List.of() : picked));
    }

    @Override
    public PaymentDecision visit(final CostChooseCreatureType cost) {
        final List<String> types = new ArrayList<>(CardType.getAllCreatureTypes());
        // the types most common among this player's cards first, as the human's list sorts them
        final Map<String, Integer> inDeck = new HashMap<>();
        for (Card c : player.getAllCards()) {
            if (c.hasKeyword(Keyword.CHANGELING) || c.getType().hasAllCreatureTypes()) {
                continue;
            }
            for (String t : c.getType().getCreatureTypes()) {
                inDeck.merge(t, 1, Integer::sum);
            }
        }
        types.sort((a, b) -> inDeck.getOrDefault(b, 0) - inDeck.getOrDefault(a, 0));
        final List<ChoiceOption<String>> options = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            options.add(ChoiceLabels.plain(types.get(i), types.get(i), "t" + i));
        }
        final String choice = chooseOne("Creature type for a cost",
                "Choose a creature type to pay a cost" + about() + ".", options, true);
        return choice == null ? null : PaymentDecision.type(choice);
    }

    @Override
    public PaymentDecision visit(final CostCollectEvidence cost) {
        final CardCollection list = CardLists.filter(player.getCardsIn(ZoneType.Graveyard), CardPredicates.canExiledBy(ability, isEffect()));
        final int total = AbilityUtils.calculateAmount(source, cost.getAmount(), ability);
        if (total <= 0) {
            return PaymentDecision.card(new CardCollection());
        }
        final List<Card> picked = chooseCards("Collect evidence",
                "Collect evidence " + total + ": choose cards in your graveyard with total mana value " + total
                        + " or more to exile, to pay a cost" + about() + ".", list, 0, list.size(), true,
                l -> CardLists.getTotalCMC(l) < total ? "Their total mana value must be at least " + total + "." : null, null);
        if (picked == null || CardLists.getTotalCMC(picked) < total) {
            return null;
        }
        return PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostDiscard cost) {
        CardCollectionView hand = player.getCardsIn(ZoneType.Hand);
        final String discardType = cost.getType();

        if (cost.payCostFromSource()) {
            return hand.contains(source) ? PaymentDecision.card(source) : null;
        }

        if (discardType.equals("Hand")) {
            if (!mandatory && !confirm("Discard your hand", "Discard your hand (" + plural(hand.size(), "card") + ")?")) {
                return null;
            }
            // the human orders the cards going to the graveyard; here they go in hand order
            return PaymentDecision.card(hand);
        }

        if (discardType.equals("LastDrawn")) {
            final Card lastDrawn = player.getLastDrawnCard();
            return hand.contains(lastDrawn) ? PaymentDecision.card(lastDrawn) : null;
        }

        int c = cost.getAbilityAmount(ability);

        if (discardType.equals("Random")) {
            return PaymentDecision.card(new CardCollection(Aggregates.random(hand, c)));
        }
        if (discardType.contains("+WithDifferentNames")) {
            final List<Card> picked = chooseCards("Discard for a cost",
                    "Choose " + plural(c, "card") + " with different names to discard, to pay a cost" + about() + ".",
                    hand, c, c, true, differentNames(), null);
            return picked == null ? null : PaymentDecision.card(picked);
        }
        if (discardType.contains("+WithSameName")) {
            final String type = TextUtil.fastReplace(discardType, "+WithSameName", "");
            hand = CardLists.getValidCards(hand, type.split(";"), player, source, ability);
            final CardCollectionView landList2 = hand;
            hand = CardLists.filter(hand, c1 -> {
                for (final Card card : landList2) {
                    if (!card.equals(c1) && card.getName().equals(c1.getName())) {
                        return true;
                    }
                }
                return false;
            });
            if (c == 0) {
                return PaymentDecision.card(new CardCollection());
            }
            final List<Card> picked = chooseCards("Discard for a cost",
                    "Choose " + plural(c, "card") + " with the same name to discard, to pay a cost" + about() + ".",
                    hand, c, c, true, fitsFirst((a, b) -> a.getName().equals(b.getName()),
                            "The cards must all have the same name."), null);
            return picked == null ? null : PaymentDecision.card(picked);
        }

        hand = CardLists.getValidCards(hand, discardType.split(";"), player, source, ability);
        if (hand.size() < 1) { // if we somehow have no valids (e.g. picked bad Specialize color), cancel payment
            return null;
        }
        final List<Card> picked = chooseCards("Discard for a cost",
                "Choose " + plural(c, "card") + " (" + cost.getDescriptiveType() + ") to discard, to pay a cost" + about() + ".",
                hand, c, c, !mandatory);
        if (picked == null || picked.size() != c) {
            return null;
        }
        return PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostDamage cost) {
        final int c = cost.getAbilityAmount(ability);
        if (confirm("Take damage", "Let " + name(source) + " deal " + c + " damage to you?")) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostDraw cost) {
        if (!cost.canPay(ability, player, isEffect())) {
            return null;
        }
        final int c = cost.getAbilityAmount(ability);
        final List<Player> res = cost.getPotentialPlayers(player, ability);

        final String question;
        if (!or().isEmpty()) {
            question = (res.contains(player) ? "Draw " + plural(c, "card") : "Let that player draw " + plural(c, "card"))
                    + "?" + or();
        } else {
            question = "Draw " + plural(c, "card") + "?";
        }
        if (!confirm("Draw", question)) {
            return null;
        }
        final PaymentDecision decision = PaymentDecision.players(res);
        decision.c = c;
        return decision;
    }

    @Override
    public PaymentDecision visit(final CostExile cost) {
        String type = cost.getType();
        Card onlyPayable = null;
        if (cost.payCostFromSource()) {
            onlyPayable = source;
        }
        if (type.equals("OriginalHost")) {
            onlyPayable = ability.getOriginalHost();
        }

        if (onlyPayable != null) {
            if (onlyPayable.canExiledBy(ability, isEffect()) && onlyPayable.getZone() == player.getZone(cost.from.get(0))
                    && confirm("Exile", "Exile " + name(onlyPayable) + "?")) {
                return PaymentDecision.card(onlyPayable);
            }
            return null;
        }

        boolean fromTopGrave = false;
        if (type.contains("FromTopGrave")) {
            type = TextUtil.fastReplace(type, "FromTopGrave", "");
            fromTopGrave = true;
        }
        boolean totalCMCgreater = false;
        String totalM = null;
        if (type.contains("+withTotalCMCEQ")) {
            totalM = type.split("withTotalCMCEQ")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalCMCEQ", totalM), "");
        }
        if (type.contains("+withTotalCMCGE")) {
            totalCMCgreater = true;
            totalM = type.split("withTotalCMCGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalCMCGE", totalM), "");
        }
        String totalManaSymbolsColor = null;
        String totalManaSymbolsCmp = null;
        if (type.contains("+withTotalManaSymbols_")) {
            String[] details = type.split("withTotalManaSymbols_")[1].split("_");
            totalManaSymbolsColor = details[0];
            totalManaSymbolsCmp = details[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalManaSymbols_", totalManaSymbolsColor, "_", totalManaSymbolsCmp), "");
        }
        boolean sharedType = false;
        if (type.contains("+withSharedCardType")) {
            sharedType = true;
            type = TextUtil.fastReplace(type, "+withSharedCardType", "");
        }
        int nTypes = -1;
        if (type.contains("+withTypesGE")) {
            String num = type.split("withTypesGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTypesGE", num), "");
            nTypes = Integer.parseInt(num);
        }

        final Game game = player.getGame();
        CardCollection list;
        if (cost.zoneRestriction != 1) {
            list = new CardCollection(game.getCardsIn(cost.from));
        } else {
            list = new CardCollection(player.getCardsIn(cost.from));
        }
        final String fromName = zoneName(cost.from.get(0));

        if (type.equals("All")) {
            if (confirm("Exile", "Exile all " + plural(list.size(), "card") + " from your " + fromName + "?")) {
                return PaymentDecision.card(list);
            }
            return null;
        }
        list = CardLists.getValidCards(list, type.split(";"), player, source, ability);
        list = CardLists.filter(list, CardPredicates.canExiledBy(ability, isEffect()));

        if (totalM != null) {
            final int needed = Integer.parseInt(cost.getAmount().split("\\+")[0]);
            final int total = AbilityUtils.calculateAmount(source, totalM, ability);
            final boolean atLeast = totalCMCgreater;
            final String rule = "Their total mana value must be " + (atLeast ? "at least " : "exactly ") + total + ".";
            final List<Card> picked = chooseCards("Exile for a cost",
                    "Choose at least " + plural(needed, "card") + " to exile with total mana value " + (atLeast ? total + " or more" : "exactly " + total)
                            + ", to pay a cost" + about() + ".", list, needed, list.size(), true,
                    l -> {
                        final int sum = CardLists.getTotalCMC(l);
                        return (atLeast ? sum < total : sum != total) ? rule : null;
                    }, null);
            if (picked == null) {
                return null;
            }
            final int sum = CardLists.getTotalCMC(picked);
            if ((sum != total && !totalCMCgreater) || (sum < total && totalCMCgreater)) {
                return null;
            }
            return PaymentDecision.card(picked);
        }

        if (totalManaSymbolsColor != null) {
            final int needed = Integer.parseInt(cost.getAmount().split("\\+")[0]);
            final byte color = MagicColor.fromName(totalManaSymbolsColor);
            final String cmp = totalManaSymbolsCmp;
            final int right = AbilityUtils.calculateAmount(source, cmp.substring(2), ability);
            final String rule = "Their mana costs must have " + cmp.substring(0, 2) + " " + right + " " + totalManaSymbolsColor
                    + " mana symbols in total (" + cmp.substring(0, 2) + " is " + comparison(cmp.substring(0, 2)) + ").";
            final List<Card> picked = chooseCards("Exile for a cost",
                    "Choose at least " + plural(needed, "card") + " to exile, to pay a cost" + about() + ". " + rule,
                    list, needed, list.size(), true,
                    l -> Expressions.compare(CardLists.getTotalChroma(l, color), cmp, right) ? null : rule, null);
            if (picked == null || !Expressions.compare(CardLists.getTotalChroma(picked, color), cmp, right)) {
                return null;
            }
            return PaymentDecision.card(picked);
        }

        if (nTypes > -1) {
            final int types = nTypes;
            final String rule = "Together they must have at least " + plural(types, "card type") + ".";
            final List<Card> picked = chooseCards("Exile for a cost",
                    "Choose cards to exile, to pay a cost" + about() + ". " + rule, list, 1, list.size(), true,
                    l -> AbilityUtils.countCardTypesFromList(l, false) >= types ? null : rule, null);
            if (picked == null || !Expressions.compare(AbilityUtils.countCardTypesFromList(picked, false), "GE", types)) {
                return null;
            }
            return PaymentDecision.card(picked);
        }

        final int c = cost.getAbilityAmount(ability);

        if (list.size() < c) {
            return null;
        }

        if (c == 0) { //in case choice was already made to pay 0 cards
            return PaymentDecision.number(c);
        }

        if (cost.from.size() == 1) {
            final ZoneType fromZone = cost.from.get(0);
            if (fromZone == ZoneType.Battlefield || fromZone == ZoneType.Hand) {
                final List<Card> picked = chooseCards("Exile for a cost",
                        "Choose " + plural(c, "card") + " from your " + zoneName(fromZone) + " to exile, to pay a cost" + about() + ".",
                        list, c, c, !mandatory);
                return picked == null ? null : PaymentDecision.card(picked);
            }

            if (fromZone == ZoneType.Library) {
                return exileFromTop(c);
            }
        }
        if (fromTopGrave) {
            return exileFromTopGraveType(c, list);
        }
        if (cost.zoneRestriction != 0) {
            return exileFromMiscZone(cost, c, list, sharedType);
        }

        final List<Player> payableZone = new ArrayList<>();
        for (final Player p : game.getPlayers()) {
            final CardCollection enoughType = CardLists.filter(list, CardPredicates.isOwner(p));
            if (enoughType.size() < c) {
                list.removeAll(enoughType);
            } else {
                payableZone.add(p);
            }
        }
        return exileFromSame(cost, list, c, payableZone);
    }

    private static String comparison(String op) {
        switch (op) {
            case "LT": return "less than";
            case "LE": return "at most";
            case "EQ": return "exactly";
            case "NE": return "not";
            case "GE": return "at least";
            case "GT": return "more than";
            default: return op;
        }
    }

    private PaymentDecision exileFromSame(final CostExile cost, final CardCollectionView list, final int nNeeded, final List<Player> payableZone) {
        if (nNeeded == 0) {
            return PaymentDecision.number(0);
        }
        if (payableZone.isEmpty()) {
            return null;
        }
        final String fromName = zoneName(cost.getFrom().get(0));
        // the human picks the zone first, and may cancel there; with one zone to pick, declining moves to the cards
        final boolean askWhose = payableZone.size() > 1;
        final Player p = askWhose
                ? chooseOne("Exile for a cost", "Choose whose " + fromName + " to exile " + plural(nNeeded, "card")
                        + " from, to pay a cost" + about() + ".", playerOptions(payableZone), true)
                : payableZone.get(0);
        if (p == null) {
            return null;
        }

        final CardCollection typeList = CardLists.filter(list, CardPredicates.isOwner(p));
        if (typeList.size() < nNeeded) {
            return null;
        }
        final String whose = p.equals(player) ? "your " : p.getName() + "'s ";
        final List<Card> picked = chooseCards("Exile for a cost",
                "Choose " + plural(nNeeded, "card") + " from " + whose + fromName + " to exile, to pay a cost" + about() + ".",
                typeList, nNeeded, nNeeded, !askWhose);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostExileFromStack cost) {
        final Game game = player.getGame();

        final String type = cost.getType();
        final List<SpellAbility> saList = new ArrayList<>();
        final List<String> descList = new ArrayList<>();

        for (final SpellAbilityStackInstance si : game.getStack()) {
            final Card stC = si.getSourceCard();
            final SpellAbility stSA = si.getSpellAbility().getRootAbility();
            if (stC.isValid(cost.getType().split(";"), ability.getActivatingPlayer(), source, ability) && stSA.isSpell()) {
                saList.add(stSA);
                if (stC.isCopiedSpell()) {
                    descList.add(stSA.getStackDescription() + " (Copied Spell)");
                } else {
                    descList.add(stSA.getStackDescription());
                }
            }
        }

        if (type.equals("All")) {
            return PaymentDecision.spellabilities(saList);
        }
        final int c = cost.getAbilityAmount(ability);

        if (saList.size() < c) {
            return null;
        }

        final List<ChoiceOption<SpellAbility>> options = new ArrayList<>();
        for (int i = 0; i < saList.size(); i++) {
            options.add(ChoiceLabels.plain(saList.get(i), descList.get(i), "s" + i));
        }
        final List<SpellAbility> exiled = choose("Exile from the stack for a cost",
                "Choose " + plural(c, "spell") + " on the stack to exile, to pay a cost" + about() + ".",
                options, c, c, true, null, null);
        return exiled == null || exiled.size() < c ? null : PaymentDecision.spellabilities(new ArrayList<>(exiled));
    }

    private PaymentDecision exileFromTop(final int nNeeded) {
        final CardCollectionView list = player.getCardsIn(ZoneType.Library, nNeeded);
        if (!confirm("Exile from library", "Exile the top " + plural(nNeeded, "card") + " of your library?")) {
            return null;
        }
        return PaymentDecision.card(list);
    }

    private PaymentDecision exileFromMiscZone(final CostExile cost, final int nNeeded, final CardCollection typeList, final boolean sharedType) {
        // when it's always a single triggered card getting exiled don't act like it might be different by offering the zone for choice
        if (cost.zoneRestriction == -1 && ability.isTrigger() && nNeeded == 1 && typeList.size() == 1) {
            if (confirm("Exile", "Exile " + name(typeList.getFirst()) + "?")) {
                return PaymentDecision.card(typeList.getFirst());
            }
            return null;
        }

        if (typeList.size() < nNeeded) {
            return null;
        }

        if (!sharedType) {
            final List<Card> chosen = chooseCards("Exile for a cost",
                    "Choose " + plural(nNeeded, "card") + " to exile (" + cost.toString(nNeeded) + "), to pay a cost" + about() + ".",
                    typeList, nNeeded, nNeeded, !mandatory);
            if (chosen == null || chosen.size() < nNeeded) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        final BiPredicate<Card, Card> shares = Card::sharesCardTypeWith;
        final List<Card> chosen = chooseCards("Exile for a cost",
                "Choose " + plural(nNeeded, "card") + " that share a card type to exile (" + cost.toString(nNeeded)
                        + "), to pay a cost" + about() + ".", typeList, nNeeded, nNeeded, !mandatory,
                fitsFirst(shares, "All the cards must share a card type with the first one you pick."),
                () -> firstGroup(typeList, nNeeded, shares));
        if (chosen == null || chosen.size() < nNeeded) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    private PaymentDecision exileFromTopGraveType(final int nNeeded, final CardCollection typeList) {
        Collections.reverse(typeList);
        return PaymentDecision.card(new CardCollection(typeList.subList(0, Math.min(nNeeded, typeList.size()))));
    }

    @Override
    public PaymentDecision visit(final CostExiledMoveToGrave cost) {
        final int c = cost.getAbilityAmount(ability);

        final Player activator = ability.getActivatingPlayer();
        final CardCollection list = CardLists.getValidCards(activator.getGame().getCardsIn(ZoneType.Exile),
                cost.getType().split(";"), activator, source, ability);

        if (list.size() < c) {
            return null;
        }
        // the human may pick fewer (none) for an optional trigger, which leaves the cost unpaid
        final List<Card> picked = chooseCards("Exiled card to graveyard",
                "Choose " + plural(c, "exiled card") + " to put into its owner's graveyard, to pay a cost" + about() + ".",
                list, c, c, ability.isOptionalTrigger());
        if (picked == null || picked.size() < c) {
            return null;
        }
        return PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostExert cost) {
        final String type = cost.getType();

        final CardCollectionView list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"), player, source, ability);

        if (cost.payCostFromSource()) {
            if (source.getController() == ability.getActivatingPlayer() && source.isInPlay()) {
                return confirm("Exert", "Exert " + name(source) + "?") ? PaymentDecision.card(source) : null;
            }
            return null;
        }

        final int c = cost.getAbilityAmount(ability);
        if (0 == c) {
            return PaymentDecision.number(0);
        }
        if (list.size() < c) {
            return null;
        }
        final List<Card> picked = chooseCards("Exert for a cost",
                "Choose " + plural(c, "card") + " (" + cost.getDescriptiveType() + ") to exert, to pay a cost" + about() + ".",
                list, c, c, true);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostEnlist cost) {
        final CardCollectionView list = CostEnlist.getCardsForEnlisting(player);
        if (list.isEmpty()) {
            return null;
        }
        final List<Card> picked = chooseCards("Enlist",
                "Choose a creature to tap for enlist (" + cost.getDescriptiveType() + ")" + about() + ".", list, 1, 1, true);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostFlipCoin cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!confirm("Flip coins", "Flip " + plural(c, "coin") + "?")) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostForage cost) {
        final CardCollection food = CardLists.filter(player.getCardsIn(ZoneType.Battlefield), CardPredicates.isType("Food"), CardPredicates.canBeSacrificedBy(ability, isEffect()));
        final CardCollection exile = CardLists.filter(player.getCardsIn(ZoneType.Graveyard), CardPredicates.canExiledBy(ability, isEffect()));
        if (!food.isEmpty() && confirm("Forage", "Forage by sacrificing a Food"
                + (exile.size() >= 3 ? " (if not, you exile three cards from your graveyard instead)" : "") + "?")) {
            final List<Card> picked = chooseCards("Sacrifice a Food",
                    "Choose a Food to sacrifice, to forage" + about() + ".", food, 1, 1, !mandatory);
            return picked == null ? null : PaymentDecision.card(picked);
        }
        if (exile.size() >= 3) {
            final List<Card> picked = chooseCards("Exile for forage",
                    "Choose 3 cards in your graveyard to exile, to forage" + about() + ".", exile, 3, 3, !mandatory);
            return picked == null ? null : PaymentDecision.card(picked);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostRollDice cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!confirm("Roll dice", "Roll " + c + "d" + cost.getType() + "?")) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    /** A stored roll of the source to reroll or take off, as the human is asked: the model picks the roll. */
    @Override
    public PaymentDecision visit(final CostRemoveStoredRoll cost) {
        if (!cost.canPay(ability, player, isEffect())) {
            return null;
        }
        if (cost.getAmount().equals("All")) {
            return PaymentDecision.number(1);
        }
        final List<Integer> storedRolls = source.getStoredRolls();
        if (storedRolls == null || storedRolls.isEmpty()) {
            return null;
        }
        if (cost.getValidResult() != null) {
            final int valid = Integer.parseInt(cost.getValidResult());
            return storedRolls.contains(valid) ? PaymentDecision.number(valid) : null;
        }
        final List<RollDiceEffect.DieRollResult> stored = RollDiceEffect.getResultsList(storedRolls, 6, source.getController());
        final RollDiceEffect.DieRollResult chosen = player.getController().chooseRollToModify(stored);
        return chosen == null ? null : PaymentDecision.number(chosen.getModifiedValue());
    }

    @Override
    public PaymentDecision visit(final CostGainControl cost) {
        final int c = cost.getAbilityAmount(ability);

        final CardCollectionView list = player.getCardsIn(ZoneType.Battlefield);
        CardCollectionView validCards = CardLists.getValidCards(list, cost.getType().split(";"), player, source, ability);
        validCards = CardLists.filter(validCards, crd -> crd.canBeControlledBy(player));

        final String desc = cost.getTypeDescription() == null ? cost.getType() : cost.getTypeDescription();
        final List<Card> picked = chooseCards("Gain control for a cost",
                "Choose " + plural(c, "card") + " (" + desc + ") to gain control of, to pay a cost" + about() + ".",
                validCards, c, c, false);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostGainLife cost) {
        final int c = cost.getAbilityAmount(ability);

        final List<Player> oppsThatCanGainLife = new ArrayList<>();
        for (final Player opp : cost.getPotentialTargets(player, ability)) {
            if (opp.canGainLife()) {
                oppsThatCanGainLife.add(opp);
            }
        }

        if (cost.getCntPlayers() == Integer.MAX_VALUE) {
            return PaymentDecision.players(oppsThatCanGainLife);
        }

        final Player p = chooseOne("Opponent gains life", "Choose an opponent to gain " + c + " life, to pay a cost"
                + about() + ".", playerOptions(oppsThatCanGainLife), true);
        return p == null ? null : PaymentDecision.players(new ArrayList<>(List.of(p)));
    }

    @Override
    public PaymentDecision visit(final CostMill cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!confirm("Mill", "Mill " + plural(c, "card") + "?" + or())) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostPayLife cost) {
        final int c = cost.getAbilityAmount(ability);

        if (mandatory) {
            return PaymentDecision.number(c);
        }

        // for costs declared mandatory, this is only reachable with a valid amount
        if (player.canPayLife(c, isEffect(), ability)
                && confirm("Pay life", "Pay " + c + " life (you have " + player.getLife() + ")?" + or())) {
            //force mandatory if paylife is paid.. todo add check if all can be paid
            if (!player.getGame().EXPERIMENTAL_RESTORE_SNAPSHOT) {
                // If we can restore the game state, don't force the SA to be mandatory
                mandatory = true;
            }
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPayEnergy cost) {
        final int c = cost.getAbilityAmount(ability);
        if (player.canPayEnergy(c) && confirm("Pay energy", "Pay " + c + " energy (you have "
                + player.getCounters(CounterEnumType.ENERGY) + ")?")) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPayShards cost) {
        final int c = cost.getAbilityAmount(ability);
        if (player.canPayShards(c) && confirm("Pay mana shards", "Pay " + plural(c, "mana shard") + " (you have "
                + player.getNumManaShards() + ")?")) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPartMana cost) {
        // mana is paid by PlayerController.payManaCost
        return new PaymentDecision(0);
    }

    @Override
    public PaymentDecision visit(final CostPromiseGift cost) {
        final List<Player> opponents = new ArrayList<>(cost.getPotentialPlayers(player, ability));
        final Player giftee = chooseOne("Promise a gift", "Choose an opponent to promise a gift to" + about() + ".",
                playerOptions(opponents), false);
        if (giftee == null) {
            return null;
        }
        return PaymentDecision.players(new ArrayList<>(List.of(giftee)));
    }

    @Override
    public PaymentDecision visit(final CostPutCardToLib cost) {
        final int c = cost.getAbilityAmount(ability);

        final CardCollection list = CardLists.getValidCards(cost.sameZone ? player.getGame().getCardsIn(cost.getFrom()) :
                player.getCardsIn(cost.getFrom()), cost.getType().split(";"), player, source, ability);

        if (cost.payCostFromSource()) {
            return source.getZone() == player.getZone(cost.from)
                    && confirm("Put into library", "Put " + name(source) + " into your library?") ? PaymentDecision.card(source) : null;
        }

        if (cost.from == ZoneType.Hand) {
            final List<Card> picked = chooseCards("Put into library for a cost",
                    "Choose " + plural(c, "card") + " from your hand to put into your library, in the order listed, to pay a cost" + about() + ".",
                    list, c, c, true);
            return picked == null ? null : PaymentDecision.card(picked);
        }

        if (cost.sameZone) {
            final List<Player> payableZone = new ArrayList<>();
            for (final Player p : player.getGame().getPlayers()) {
                final CardCollectionView enoughType = CardLists.filter(list, CardPredicates.isOwner(p));
                if (enoughType.size() < c) {
                    list.removeAll(enoughType);
                } else {
                    payableZone.add(p);
                }
            }
            return putFromSame(list, c, payableZone, cost.from);
        } else { //Graveyard
            return putFromMiscZone(c, list, cost.from);
        }
    }

    private PaymentDecision putFromMiscZone(final int nNeeded, final CardCollection typeList, final ZoneType fromZone) {
        if (typeList.size() < nNeeded) {
            return null;
        }
        final List<Card> chosen = chooseCards("Put into library for a cost",
                "Choose " + plural(nNeeded, "card") + " from your " + zoneName(fromZone)
                        + " to put into your library, in the order listed, to pay a cost" + about() + ".",
                typeList, nNeeded, nNeeded, true);
        return chosen == null || chosen.size() < nNeeded ? null : PaymentDecision.card(chosen);
    }

    private PaymentDecision putFromSame(final CardCollectionView list, final int nNeeded, final List<Player> payableZone, final ZoneType fromZone) {
        if (nNeeded == 0) {
            return PaymentDecision.number(0);
        }
        final Player p = chooseOne("Put into library for a cost", "Choose whose " + zoneName(fromZone) + " to put "
                + plural(nNeeded, "card") + " into a library from, to pay a cost" + about() + ".", playerOptions(payableZone), true);
        if (p == null) {
            return null;
        }

        final CardCollection typeList = CardLists.filter(list, CardPredicates.isOwner(p));
        if (typeList.size() < nNeeded) {
            return null;
        }
        final String whose = p.equals(player) ? "your " : p.getName() + "'s ";
        final List<Card> chosen = chooseCards("Put into library for a cost",
                "Choose " + plural(nNeeded, "card") + " from " + whose + zoneName(fromZone)
                        + " to put into the library, in the order listed, to pay a cost" + about() + ".",
                typeList, nNeeded, nNeeded, true);
        return chosen == null || chosen.size() < nNeeded ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostPutCounter cost) {
        final int c = cost.getAbilityAmount(ability);
        final String counter = cost.getCounter().getName();

        if (cost.payCostFromSource()) {
            // UnlessCost so player might not want to pay (Fabricate)
            if (isEffect() && ability.hasParam("UnlessCost") && !confirm("Put counters",
                    "Put " + plural(c, counter + " counter") + " on " + name(ability.getHostCard()) + "?")) {
                return null;
            }
            return PaymentDecision.card(source);
        }

        // Cards to use this branch: Scarscale Ritual, Wandering Mage - each adds only one counter
        CardCollectionView typeList = CardLists.getValidCards(source.getGame().getCardsIn(ZoneType.Battlefield),
                cost.getType().split(";"), player, ability.getHostCard(), ability);
        typeList = CardLists.filter(typeList, CardPredicates.canReceiveCounters(cost.getCounter()));

        if (typeList.isEmpty()) {
            return null;
        }

        final List<Card> picked = chooseCards("Put counters for a cost",
                "Choose a " + cost.getDescriptiveType() + " to put " + plural(c, counter + " counter") + " on, to pay a cost" + about() + ".",
                typeList, 1, 1, !mandatory);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(CostPutCounterYou cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!confirm("Get counters", "Get " + plural(c, cost.getCounter().getName() + " counter") + "?")) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostBlight cost) {
        return this.visit((CostPutCounter) cost);
    }

    @Override
    public PaymentDecision visit(final CostReturn cost) {
        final int c = cost.getAbilityAmount(ability);

        if (cost.payCostFromSource()) {
            final Card card = ability.getHostCard();
            if (card.getController() == player && card.isInPlay()) {
                return confirm("Return to hand", "Return " + name(card) + " to your hand?") ? PaymentDecision.card(card) : null;
            }
            return null;
        }

        final CardCollectionView validCards = CardLists.getValidCards(ability.getActivatingPlayer().getCardsIn(ZoneType.Battlefield),
                cost.getType().split(";"), player, source, ability);

        if (validCards.size() < c) {
            return null;
        }

        final List<Card> picked = chooseCards("Return to hand for a cost",
                "Choose " + plural(c, "card") + " (" + cost.getDescriptiveType() + ") to return to your hand, to pay a cost" + about() + ".",
                validCards, c, c, !mandatory);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostReveal cost) {
        if (cost.payCostFromSource()) {
            return PaymentDecision.card(source);
        }
        if (cost.getType().equals("Hand")) {
            return PaymentDecision.card(player.getCardsIn(ZoneType.Hand));
        }
        final List<Card> picked;
        if (cost.getType().equals("SameColor")) {
            final int num = cost.getAbilityAmount(ability);
            CardCollectionView hand = player.getCardsIn(cost.getRevealFrom());
            final CardCollectionView hand2 = hand;
            hand = CardLists.filter(hand, c -> {
                for (final Card card : hand2) {
                    if (!card.equals(c) && card.sharesColorWith(c)) {
                        return true;
                    }
                }
                return false;
            });
            if (num == 0) {
                return PaymentDecision.number(0);
            }
            final CardCollectionView sameColor = hand;
            final BiPredicate<Card, Card> shares = Card::sharesColorWith;
            picked = chooseCards("Reveal for a cost",
                    "Choose " + plural(num, "card") + " that share a color to reveal, to pay a cost" + about() + ".",
                    hand, num, num, !mandatory,
                    fitsFirst(shares, "All the cards must share a color with the first one you pick."),
                    () -> firstGroup(sameColor, num, shares));
        } else {
            final int num = cost.getAbilityAmount(ability);

            CardCollectionView hand = player.getCardsIn(cost.getRevealFrom());
            hand = CardLists.getValidCards(hand, cost.getType().split(";"), player, source, ability);

            if (hand.size() < num) {
                return null;
            }
            if (num == 0) {
                return PaymentDecision.number(0);
            }
            // player might not want to pay if from a trigger
            if (!ability.isCastFromPlayEffect() && hand.size() == num) {
                return PaymentDecision.card(hand);
            }

            picked = chooseCards("Reveal for a cost",
                    "Choose " + plural(num, "card") + " (" + cost.getDescriptiveType() + ") to reveal, to pay a cost" + about() + ".",
                    hand, num, num, !mandatory);
        }
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostBehold cost) {
        final int num = cost.getAbilityAmount(ability);

        CardCollectionView hand = player.getCardsIn(cost.getRevealFrom());
        hand = CardLists.getValidCards(hand, cost.getType().split(";"), player, source, ability);

        if (hand.size() < num) {
            return null;
        }

        final List<Card> picked = chooseCards("Behold for a cost",
                "Choose " + plural(num, "card") + " (" + cost.getDescriptiveType() + ") to behold, to pay a cost" + about() + ".",
                hand, num, num, !mandatory);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostBeholdExile cost) {
        return this.visit((CostBehold) cost);
    }

    @Override
    public PaymentDecision visit(final CostRevealChosen cost) {
        return PaymentDecision.number(1);
    }

    /** Counters of one type on one card, for removing any counters. */
    private static final class CounterPile {
        final Card card;
        final CounterType type;
        int left;

        CounterPile(Card card, CounterType type, int left) {
            this.card = card;
            this.type = type;
            this.left = left;
        }
    }

    @Override
    public PaymentDecision visit(final CostRemoveAnyCounter cost) {
        final int c = cost.getAbilityAmount(ability);
        final String type = cost.getType();

        CardCollectionView list;
        if (cost.payCostFromSource()) {
            list = new CardCollection(ability.getHostCard());
        } else {
            list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"), player, source, ability);
        }
        list = CardLists.filter(list, CardPredicates.hasCounters());

        if (c <= 0) {
            return PaymentDecision.counters(new GameEntityCounterTable());
        }
        // what the human may click: a counter of the cost's type, or of any removable type
        final CounterType only = cost.counter;
        final List<CounterPile> piles = new ArrayList<>();
        int available = 0;
        for (Card card : list) {
            for (CounterType t : card.getCounters().elementSet()) {
                if ((only == null || t.equals(only)) && card.canRemoveCounters(t) && card.getCounters(t) > 0) {
                    piles.add(new CounterPile(card, t, card.getCounters(t)));
                    available += card.getCounters(t);
                }
            }
        }
        if (available < c) {
            return null; // the human could only cancel
        }

        final String subject = "Remove counters for a cost";
        final String kind = only == null ? "" : only.getName().toLowerCase() + " ";
        final Optional<GameEntityCounterTable> answer = asker.ask(subject, () -> {
            final GameEntityCounterTable table = new GameEntityCounterTable();
            int remaining = c;
            while (remaining > 0) {
                final List<ChoiceOption<CounterPile>> options = new ArrayList<>();
                for (int i = 0; i < piles.size(); i++) {
                    final CounterPile pile = piles.get(i);
                    if (pile.left > 0) {
                        options.add(ChoiceLabels.plain(pile, plural(pile.left, pile.type.getName() + " counter")
                                + " left on " + name(pile.card), "e" + i));
                    }
                }
                final List<CounterPile> picked = asker.pick(subject + about(),
                        "Remove " + plural(c, kind + "counter") + " to pay a cost" + about() + "; " + remaining
                                + " still to remove. Choose where to remove the next ones from." + declineHint(),
                        options, 0, 1);
                if (picked == null) {
                    return null;
                }
                if (picked.isEmpty()) {
                    return Optional.<GameEntityCounterTable>empty();
                }
                final CounterPile pile = picked.get(0);
                final int most = Math.min(pile.left, remaining);
                final Integer n = most == 1 ? Integer.valueOf(1) : asker.number(subject + about(),
                        "How many " + pile.type.getName() + " counters to remove from " + name(pile.card) + "?", 1, most);
                if (n == null) {
                    return null;
                }
                table.put(null, pile.card, pile.type, n);
                pile.left -= n;
                remaining -= n;
            }
            return Optional.of(table);
        }, Optional::empty);
        return answer == null || answer.isEmpty() ? null : PaymentDecision.counters(answer.get());
    }

    @Override
    public PaymentDecision visit(final CostRemoveCounter cost) {
        final String amount = cost.getAmount();
        final String type = cost.getType();
        final CounterType cntrs = cost.counter;
        final boolean anyCounters = cntrs == null;
        GameEntityCounterTable counterTable;

        int cntRemoved = 1;
        if (!amount.equals("All")) {
            cntRemoved = cost.getAbilityAmount(ability);
        }

        if (cost.payCostFromSource()) {
            final int maxCounters = anyCounters ? source.getNumAllCounters() : source.getCounters(cntrs);
            if (amount.equals("All")) {
                if (!confirm("Remove counters", "Remove all " + (anyCounters ? "" : cntrs.getName().toLowerCase() + " ")
                        + "counters (" + maxCounters + ") from " + name(source) + "?")) {
                    return null;
                }
                cntRemoved = maxCounters;
            } else if (ability != null && !ability.isPwAbility()) {
                // ignore Planeswalker abilities for this
                if (maxCounters < cntRemoved) {
                    return null;
                }
                if (!confirm("Remove counters", "Remove " + plural(cntRemoved, (anyCounters ? "" : cntrs.getName().toLowerCase() + " ")
                        + "counter") + " from " + name(source) + "?")) {
                    return null;
                }
            }

            if (maxCounters < cntRemoved) {
                return null;
            }
            counterTable = generateCounterTable(source, cntrs, cntRemoved >= 0 ? cntRemoved : maxCounters);
            if (counterTable.isEmpty()) {
                return null;
            }
            return PaymentDecision.counters(counterTable);

        } else if (type.equals("OriginalHost")) {
            final Card origHost = ability.getOriginalHost();
            final int maxCounters = anyCounters ? origHost.getNumAllCounters() : origHost.getCounters(cntrs);
            if (amount.equals("All")) {
                cntRemoved = maxCounters;
            }
            if (maxCounters < cntRemoved) {
                return null;
            }

            counterTable = generateCounterTable(origHost, cntrs, cntRemoved >= 0 ? cntRemoved : maxCounters);
            if (counterTable.isEmpty()) {
                return null;
            }
            return PaymentDecision.counters(counterTable);
        }

        CardCollectionView validCards = CardLists.getValidCards(player.getCardsIn(cost.zone), type.split(";"), player, source, ability);
        // you can only select 1 card to remove N counters from
        validCards = anyCounters ? CardLists.filterAnyCounters(validCards, cntRemoved) :
                CardLists.filter(validCards, CardPredicates.hasCounter(cntrs, cntRemoved));
        if (validCards.isEmpty()) {
            return null;
        }

        final List<Card> picked = chooseCards("Remove counters for a cost",
                "Choose a card to remove " + plural(cntRemoved, (anyCounters ? "" : cntrs.getName().toLowerCase() + " ") + "counter")
                        + " from, to pay a cost" + about() + ".", validCards, 1, 1, true);
        if (picked == null || picked.isEmpty()) {
            return null;
        }

        counterTable = generateCounterTable(picked.get(0), cntrs, cntRemoved);
        if (counterTable.isEmpty()) {
            return null;
        }
        return PaymentDecision.counters(counterTable);
    }

    private GameEntityCounterTable generateCounterTable(final Card c, final CounterType cType, int cntToRemove) {
        final GameEntityCounterTable counterTable = new GameEntityCounterTable();
        if (cType != null) {
            counterTable.put(null, c, cType, cntToRemove);
            return counterTable;
        }
        var cMap = counterTable.filterToRemove(c);
        cMap.elementSet().removeIf(ct -> !c.canRemoveCounters(ct));
        if (cMap.isEmpty()) {
            return counterTable;
        }
        if (cMap.elementSet().size() == 1) {
            counterTable.put(null, c, cMap.elementSet().iterator().next(), cntToRemove);
            return counterTable;
        }
        final String subject = "Remove counters for a cost";
        while (cntToRemove > 0 && !cMap.isEmpty()) {
            final List<ChoiceOption<CounterType>> options = new ArrayList<>();
            int i = 0;
            for (CounterType ct : cMap.elementSet()) {
                options.add(ChoiceLabels.plain(ct, plural(cMap.count(ct), ct.getName() + " counter") + " on " + name(c), "t" + i++));
            }
            final int toRemove = cntToRemove;
            final CounterType chosen = chooseOne(subject, "Remove " + plural(toRemove, "counter") + " from " + name(c)
                    + ", to pay a cost" + about() + ". Choose the kind of counter to remove next.", options, false);
            if (chosen == null) {
                break;
            }

            final int max = Math.min(cntToRemove, cMap.count(chosen));
            final int remaining = cMap.size();
            final int min = Math.max(1, max - remaining);
            final Integer chosenAmount = asker.ask(subject, () -> asker.number(subject + about(),
                    "How many " + chosen.getName() + " counters to remove from " + name(c) + "?", min, max), () -> min);
            final int n = chosenAmount == null ? min : chosenAmount;

            if (n > 0) {
                counterTable.put(null, c, chosen, n);
                cMap = counterTable.filterToRemove(c);
                cMap.elementSet().removeIf(ct -> !c.canRemoveCounters(ct));
            }
            cntToRemove -= n;
        }
        return counterTable;
    }

    @Override
    public PaymentDecision visit(final CostSacrifice cost) {
        final String amount = cost.getAmount();
        String type = cost.getType();

        if (cost.payCostFromSource()) {
            if (source.getController() == ability.getActivatingPlayer() && source.canBeSacrificedBy(ability, isEffect())
                    && (mandatory || confirm("Sacrifice", "Sacrifice " + name(source) + "?"))) {
                return PaymentDecision.card(source);
            }
            return null;
        }

        if (type.equals("OriginalHost")) {
            final Card host = ability.getOriginalHost();
            if (host.getController() == ability.getActivatingPlayer() && host.canBeSacrificedBy(ability, isEffect())
                    && confirm("Sacrifice", "Sacrifice " + name(host) + "?")) {
                return PaymentDecision.card(host);
            }
            return null;
        }

        boolean differentNames = false;
        if (type.contains("+WithDifferentNames")) {
            type = type.replace("+WithDifferentNames", "");
            differentNames = true;
        }

        CardCollectionView list = CardLists.filter(player.getCardsIn(ZoneType.Battlefield), CardPredicates.canBeSacrificedBy(ability, isEffect()));
        list = CardLists.getValidCards(list, type.split(";"), player, source, ability);

        if (amount.equals("All")) {
            return PaymentDecision.card(list);
        }

        final int c = cost.getAbilityAmount(ability);
        if (0 == c) {
            return PaymentDecision.number(0);
        }
        if (differentNames) {
            final List<Card> picked = chooseCards("Sacrifice for a cost",
                    "Choose " + plural(c, "permanent") + " (" + cost.getDescriptiveType() + ") with different names to sacrifice, to pay a cost" + about() + ".",
                    list, c, c, true, differentNames(), null);
            return picked == null || picked.size() < c ? null : PaymentDecision.card(picked);
        }

        if (list.size() < c) {
            return null;
        }

        final List<Card> picked = chooseCards("Sacrifice for a cost",
                "Choose " + plural(c, "permanent") + " (" + cost.getDescriptiveType() + ") to sacrifice, to pay a cost" + about() + ".",
                list, c, c, !mandatory);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostTap cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(final CostTapType cost) {
        String type = cost.getType();
        final String amount = cost.getAmount();

        if (type.equals("OriginalHost")) {
            final Card host = ability.getOriginalHost();
            if (host.canTap()) {
                return PaymentDecision.card(host);
            }
            return null;
        }

        boolean sameType = false;
        if (type.contains(".sharesCreatureTypeWith")) {
            sameType = true;
            type = TextUtil.fastReplace(type, ".sharesCreatureTypeWith", "");
        }

        boolean totalPower = false;
        String totalP = "";
        if (type.contains("+withTotalPowerGE")) {
            totalPower = true;
            totalP = type.split("withTotalPowerGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalPowerGE", totalP), "");
        }

        CardCollection typeList = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"), player, source, ability);
        typeList = CardLists.filter(typeList, ability.isCrew() ? CardPredicates.CAN_CREW : CardPredicates.CAN_TAP);

        Integer c = null;
        if (!amount.equals("Any")) {
            c = cost.getAbilityAmount(ability);
        }

        if (c != null && c == 0) {
            return PaymentDecision.number(0);
        }
        final String why = ability.isCrew() ? ", to crew" + about() + "." : ", to pay a cost" + about() + ".";

        if (sameType) {
            if (c == null) {
                return null;
            }
            final CardCollection list2 = typeList;
            typeList = CardLists.filter(typeList, c12 -> {
                for (final Card card : list2) {
                    if (!card.equals(c12) && card.sharesCreatureTypeWith(c12)) {
                        return true;
                    }
                }
                return false;
            });
            // the human picks one at a time, each sharing a creature type with every one picked before
            final List<Card> tapped = chooseCards("Tap for a cost",
                    "Choose " + plural(c, "untapped " + cost.getDescriptiveType()) + " that share a creature type to tap" + why,
                    typeList, c, c, true, list -> {
                        for (int i = 0; i < list.size(); i++) {
                            for (int j = i + 1; j < list.size(); j++) {
                                if (!list.get(j).sharesCreatureTypeWith(list.get(i))) {
                                    return "Every card must share a creature type with each of the others.";
                                }
                            }
                        }
                        return null;
                    }, null);
            return tapped == null || tapped.size() < c ? null : PaymentDecision.card(tapped);
        }

        if (totalPower) {
            final int i = Integer.parseInt(totalP);
            final List<Card> picked = chooseCards("Tap for a cost",
                    "Choose untapped creatures with total power " + i + " or more to tap" + why,
                    typeList, 0, typeList.size(), true,
                    l -> CardLists.getTotalPower(l, ability) < i ? "Their total power must be at least " + i + "." : null, null);
            if (picked == null || CardLists.getTotalPower(picked, ability) < i) {
                return null;
            }
            return PaymentDecision.card(picked);
        }

        if (c == null || c > typeList.size()) {
            return null; // not enough targets anymore (e.g. Crackleburr + Smokebraider tapped to get mana)
        }

        final List<Card> picked = chooseCards("Tap for a cost",
                "Choose " + plural(c, "untapped " + cost.getDescriptiveType()) + " to tap" + why,
                typeList, c, c, !mandatory);
        return picked == null ? null : PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostUntapType cost) {
        CardCollection typeList = CardLists.getValidCards(player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType().split(";"),
                player, source, ability);
        typeList = CardLists.filter(typeList, c -> c.canUntap(null, false) &&
                (c.getCounters(CounterEnumType.STUN) == 0 || c.canRemoveCounters(CounterEnumType.STUN)));
        final int c = cost.getAbilityAmount(ability);
        final List<Card> picked = chooseCards("Untap for a cost",
                "Choose " + plural(c, "tapped " + cost.getDescriptiveType()) + " to untap, to pay a cost" + about() + ".",
                typeList, c, c, true);
        if (picked == null || picked.size() != c) {
            return null;
        }
        return PaymentDecision.card(picked);
    }

    @Override
    public PaymentDecision visit(final CostUntap cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(final CostUnattach cost) {
        final CardCollection cardToUnattach = cost.findCardToUnattach(source, player, ability);
        if (cardToUnattach.size() == 1 && confirm("Unattach", "Unattach " + name(cardToUnattach.getFirst()) + "?")) {
            return PaymentDecision.card(cardToUnattach.getFirst());
        }
        if (cardToUnattach.size() > 1) {
            final int c = cost.getAbilityAmount(ability);
            final List<Card> picked = chooseCards("Unattach for a cost",
                    "Choose " + plural(c, "card") + " (" + cost.getDescriptiveType() + ") to unattach, to pay a cost" + about() + ".",
                    cardToUnattach, c, c, true);
            if (picked == null || picked.size() != c) {
                return null;
            }
            return PaymentDecision.card(picked);
        }
        return null;
    }

    @Override
    public boolean paysRightAfterDecision() {
        return true;
    }
}
