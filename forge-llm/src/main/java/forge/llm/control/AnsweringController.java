package forge.llm.control;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.Multimap;

import forge.LobbyPlayer;
import forge.ai.PlayerControllerAi;
import forge.card.CardRules;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.GameType;
import forge.game.PlanarDice;
import forge.game.ability.ApiType;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardState;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.card.sticker.Sticker;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerView;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.llm.action.ChoiceOption;
import forge.llm.action.PriorityActionEnumerator;
import forge.util.MessageUtil;

/**
 * Answers the engine's lesser questions for an LLM seat through the {@link Asker}: each is put to the model, and
 * where the model cannot be asked or gives no answer, a fixed rules-legal default stands (the first listed, the
 * minimum, "no" to anything optional, the existing order). None of these questions goes to Forge's built-in AI,
 * which this class extends only for the methods it does not override.
 */
public abstract class AnsweringController extends PlayerControllerAi implements Asker {

    protected AnsweringController(Game game, Player p, LobbyPlayer lp) {
        super(game, p, lp);
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private static String plural(int n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    private static String text(String s, String otherwise) {
        return s == null || s.isBlank() ? otherwise : s.replace('\n', ' ').trim();
    }

    private static String name(Card c) {
        return PriorityActionEnumerator.cardLabel(c);
    }

    /** Options labelled by {@code label}, keyed by {@code prefix} and their place in the list. */
    private static <T> List<ChoiceOption<T>> labelled(Collection<T> items, Function<T, String> label, String prefix) {
        final List<ChoiceOption<T>> options = new ArrayList<>();
        int i = 0;
        for (T item : items) {
            options.add(ChoiceLabels.plain(item, label.apply(item), prefix + i++));
        }
        return options;
    }

    private static <T> List<T> first(Iterable<T> items, int n) {
        final List<T> out = new ArrayList<>();
        for (T t : items) {
            if (out.size() >= n) {
                break;
            }
            out.add(t);
        }
        return out;
    }

    /** One of the options; with {@code optional} the model may pick none, which answers null. */
    private <T> T askOne(String what, String subject, String question, List<ChoiceOption<T>> options, boolean optional,
                         Supplier<T> fallback) {
        // choosing nothing, where that is allowed, is an answer: only no acceptable answer at all falls back to the default
        final java.util.Optional<T> answer = ask(what, () -> {
            final List<T> picked = pick(subject, question, options, optional ? 0 : 1, 1);
            return picked == null ? null : picked.isEmpty() ? java.util.Optional.<T>empty() : java.util.Optional.of(picked.get(0));
        }, () -> java.util.Optional.ofNullable(fallback.get()));
        return answer.orElse(null);
    }

    /** Between {@code min} and {@code max} of the cards (clamped to what there is); default the first {@code min}. */
    private CardCollectionView askCards(String what, String subject, String question, Iterable<Card> cards, boolean seen,
                                        int min, int max) {
        final List<Card> list = first(cards, Integer.MAX_VALUE);
        final int hi = Math.min(max, list.size());
        final int lo = Math.max(0, Math.min(min, hi));
        if (hi <= 0) {
            return CardCollection.EMPTY;
        }
        if (lo == list.size()) {
            return new CardCollection(list); // every one of them: nothing to choose
        }
        return ask(what, () -> {
            final List<Card> picked = pick(subject, question, cardOptions(list, seen), lo, hi);
            return picked == null ? null : new CardCollection(picked);
        }, () -> new CardCollection(first(list, lo)));
    }

    /** All of {@code items} in an order the model gives; default the order they came in. */
    private <T> List<T> askOrder(String what, String subject, String question, List<ChoiceOption<T>> options,
                                 List<T> items) {
        if (items.size() < 2) {
            return new ArrayList<>(items);
        }
        return ask(what, () -> pick(subject, question, options, items.size(), items.size(),
                p -> new LinkedHashSet<>(p).size() == items.size() ? null : "List every one of them once."),
                () -> new ArrayList<>(items));
    }

    // ---- cards and abilities for effects ---------------------------------------------------------------

    @Override
    public CardCollectionView choosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                        String message) {
        if (validTargets == null) {
            return CardCollection.EMPTY;
        }
        return askCards("a choice of permanents to destroy", "Destroy" + about(sa),
                "Choose what to destroy" + about(sa) + (message == null || message.isBlank() ? "." : ": " + message.trim()),
                validTargets, false, min, max);
    }

    private record Grouped(String group, Card card) {
    }

    @Override
    public CardCollection chooseCardsForEffectMultiple(Map<String, CardCollection> validMap, SpellAbility sa, String title,
                                                       boolean isOptional) {
        final List<Grouped> all = new ArrayList<>();
        for (Map.Entry<String, CardCollection> e : validMap.entrySet()) {
            for (Card c : e.getValue()) {
                all.add(new Grouped(e.getKey(), c));
            }
        }
        if (all.isEmpty()) {
            return new CardCollection();
        }
        final Supplier<CardCollection> fallback = () -> isOptional ? new CardCollection() : new CardCollection(all.get(0).card());
        return ask("a choice of cards by kind", () -> {
            final List<ChoiceOption<Grouped>> options = new ArrayList<>();
            int i = 0;
            for (Grouped g : all) {
                final ChoiceOption<Card> card = ChoiceLabels.card(getPlayer(), g.card(), true);
                options.add(new ChoiceOption<>(g, "[" + g.group() + "] " + card.describe(), "g" + i++ + card.key(),
                        card.targetKind()));
            }
            final int groups = validMap.size();
            final List<Grouped> picked = pick("Cards" + about(sa),
                    text(title, "Choose cards") + about(sa) + ": at most one card of each kind in brackets ("
                            + plural(groups, "kind") + "), no card twice" + (isOptional ? "." : ", and at least one card."),
                    options, isOptional ? 0 : 1, groups, p -> {
                        final Set<String> kinds = new LinkedHashSet<>();
                        final Set<Card> cards = new LinkedHashSet<>();
                        for (Grouped g : p) {
                            if (!kinds.add(g.group())) {
                                return "Pick at most one card of each kind.";
                            }
                            if (!cards.add(g.card())) {
                                return "Pick each card only once.";
                            }
                        }
                        return null;
                    });
            if (picked == null) {
                return null;
            }
            final CardCollection out = new CardCollection();
            for (Grouped g : picked) {
                out.add(g.card());
            }
            return out;
        }, fallback);
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num,
                                                            Map<String, Object> params) {
        final int n = Math.min(num, spells.size());
        if (n <= 0) {
            return new ArrayList<>();
        }
        if (n == spells.size()) {
            return new ArrayList<>(spells);
        }
        return ask("a choice of abilities", () -> pick("Abilities" + about(sa),
                text(title, "Choose") + about(sa) + ": choose " + n + ".", labelled(spells, ChoiceLabels::mode, "a"), n, n),
                () -> first(spells, n));
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
                                                   Map<String, Object> params) {
        if (spells.size() < 2) {
            return spells.isEmpty() ? null : spells.get(0);
        }
        return askOne("a choice of ability", "Ability" + about(sa), text(title, "Choose one") + about(sa) + ".",
                labelled(spells, ChoiceLabels::mode, "a"), false, () -> spells.get(0));
    }

    // ---- yes or no -------------------------------------------------------------------------------------

    @Override
    public boolean confirmBidAction(SpellAbility sa, PlayerActionConfirmMode mode, String string, int bid, Player winner) {
        return ask("a bid", () -> yesNo("Bid" + about(sa), "The highest bid" + about(sa) + " is " + bid + " by "
                + (getPlayer().equals(winner) ? "you" : winner.getName()) + ". " + text(string, "") + " Bid higher?",
                "Yes, bid higher", "No, stop bidding"), () -> Boolean.FALSE);
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected,
                                            String question) {
        final Card host = replacementEffect.getHostCard();
        return ask("an optional replacement effect", () -> yesNo("Replacement" + (host == null ? "" : " (" + name(host) + ")"),
                "Optional replacement effect" + (host == null ? "" : " of " + name(host)) + ": "
                        + text(replacementEffect.getDescription(), "") + " " + text(question, "Apply it?"),
                "Yes, apply it", "No"), () -> Boolean.FALSE);
    }

    @Override
    public boolean confirmStaticApplication(Card hostCard, PlayerActionConfirmMode mode, String message, String logic) {
        return ask("an optional static ability", () -> yesNo("Static ability" + (hostCard == null ? "" : " (" + name(hostCard) + ")"),
                (hostCard == null ? "" : name(hostCard) + ": ") + text(message, "Apply this?"), "Yes", "No"),
                () -> Boolean.FALSE);
    }

    @Override
    public boolean willPutCardOnTop(Card c) {
        return ask("top or bottom", () -> yesNo("Clash",
                "Put " + ChoiceLabels.cardText(getPlayer(), c, true) + " back on top of your library, or on the bottom?",
                "Top", "Bottom"), () -> Boolean.TRUE);
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        final String[] labels = switch (kindOfChoice) {
            case HeadsOrTails -> new String[] {"Heads", "Tails"};
            case TapOrUntap -> new String[] {"Tap", "Untap"};
            case PlayOrDraw -> new String[] {"Play first", "Draw first"};
            case OddsOrEvens -> new String[] {"Odds", "Evens"};
            case UntapOrLeaveTapped -> new String[] {"Untap", "Leave tapped"};
            case LeftOrRight -> new String[] {"Left", "Right"};
            case AddOrRemove -> new String[] {"Add a counter", "Remove a counter"};
            case IncreaseOrDecrease -> new String[] {"Increase", "Decrease"};
        };
        return ask("a choice of two", () -> yesNo("Choice" + about(sa), text(question, "Choose one") + about(sa),
                labels[0], labels[1]), () -> defaultChoice == null || defaultChoice);
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Map<String, Object> params) {
        return chooseBinary(sa, question, kindOfChoice, (Boolean) null);
    }

    @Override
    public boolean chooseFlipResult(SpellAbility sa, Player flipper, boolean call) {
        final String flip = getPlayer().equals(flipper) ? "your coin flip" : flipper.getName() + "'s coin flip";
        return ask("a coin flip", () -> call
                ? yesNo("Coin flip" + about(sa), "Call " + flip + about(sa) + ".", "Heads", "Tails")
                : yesNo("Coin flip" + about(sa), "Choose the result of " + flip + about(sa) + ".", "Win the flip", "Lose the flip"),
                () -> Boolean.TRUE);
    }

    @Override
    public boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceUp) {
        // the engine passes the effect's FaceDown parameter: "False" shows both piles, "One" only the second, "True" neither
        final boolean show1 = "False".equals(faceUp);
        final boolean show2 = !"True".equals(faceUp);
        return ask("a choice of piles", () -> yesNo("Piles" + about(sa), "Choose a pile" + about(sa) + ".",
                pile("Pile 1", pile1, show1), pile("Pile 2", pile2, show2)), () -> Boolean.TRUE);
    }

    private String pile(String label, CardCollectionView cards, boolean shown) {
        if (!shown) {
            return label + ": " + plural(cards.size(), "face-down card");
        }
        final List<String> names = new ArrayList<>();
        for (Card c : cards) {
            names.add(ChoiceLabels.cardText(getPlayer(), c, true));
        }
        return label + " (" + plural(cards.size(), "card") + "): " + (names.isEmpty() ? "empty" : String.join("; ", names));
    }

    // ---- orders ----------------------------------------------------------------------------------------

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (cards == null || cards.size() < 2) {
            return cards;
        }
        // Order into a graveyard matters only where something cares about it (or an effect reorders it); otherwise the
        // engine's order stands, as for a human player with the default preference.
        if (destinationZone == ZoneType.Graveyard && (source == null || source.getApi() != ApiType.ReorderZone)
                && !getGame().isGraveyardOrdered(getPlayer())) {
            return cards;
        }
        final List<Card> list = first(cards, Integer.MAX_VALUE);
        final String zone = destinationZone.name().toLowerCase();
        if (destinationZone.isDeck()) {
            // asked top-down; the engine wants the order of moving, which is the reverse when they go on top
            final boolean onTop = orderedMoveToTopOfLibrary(destinationZone, source);
            final List<Card> topDown = askOrder("the order of cards", "Order" + about(source),
                    "Put " + plural(list.size(), "card") + " " + (onTop ? "on top of" : "on the bottom of") + " the " + zone
                            + about(source) + ". The order of the ids is the order they end up in: the first id ends up "
                            + "closest to the top, the last closest to the bottom.",
                    cardOptions(list, true), onTop ? reversed(list) : list);
            return new CardCollection(onTop ? reversed(topDown) : topDown);
        }
        final String where = destinationZone == ZoneType.Graveyard
                ? " The last one put there ends up on top of the graveyard."
                : destinationZone == ZoneType.Stack ? " The last one put there resolves first." : "";
        return new CardCollection(askOrder("the order of cards", "Order" + about(source),
                "Put " + plural(list.size(), "card") + " into the " + zone + about(source)
                        + ". The order of the ids is the order they are put there, one at a time." + where,
                cardOptions(list, true), list));
    }

    private static <T> List<T> reversed(List<T> list) {
        final List<T> out = new ArrayList<>(list);
        Collections.reverse(out);
        return out;
    }

    @Override
    public CardCollection orderBlockers(Card attacker, CardCollection blockers) {
        final List<Card> list = first(blockers, Integer.MAX_VALUE);
        return new CardCollection(askOrder("the damage order", "Damage order (" + name(attacker) + ")",
                "Order the creatures blocking " + name(attacker) + ". The order of the ids is the order: the first id is "
                        + "the first to be dealt damage.", cardOptions(list, false), list));
    }

    @Override
    public CardCollection orderBlocker(Card attacker, Card blocker, CardCollection oldBlockers) {
        final List<Card> old = first(oldBlockers, Integer.MAX_VALUE);
        final Supplier<Integer> last = old::size;
        final Integer at;
        if (old.isEmpty()) {
            at = 0;
        } else {
            final List<ChoiceOption<Integer>> options = new ArrayList<>();
            for (int i = 0; i <= old.size(); i++) {
                final String label = i == 0 ? "First, before " + name(old.get(0))
                        : i == old.size() ? "Last, after " + name(old.get(i - 1))
                        : "After " + name(old.get(i - 1)) + " and before " + name(old.get(i));
                options.add(ChoiceLabels.plain(i, label, "at" + i));
            }
            at = askOne("the damage order", "Damage order (" + name(attacker) + ")",
                    name(blocker) + " now also blocks " + name(attacker) + ". Where does it go in the order in which "
                            + name(attacker) + " deals damage (first is dealt damage first)?", options, false, last);
        }
        final List<Card> out = new ArrayList<>(old);
        out.add(Math.max(0, Math.min(at == null ? old.size() : at, old.size())), blocker);
        return new CardCollection(out);
    }

    @Override
    public CardCollection orderAttackers(Card blocker, CardCollection attackers) {
        final List<Card> list = first(attackers, Integer.MAX_VALUE);
        return new CardCollection(askOrder("the damage order", "Damage order (" + name(blocker) + ")",
                "Order the attackers " + name(blocker) + " blocks. The order of the ids is the order: the first id is "
                        + "the first to be dealt damage.", cardOptions(list, false), list));
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        if (usableFromOpeningHand == null || usableFromOpeningHand.isEmpty()) {
            return new ArrayList<>();
        }
        return ask("abilities from the opening hand", () -> pick("Opening hand abilities",
                "Before the game starts you may use these abilities of cards in your opening hand. Choose the ones to use; "
                        + "the order of the ids is the order they are used in.",
                labelled(usableFromOpeningHand, a -> name(a.getHostCard()) + ": " + ChoiceLabels.mode(a), "a"),
                0, usableFromOpeningHand.size()), ArrayList::new);
    }

    // ---- combat ----------------------------------------------------------------------------------------

    @Override
    public List<Card> exertAttackers(List<Card> attackers) {
        return new ArrayList<>(askCards("exert", "Exert", "You may exert any of these attacking creatures "
                + "(an exerted creature does not untap in your next untap step). Choose the ones to exert.",
                attackers, false, 0, attackers.size()));
    }

    @Override
    public List<Card> enlistAttackers(List<Card> attackers) {
        return new ArrayList<>(askCards("enlist", "Enlist", "You may have any of these attacking creatures enlist "
                + "(tap a non-attacking creature you control to add its power until end of turn). Choose the ones that enlist.",
                attackers, false, 0, attackers.size()));
    }

    @Override
    public Map<GameEntity, Integer> divideShield(Card effectSource, Map<GameEntity, Integer> affected, int shieldAmount) {
        final List<GameEntity> targets = new ArrayList<>(affected.keySet());
        final Supplier<Map<GameEntity, Integer>> fallback = () -> {
            final Map<GameEntity, Integer> out = new LinkedHashMap<>();
            int left = shieldAmount;
            for (GameEntity e : targets) {
                final int give = Math.min(left, affected.get(e));
                if (give > 0) {
                    out.put(e, give);
                    left -= give;
                }
            }
            return out;
        };
        if (targets.size() < 2) {
            return fallback.get();
        }
        return ask("dividing a prevention shield", () -> {
            final Map<GameEntity, Integer> out = new LinkedHashMap<>();
            int left = shieldAmount;
            for (int i = 0; i < targets.size() && left > 0; i++) {
                final GameEntity e = targets.get(i);
                int laterRoom = 0;
                for (int j = i + 1; j < targets.size(); j++) {
                    laterRoom += affected.get(targets.get(j));
                }
                final int hi = Math.min(left, affected.get(e));
                final int lo = Math.max(0, Math.min(hi, left - laterRoom));
                final Integer n = number("Prevention shield (" + name(effectSource) + ")",
                        "A shield from " + name(effectSource) + " prevents " + shieldAmount + " damage, divided among "
                                + plural(targets.size(), "player or permanent") + " about to be dealt damage; " + left
                                + " is left to divide. How much of it goes to "
                                + ChoiceLabels.entity(getPlayer(), e, true).describe() + ", about to be dealt "
                                + affected.get(e) + " damage?", lo, hi);
                if (n == null) {
                    return null;
                }
                if (n > 0) {
                    out.put(e, n);
                }
                left -= n;
            }
            return out;
        }, fallback);
    }

    // ---- hand, library, graveyard ----------------------------------------------------------------------

    @Override
    public CardCollectionView chooseCardsToDiscardUnlessType(int min, CardCollectionView hand, String[] unlessTypes,
                                                             SpellAbility sa) {
        final List<Card> cards = first(hand, Integer.MAX_VALUE);
        final int need = Math.min(min, cards.size());
        if (need <= 0) {
            return CardCollection.EMPTY;
        }
        final CardCollection ofType = CardLists.getValidCards(cards, unlessTypes, sa.getActivatingPlayer(), sa.getHostCard(), sa);
        final String type = String.join(" or ", unlessTypes).toLowerCase();
        return ask("a discard", () -> {
            if (!ofType.isEmpty() && need > 1) {
                final Boolean one = yesNo("Discard" + about(sa), "Discard " + plural(need, "card") + about(sa)
                        + ", or discard one card of this type instead: " + type + "?", "Discard one " + type + " card",
                        "Discard " + plural(need, "card"));
                if (one == null) {
                    return null;
                }
                if (one) {
                    final List<Card> picked = pick("Discard" + about(sa), "Choose the " + type + " card to discard" + about(sa) + ".",
                            cardOptions(ofType, true), 1, 1);
                    return picked == null ? null : new CardCollection(picked);
                }
            }
            final List<Card> picked = pick("Discard" + about(sa), "Choose " + plural(need, "card") + " to discard" + about(sa) + ".",
                    cardOptions(cards, true), need, need);
            return picked == null ? null : new CardCollection(picked);
        }, () -> ofType.isEmpty() ? new CardCollection(first(cards, need)) : new CardCollection(ofType.get(0)));
    }

    @Override
    public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid) {
        return askCards("a reveal", "Reveal", "Choose the cards to reveal from your hand.", valid, true, min, max);
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int genericAmount, CardCollection grave) {
        return askCards("delve", "Delve", "Delve: each card you exile from your graveyard pays for {1} of the generic "
                + "cost (" + genericAmount + " left). Choose the cards to exile.", grave, true, 0, genericAmount);
    }

    @Override
    public List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards) {
        return new ArrayList<>(askCards("splice", "Splice" + about(sa),
                "You may splice these cards from your hand onto" + about(sa) + " by paying their splice costs. "
                        + "Choose the ones to splice.", cards, true, 0, cards.size()));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                                              CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt,
                                              boolean isOptional, Player decider) {
        if (fetchList == null || fetchList.isEmpty()) {
            return null;
        }
        return askOne("a card to move", "Move a card" + about(sa),
                text(selectPrompt, "Choose a card to put into the " + destination.name().toLowerCase()) + about(sa) + ".",
                cardOptions(fetchList, delayedReveal != null), isOptional, () -> isOptional ? null : fetchList.get(0));
    }

    @Override
    public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                                               CardCollection fetchList, int min, int max, DelayedReveal delayedReveal,
                                               String selectPrompt, Player decider) {
        if (fetchList == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(askCards("cards to move", "Move cards" + about(sa),
                text(selectPrompt, "Choose cards to put into the " + destination.name().toLowerCase()) + about(sa) + ".",
                fetchList, delayedReveal != null, min, max));
    }

    // ---- types, names, faces ---------------------------------------------------------------------------

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        if (validTypes == null || validTypes.isEmpty()) {
            return null;
        }
        final List<String> types = new ArrayList<>(validTypes);
        if (types.size() == 1 && !isOptional) {
            return types.get(0);
        }
        return askOne("a type", "Type" + about(sa), "Choose a " + text(kindOfType, "").toLowerCase() + " type" + about(sa)
                + ".", labelled(types, t -> t, "t"), isOptional, () -> isOptional ? null : types.get(0));
    }

    /**
     * The faces of the cards this player knows of: every card in the game it can see, and its own library and hand.
     * The model can only name a card from here, not any card in Magic, so a name like that of a card in an opponent's
     * unseen deck cannot be chosen.
     */
    private List<ICardFace> knownFaces(Predicate<ICardFace> cpp, SpellAbility sa, String valid) {
        final Player me = getPlayer();
        CardCollectionView known = CardLists.filter(getGame().getCardsInGame(), c -> c.getView().canBeShownTo(me.getView())
                || me.equals(c.getOwner()) && (c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Hand)));
        if (valid != null && !valid.isBlank() && sa != null && sa.getHostCard() != null) {
            try {
                known = CardLists.getValidCards(known, valid, me, sa.getHostCard(), sa);
            } catch (RuntimeException e) {
                // a restriction that cannot be checked on these cards: the face predicate still applies
            }
        }
        final Map<String, ICardFace> byName = new LinkedHashMap<>();
        for (Card c : known) {
            final CardRules rules = c.getRules();
            if (rules == null) {
                continue;
            }
            for (ICardFace face : rules.getAllFaces()) {
                if (face != null && (cpp == null || cpp.test(face))) {
                    byName.putIfAbsent(face.getName(), face);
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    private static String faceLabel(ICardFace f) {
        final StringBuilder sb = new StringBuilder(f.getName());
        if (f.getManaCost() != null && !f.getManaCost().isNoCost()) {
            sb.append(' ').append(f.getManaCost());
        }
        if (f.getType() != null) {
            sb.append(", ").append(f.getType());
        }
        final String t = f.getOracleText();
        if (t != null && !t.isBlank()) {
            String s = t.replace("\\n", " / ").replace("\n", " / ").trim();
            if (s.length() > 200) {
                s = s.substring(0, 197) + "...";
            }
            sb.append(" | ").append(s);
        }
        return sb.toString();
    }

    @Override
    public String chooseCardName(SpellAbility sa, Predicate<ICardFace> cpp, String valid, String message) {
        final List<ICardFace> faces = knownFaces(cpp, sa, valid);
        if (faces.isEmpty()) {
            return ""; // nothing named, as a human who has no card to choose
        }
        return askOne("a card name", "Name a card" + about(sa), text(message, "Name a card") + about(sa)
                        + ". (Only cards you know of in this game are listed.)",
                labelled(faces, AnsweringController::faceLabel, "f"), false, () -> faces.get(0)).getName();
    }

    @Override
    public String chooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        final ICardFace face = chooseSingleCardFace(sa, faces, message);
        return face == null ? "" : face.getName();
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, String message, Predicate<ICardFace> cpp, String name) {
        final List<ICardFace> faces = knownFaces(cpp, sa, null);
        if (faces.isEmpty()) {
            return null;
        }
        return askOne("a card", "Card" + about(sa), text(message, "Choose a card") + about(sa)
                        + ". (Only cards you know of in this game are listed.)",
                labelled(faces, AnsweringController::faceLabel, "f"), false, () -> faces.get(0));
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, List<ICardFace> faces, String message) {
        if (faces == null || faces.isEmpty()) {
            return null;
        }
        if (faces.size() == 1) {
            return faces.get(0);
        }
        return askOne("a card face", "Choice" + about(sa), text(message, "Choose one") + about(sa) + ".",
                labelled(faces, AnsweringController::faceLabel, "f"), false, () -> faces.get(0));
    }

    @Override
    public CardState chooseSingleCardState(SpellAbility sa, List<CardState> states, String message,
                                           Map<String, Object> params) {
        if (states == null || states.isEmpty()) {
            return null;
        }
        if (states.size() == 1) {
            return states.get(0);
        }
        return askOne("a card state", "Choice" + about(sa), text(message, "Choose one") + about(sa) + ".",
                labelled(states, s -> s.getName() + ", " + s.getType() + " | " + text(s.getOracleText(), ""), "s"),
                false, () -> states.get(0));
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (options.size() <= 1) {
            return options.isEmpty() ? null : options.get(0);
        }
        return askOne("a kind of counter", "Counter" + about(sa), text(prompt, "Choose a kind of counter") + about(sa) + ".",
                labelled(options, CounterType::getName, "k"), false, () -> options.get(0));
    }

    @Override
    public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
        if (options.size() <= 1) {
            return options.isEmpty() ? null : options.get(0);
        }
        return askOne("a keyword", "Keyword" + about(sa), text(prompt, "Choose a keyword") + about(sa)
                        + (tgtCard == null ? "" : " for " + name(tgtCard)) + ".",
                labelled(options, k -> k, "k"), false, () -> options.get(0));
    }

    @Override
    public String chooseProtectionType(SpellAbility sa, List<String> choices) {
        if (choices.size() <= 1) {
            return choices.isEmpty() ? null : choices.get(0);
        }
        return askOne("a protection", "Protection" + about(sa), "Choose what to get protection from" + about(sa) + ".",
                labelled(choices, k -> k, "k"), false, () -> choices.get(0));
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (possibleReplacers.size() <= 1) {
            return possibleReplacers.isEmpty() ? null : possibleReplacers.get(0);
        }
        return askOne("the order of replacement effects", "Replacement effect",
                "Several replacement effects apply to the same event. Choose the one to apply first. The order can change the result"
                        + " (adding one and then doubling gives more than doubling and then adding one): work out what each order gives"
                        + " before you choose.",
                labelled(possibleReplacers, r -> (r.getHostCard() == null ? "" : name(r.getHostCard()) + ": ")
                        + text(r.getDescription(), r.toString()), "r"), false, () -> possibleReplacers.get(0));
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possibleStatics) {
        if (possibleStatics.size() <= 1) {
            return possibleStatics.isEmpty() ? null : possibleStatics.get(0);
        }
        return askOne("a static ability", "Static ability", "Several abilities apply. Choose the one to apply.",
                labelled(possibleStatics, s -> (s.getHostCard() == null ? "" : name(s.getHostCard()) + ": ") + s, "a"),
                false, () -> possibleStatics.get(0));
    }

    // ---- colors ----------------------------------------------------------------------------------------

    @Override
    public byte chooseColorAllowColorless(String message, Card c, ColorSet colors) {
        final List<Byte> masks = new ArrayList<>();
        for (MagicColor.Color color : colors) {
            if (color.getColorMask() != MagicColor.COLORLESS) {
                masks.add(color.getColorMask());
            }
        }
        if (masks.isEmpty()) {
            return MagicColor.COLORLESS;
        }
        final byte fallback = masks.get(0);
        masks.add(MagicColor.COLORLESS);
        final Byte chosen = askOne("a color", "Color" + (c == null ? "" : " (" + name(c) + ")"),
                text(message, "Choose a color") + (c == null ? "" : " (" + name(c) + ")") + ".",
                labelled(masks, m -> MagicColor.toLongString(m), "k"), false, () -> fallback);
        return chosen == null ? fallback : chosen;
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        final List<MagicColor.Color> colors = new ArrayList<>(options.getOrderedColors());
        final int hi = Math.min(max, colors.size());
        final int lo = Math.max(0, Math.min(min, hi));
        if (lo == colors.size()) {
            return ColorSet.fromEnums(colors);
        }
        final List<MagicColor.Color> chosen = ask("colors", () -> pick("Colors" + about(sa),
                text(message, "Choose colors") + about(sa) + ".", labelled(colors, MagicColor.Color::getName, "k"), lo, hi),
                () -> first(colors, lo));
        return ColorSet.fromEnums(chosen);
    }

    // ---- stickers, attractions, contraptions, dice, votes ----------------------------------------------

    @Override
    public String chooseSector(Card assignee, String ai, List<String> sectors) {
        if (sectors.size() <= 1) {
            return sectors.isEmpty() ? null : sectors.get(0);
        }
        return askOne("a sector", "Sector", assignee == null ? "Choose a sector."
                        : "Choose the sector to assign " + name(assignee) + " to.",
                labelled(sectors, s -> s, "k"), false, () -> sectors.get(0));
    }

    @Override
    public Sticker chooseSticker(List<Sticker> options, Card target, SpellAbility sa, boolean isOptional) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        return askOne("a sticker", "Sticker" + about(sa), "Choose a sticker to put on " + name(target) + about(sa) + ".",
                labelled(options, s -> (s.getTickets() == 0 ? "" : s.getTickets() + " ticket(s): ") + s.getDescription(), "k"),
                isOptional, () -> isOptional ? null : options.get(0));
    }

    @Override
    public int chooseStickerNamePosition(Sticker sticker, Card target) {
        final String cardName = target.getName();
        if (cardName == null || cardName.isBlank() || target.stickerWouldFillBlank()) {
            return 0;
        }
        final int words = cardName.split(" ").length;
        final List<Integer> positions = new ArrayList<>();
        for (int at = 0; at <= words; at++) {
            positions.add(at);
        }
        final Integer at = askOne("a sticker's place", "Name sticker",
                "Choose where the sticker's word goes in the name of " + name(target) + ".",
                labelled(positions, p -> Card.addStickerWord(cardName, sticker.getWord(), p), "k"), false, () -> 0);
        return at == null ? 0 : at;
    }

    @Override
    public Card chooseCardToKeepStickers(CardCollectionView options) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        if (options.size() == 1) {
            return options.get(0);
        }
        return askOne("a card to keep stickers", "Keep stickers", "Choose the card whose stickers are kept.",
                cardOptions(options, true), false, () -> options.get(0));
    }

    @Override
    public List<Card> chooseContraptionsToCrank(List<Card> contraptions) {
        return new ArrayList<>(askCards("cranking contraptions", "Crank", "You may crank any of these Contraptions. "
                + "Choose the ones to crank.", contraptions, true, 0, contraptions.size()));
    }

    @Override
    public int chooseSprocket(Card assignee, List<Integer> sprockets) {
        if (sprockets.isEmpty()) {
            return 0;
        }
        if (sprockets.size() == 1) {
            return sprockets.get(0);
        }
        final int next = (getPlayer().getCrankCounter() % 3) + 1;
        final Integer chosen = askOne("a sprocket", "Sprocket", "Choose the sprocket to assign " + name(assignee)
                        + " to. Sprocket " + next + " cranks at your next upkeep.",
                labelled(sprockets, s -> "Sprocket " + s, "k"), false, () -> sprockets.get(0));
        return chosen == null ? sprockets.get(0) : chosen;
    }

    @Override
    public PlanarDice choosePDRollToIgnore(List<PlanarDice> rolls) {
        if (rolls.size() <= 1) {
            return rolls.isEmpty() ? null : rolls.get(0);
        }
        return askOne("a roll to ignore", "Planar die", "Choose the planar die roll to ignore.",
                labelled(rolls, PlanarDice::name, "k"), false, () -> rolls.get(0));
    }

    @Override
    public Integer chooseRollToIgnore(List<Integer> rolls) {
        if (rolls.size() <= 1) {
            return rolls.isEmpty() ? null : rolls.get(0);
        }
        return askOne("a roll to ignore", "Die roll", "Choose the die roll to ignore.",
                labelled(rolls, String::valueOf, "k"), false, () -> rolls.get(0));
    }

    @Override
    public List<RollDiceEffect.DieRollResult> chooseDiceToReroll(List<RollDiceEffect.DieRollResult> rolls, int min, int max) {
        final int hi = Math.min(max, rolls.size());
        final int lo = Math.max(0, Math.min(min, hi));
        if (hi <= 0) {
            return new ArrayList<>();
        }
        final String question = lo == 0 ? "You may reroll up to " + hi + " of these dice. Choose the ones to reroll (or none)."
                : "Choose " + (lo == hi ? String.valueOf(lo) : lo + " to " + hi) + " of these dice to reroll.";
        return ask("dice to reroll", () -> pick("Reroll", question,
                labelled(rolls, RollDiceEffect.DieRollResult::toString, "k"), lo, hi), () -> first(rolls, lo));
    }

    @Override
    public RollDiceEffect.DieRollResult chooseRollToModify(List<RollDiceEffect.DieRollResult> rolls) {
        if (rolls.isEmpty()) {
            return null;
        }
        return askOne("a roll to modify", "Modify a roll", "You may choose a die roll to modify (or none).",
                labelled(rolls, RollDiceEffect.DieRollResult::toString, "k"), true, () -> null);
    }

    /** An ability that changes a die roll (a reroll, an added number, a replaced result), or none of them. */
    @Override
    public StaticAbility chooseAbilityToModifyWith(List<StaticAbility> abilities, String message) {
        if (abilities.isEmpty()) {
            return null;
        }
        return askOne("an ability for a die roll", "Die roll", (message == null ? "" : message + " ")
                        + "You may use one of these abilities on the die roll (or none).",
                labelled(abilities, st -> name(st.getHostCard()) + ": " + st, "k"), true, () -> null);
    }

    @Override
    public RollDiceEffect.DieRollResult chooseRollToSwap(List<RollDiceEffect.DieRollResult> rolls) {
        if (rolls.isEmpty()) {
            return null;
        }
        return askOne("a roll to swap", "Swap a roll", "You may choose a die roll to exchange with a creature's power "
                + "or toughness (or none).", labelled(rolls, RollDiceEffect.DieRollResult::toString, "k"), true, () -> null);
    }

    @Override
    public String chooseRollSwapValue(List<String> swapChoices, Integer currentResult, int power, int toughness) {
        if (swapChoices.isEmpty()) {
            return null;
        }
        return askOne("a swap", "Swap a roll", "Exchange the roll of " + currentResult + " with the creature's power ("
                        + power + ") or toughness (" + toughness + "), or neither.",
                labelled(swapChoices, s -> s, "k"), true, () -> null);
    }

    @Override
    public Object vote(SpellAbility sa, String prompt, List<Object> options, ListMultimap<Object, Player> votes,
                       Player forPlayer, boolean optional) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        final Player me = getPlayer();
        final Function<Object, String> label = o -> o instanceof SpellAbility a ? ChoiceLabels.mode(a)
                : o instanceof GameEntity e ? ChoiceLabels.entity(me, e, true).describe() : String.valueOf(o);
        final StringBuilder sofar = new StringBuilder();
        if (votes != null) {
            for (Object o : votes.keySet()) {
                sofar.append(sofar.length() == 0 ? " Votes so far: " : "; ").append(label.apply(o)).append(": ")
                        .append(votes.get(o).size());
            }
        }
        final String whose = forPlayer == null || me.equals(forPlayer) ? "your vote" : forPlayer.getName() + "'s vote";
        return askOne("a vote", "Vote" + about(sa), "Cast " + whose + about(sa) + "." + sofar
                        + (sofar.length() == 0 ? "" : "."),
                labelled(options, label, "v"), optional, () -> optional ? null : options.get(0));
    }

    // ---- the start of the game and between games -------------------------------------------------------

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        final Player me = getPlayer();
        final List<Player> players = new ArrayList<>(getGame().getPlayers());
        if (players.size() < 2) {
            return me;
        }
        final Player chosen = askOne("who plays first", "Who plays first",
                "You choose who plays first" + (isFirstGame ? "." : " this game (you lost the last one).")
                        + " The player who plays first skips their first draw.",
                labelled(players, p -> me.equals(p) ? "You (" + p.getName() + ")" : p.getName(), "p"), false, () -> me);
        return chosen == null ? me : chosen;
    }

    @Override
    public PlayerZone chooseStartingHand(List<PlayerZone> zones) {
        if (zones == null || zones.isEmpty()) {
            return null;
        }
        if (zones.size() == 1) {
            return zones.get(0);
        }
        return askOne("a starting hand", "Starting hand", "Choose the hand you start the game with; the others go back "
                        + "into your library.",
                labelled(zones, z -> {
                    final List<String> names = new ArrayList<>();
                    for (Card c : z.getCards()) {
                        names.add(ChoiceLabels.cardText(getPlayer(), c, true));
                    }
                    return "A hand of " + plural(names.size(), "card") + ": " + String.join("; ", names);
                }, "h"), false, () -> zones.get(0));
    }

    /** Not asked yet: null keeps the deck as it is. */
    @Override
    public List<PaperCard> sideboard(Deck deck, GameType gameType, String message) {
        return null;
    }

    /** Not asked yet: nothing won is added to the deck. */
    @Override
    public List<PaperCard> chooseCardsYouWonToAddToDeck(List<PaperCard> losses) {
        return new ArrayList<>();
    }

    // ---- notifications: nothing to decide, and nothing for the built-in AI's memory -----------------------

    /**
     * Something the game shows this player: the engine tells each controller, and it is not in the match log. The
     * player's memory keeps it, so the model reads it in its prompts.
     */
    protected abstract void shown(String what);

    /** Cards the game reveals to this player from {@code zone}; nothing to do by default. */
    protected void revealed(CardCollectionView cards, ZoneType zone) {
    }

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addMsgSuffix) {
        final Player me = getPlayer();
        final StringBuilder sb = new StringBuilder("Revealed to you");
        if (owner != null || zone != null) {
            sb.append(" from ").append(owner == null ? "the " : me.equals(owner) ? "your " : owner.getName() + "'s ")
                    .append(zone == null ? "cards" : zone.name().toLowerCase());
        }
        if (messagePrefix != null && !messagePrefix.isBlank()) {
            sb.append(" (").append(MessageUtil.formatMessage(messagePrefix.trim(), me, owner)).append(')');
        }
        if (cards == null || cards.isEmpty()) {
            sb.append(": no cards");
        } else {
            final List<String> texts = new ArrayList<>();
            for (Card c : cards) {
                texts.add(ChoiceLabels.cardText(me, c, true));
            }
            sb.append(": ").append(String.join("; ", texts));
        }
        shown(sb.toString());
        revealed(cards, zone);
        // the model sees revealed cards through the game state it is shown
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String messagePrefix, boolean addMsgSuffix) {
        final CardCollection found = new CardCollection();
        if (cards != null) {
            for (CardView view : cards) {
                final Card c = getGame().findByView(view);
                if (c != null) {
                    found.add(c);
                }
            }
        }
        reveal(found, zone, owner == null ? null : getGame().getPlayer(owner), messagePrefix, addMsgSuffix);
        // the model sees revealed cards through the game state it is shown
    }

    @Override
    public void notifyOfValue(SpellAbility saSource, GameObject realtedTarget, String value) {
        if (value == null || value.isBlank() || saSource != null && saSource.isManaAbility()) {
            return; // mana made is in the match log
        }
        shown("Announced" + about(saSource) + ": " + MessageUtil.formatNotificationMessage(saSource, getPlayer(), realtedTarget, value));
        // nothing to decide
    }

    @Override
    public void revealAnte(String message, Multimap<Player, PaperCard> removedAnteCards) {
        // nothing to decide
    }

    @Override
    public void revealAISkipCards(String message, Map<Player, Map<DeckSection, List<? extends PaperCard>>> deckCards) {
        // nothing to decide
    }

    @Override
    public void revealUnsupported(Map<Player, List<PaperCard>> unsupported) {
        // nothing to decide
    }
}
