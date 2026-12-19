package forge.llm.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;

import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.cost.CostPayment;
import forge.game.player.Player;
import forge.game.spellability.Spell;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;

/**
 * What an LLM seat may do, worked out from the game's rules alone. Nothing here calls Forge's AI: the lists of
 * playable abilities and targets come from the engine's own rules code, the same that checks a human's clicks.
 */
public final class Rules {
    private Rules() {
    }

    // ---- what could be played --------------------------------------------------------------------------

    /**
     * Every ability/spell the player could conceivably put forward at priority (hand, graveyard, the top of a
     * library, command zone, exile, battlefield), with alternative costs listed as separate abilities and identical
     * cards in hand listed once. Not yet filtered for legality. Optional costs (kicker and the like) are not
     * expanded here: they are asked when the spell is cast.
     */
    public static List<SpellAbility> candidateAbilities(Player player) {
        final List<SpellAbility> out = new ArrayList<>();
        for (Card c : availableCards(player)) {
            final Multimap<SpellAbility, SpellAbility> unhiddenAltCost = ArrayListMultimap.create();
            final List<SpellAbility> possible = c.getAllPossibleAbilities(player, false, unhiddenAltCost);
            for (SpellAbility sa : unhiddenAltCost.keySet()) {
                if (possible.contains(sa)) {
                    possible.removeAll(unhiddenAltCost.get(sa)); // the plain version covers it
                }
            }
            for (SpellAbility sa : possible) {
                sa.setActivatingPlayer(player);
                for (SpellAbility withAdditional : GameActionUtil.getAdditionalCostSpell(sa)) {
                    withAdditional.setActivatingPlayer(player);
                    out.add(withAdditional);
                    for (SpellAbility alt : GameActionUtil.getAlternativeCosts(withAdditional, player, false)) {
                        alt.setActivatingPlayer(player);
                        out.add(alt);
                    }
                }
            }
        }
        return out;
    }

    private static CardCollection availableCards(Player player) {
        final Game game = player.getGame();
        final CardCollection all = new CardCollection();
        for (Card c : player.getCardsIn(ZoneType.Hand)) {
            boolean seen = false;
            if (!c.hasPerpetual()) {
                for (Card d : all) {
                    if (d.getOwner().equals(c.getOwner()) && d.getName().equals(c.getName())) {
                        seen = true;
                        break;
                    }
                }
            }
            if (!seen) {
                all.add(c);
            }
        }
        all.addAll(player.getCardsIn(ZoneType.Graveyard));
        for (Player p : game.getPlayers()) {
            if (!p.getCardsIn(ZoneType.Library).isEmpty()) {
                all.add(p.getCardsIn(ZoneType.Library).get(0));
            }
        }
        for (Card c : player.getCardsIn(ZoneType.Command)) {
            if (!c.isImmutable() || c.isEmblem() || "Planar Dice".equals(c.getName())) {
                all.add(c);
            }
        }
        all.addAll(game.getCardsIn(ZoneType.Exile));
        all.addAll(game.getCardsIn(ZoneType.Battlefield));
        return all;
    }

    /**
     * Runs {@code body} with the spell in the same "being considered for casting" state the AI uses
     * (alternate host for the cast, cast-SA pointer set), then restores it. Cost adjustments and target
     * checks of some cards depend on this state.
     *
     * @return the body's result, or null if the spell cannot be cast from where it is
     */
    public static <T> T withCastContext(SpellAbility sa, Supplier<T> body) {
        final Card host = sa.getHostCard();
        if (sa instanceof Spell sp) {
            Card altHost = sp.canPlayFromHost();
            if (altHost == null) {
                return null;
            }
            if (host != altHost) {
                sa.setHostCard(altHost);
            }
            altHost.setCastSA(sa);
        }
        try {
            return body.get();
        } finally {
            if (sa.getHostCard() != host) {
                sa.setHostCard(host);
            }
            if (sa.isSpell()) {
                host.setCastSA(null);
            }
        }
    }

    /**
     * Pure engine legality of timing + zone + restrictions (no AI opinion), and the bans other cards put on it
     * ("can't cast more than one spell each turn", "activated abilities of artifacts can't be activated"). The engine
     * checks those bans apart from the ability's own rules, when the ability is played; an action listed without that
     * check is one the engine then refuses.
     */
    public static boolean canPlayNow(SpellAbility sa) {
        if (sa instanceof Spell sp ? sp.canPlayFromHost() == null : !sa.canPlay()) {
            return false;
        }
        return allowedByOtherCards(sa, sa.getActivatingPlayer());
    }

    /** False if a static ability of some card forbids this player to cast or activate it now. */
    public static boolean allowedByOtherCards(SpellAbility sa, Player player) {
        return player == null || sa.isLandAbility() || sa.checkRestrictions(player);
    }

    /** Whether the player looks able to pay the ability's mana cost now (see {@link ManaPlanner#canPay}). */
    public static boolean canPayMana(SpellAbility sa, Player player) {
        return ManaPlanner.canPay(sa, player);
    }

    public static boolean canPayAdditionalCosts(SpellAbility sa, Player player) {
        return CostPayment.canPayAdditionalCosts(sa.getPayCosts(), sa, false, player);
    }

    // ---- targets ---------------------------------------------------------------------------------------

    /**
     * Clears targets and a leftover X on every ability in the chain. Abilities are long-lived objects that
     * earlier AI evaluations (ours or anybody's) may have left targets and X values on, which would hide
     * legal candidates and corrupt the next play.
     */
    public static void resetChoices(SpellAbility sa) {
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            part.resetTargets();
        }
        sa.getRootAbility().setXManaCostPaid(null);
        sa.setSkip(false); // set by a failed earlier attempt; AI helper code bails out on skipped abilities
    }

    /** Does a targeting ability have at least one legal target right now? */
    public static boolean hasAnyTarget(SpellAbility sa) {
        final TargetRestrictions tr = sa.getTargetRestrictions();
        if (!targetsStack(tr)) {
            return tr.hasCandidates(sa);
        }
        // hasCandidates() answers "yes" for anything that may target the stack, whether or not the stack
        // holds a legal target, so for those we enumerate ourselves.
        return !targetCandidates(sa).isEmpty();
    }

    /** Every legal single target of a targeting ability, including spells/abilities on the stack. */
    public static List<GameObject> targetCandidates(SpellAbility sa) {
        final TargetRestrictions tr = sa.getTargetRestrictions();
        final List<GameObject> out = new ArrayList<>();
        if (!targetsStack(tr)) {
            out.addAll(tr.getAllCandidates(sa));
            return out;
        }
        final Game game = sa.getActivatingPlayer().getGame();
        for (SpellAbilityStackInstance si : game.getStack()) {
            if (sa.canTargetSpellAbility(si.getSpellAbility())) {
                out.add(si.getSpellAbility());
            }
        }
        out.addAll(tr.getAllCandidates(sa, true)); // players
        for (ZoneType zone : tr.getZone()) {
            if (zone == ZoneType.Stack) {
                continue; // the spells themselves, covered through their stack instances above
            }
            for (Card c : game.getCardsIn(zone)) {
                if (sa.canTarget(c)) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    private static boolean targetsStack(TargetRestrictions tr) {
        return tr.getZone().contains(ZoneType.Stack);
    }

    public static boolean canTarget(SpellAbility sa, GameObject target) {
        if (target instanceof GameEntity entity) {
            return sa.canTarget(entity);
        }
        if (target instanceof SpellAbility spell) {
            return sa.canTargetSpellAbility(spell);
        }
        return false;
    }

}
