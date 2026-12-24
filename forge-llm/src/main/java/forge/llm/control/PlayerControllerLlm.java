package forge.llm.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.common.eventbus.Subscribe;

import forge.LobbyPlayer;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameStage;
import forge.game.GameActionUtil;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.combat.AttackConstraints;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostDecisionMakerBase;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPartWithList;
import forge.game.cost.CostPayment;
import forge.game.event.GameEventTurnBegan;
import forge.game.event.GameEventTurnEnded;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.AbilityStatic;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.gui.interfaces.IGuiGame;
import forge.item.PaperCard;
import forge.llm.action.ActionSet;
import forge.llm.action.AttackAction;
import forge.llm.action.BlockAction;
import forge.llm.action.CombatMath;
import forge.llm.action.ChoiceOption;
import forge.llm.action.CombatActionEnumerator;
import forge.llm.action.GameAction.TargetKind;
import forge.llm.action.GameAction;
import forge.llm.action.PassAction;
import forge.llm.action.PriorityAction;
import forge.llm.action.PriorityActionEnumerator;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.ContextOverflowException;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.DecisionContext;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.PermanentModelException;
import forge.llm.agent.PlanRequest;
import forge.llm.bridge.ManaPlanner.ManaOption;
import forge.llm.bridge.ManaPlanner;
import forge.llm.bridge.Rules;
import forge.llm.context.ContextManager;
import forge.llm.context.Memory;
import forge.llm.context.SessionState;
import forge.llm.prompt.PromptBuilder;
import forge.player.PlayerControllerHuman;
import forge.util.ITriggerEvent;
import forge.util.MyRandom;
import forge.util.collect.FCollectionView;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.tinylog.Logger;

/**
 * A player controller that hands every decision to a {@link DecisionAgent}: priority, attacks, blocks, combat damage,
 * and every question the engine asks while a spell or ability is played (through the engine's own
 * {@link PlaySpellAbility}, as for a human) or resolves. Forge's built-in AI decides nothing: the controller extends
 * the AI's controller only because other parts of Forge expect a computer seat to be one, and overrides every
 * decision method.
 *
 * Any trouble (agent exception or timeout, repeated invalid answers) gives a fixed rules-legal default, so a
 * misbehaving model can slow a game down but never wedge it.
 */
public class PlayerControllerLlm extends AnsweringController {
    private static final int MAX_REPLANS = 5;
    /** An action that fails this often in one turn is not offered again that turn. */
    private static final int MAX_FAILURES_PER_TURN = 2;

    private final DecisionAgent agent;
    private final LlmPlayerConfig cfg;
    private final LlmStats stats;
    private final ContextManager ctx;
    private final PromptBuilder prompts;
    private final PriorityActionEnumerator priorityEnum = new PriorityActionEnumerator();
    private final CombatActionEnumerator combatEnum = new CombatActionEnumerator();

    /** Actions that failed to execute in the current window; not offered again until the window changes. */
    private final Set<String> failedKeys = new HashSet<>();
    /** How often each action failed this turn. */
    private final Map<String, Integer> failuresThisTurn = new HashMap<>();
    private String failureWindow = "";
    private PriorityAction lastChosen;

    private int consultationsThisTurn;
    /** True while the question being asked is one for the strongest model (see {@link LlmPlayerConfig#strategistXFrom}). */
    private boolean strategistFirst;
    private boolean myTurnActive;
    /** Set when the turn's end event has been handled; the end event can fire twice if cleanup repeats. */
    private boolean turnClosed;

    /** The thread the engine plays the game on; questions asked on any other thread (AI evaluation) go to the AI. */
    private volatile Thread gameThread;
    /** The ability being played for the agent's priority action, while it is put on the stack. */
    private SpellAbility playing;

    public PlayerControllerLlm(Game game, Player p, LobbyPlayer lp, DecisionAgent agent, LlmPlayerConfig cfg,
                               LlmStats stats) {
        super(game, p, lp);
        this.agent = agent;
        this.cfg = cfg;
        this.stats = stats;
        this.ctx = new ContextManager(p.getName(), agent);
        this.prompts = new PromptBuilder(cfg.maxLogLines);
        game.subscribeToEvents(new TurnLifecycle());
        game.subscribeToEvents(new StackWatch());
        game.subscribeToEvents(new ZoneWatch());
        prompts.shownCards(shownCards);
        cfg.log.beginGame(game);
    }

    public ContextManager context() {
        return ctx;
    }

    /**
     * What the seat remembers, with the plans of its teammates that are model seats too: teammates may talk their play
     * through, and the plan is what each of these seats has to say about its own cards.
     */
    private Memory memory() {
        final List<Memory.TeamPlans> team = new ArrayList<>();
        for (Player mate : player.getTeamMates(false)) {
            if (mate.getController() instanceof PlayerControllerLlm seat && seat != this && mate.equals(seat.getPlayer())) {
                final Memory theirs = seat.ctx.memory();
                team.add(new Memory.TeamPlans(mate.getName(), theirs.gamePlan(), theirs.turnPlan(), theirs.lastTurnPlan(), theirs.responsePlan()));
            }
        }
        return team.isEmpty() ? ctx.memory() : ctx.memory().withTeam(team);
    }

    // ---- turn lifecycle (memory) -----------------------------------------------------------------------

    /** Reacts to turn boundaries: the notes of a turn become the memory of the next. */
    public final class TurnLifecycle {
        @Subscribe
        public void onGameOutcome(forge.game.event.GameEventGameOutcome event) {
            cfg.log.endGame(getGame());
        }

        @Subscribe
        public void onTurnBegan(GameEventTurnBegan event) {
            consultationsThisTurn = 0;
            turnClosed = false;
            failuresThisTurn.clear();
            myTurnActive = takesTheTurnOf(event.turnOwner().getId());
            if (myTurnActive) {
                guarded("begin own turn", ctx::onOwnTurnBegan);
            }
        }

        @Subscribe
        public void onTurnEnded(GameEventTurnEnded event) {
            if (turnClosed) {
                return; // cleanup repeated (CR 514.3a) and the event fired again
            }
            turnClosed = true;
            if (myTurnActive) {
                guarded("end own turn", ctx::onOwnTurnEnded);
                myTurnActive = false;
            } else {
                guarded("close response session", ctx::onOtherTurnEnded);
            }
        }
    }

    /** True if the turn of the player with this id is this seat's too: its own, or its team's where teams share their turns. */
    private boolean takesTheTurnOf(int turnOwnerId) {
        for (Player p : getGame().getPlayers()) {
            if (p.getId() == turnOwnerId) {
                return player.sharesTeamWith(p);
            }
        }
        return turnOwnerId == player.getId();
    }

    private final forge.llm.state.ShownCards shownCards = new forge.llm.state.ShownCards();

    /** A card changed zones: where a card the seat has seen went when it left the public zones. */
    public final class ZoneWatch {
        @Subscribe
        public void onZoneChange(forge.game.event.GameEventCardChangeZone event) {
            guarded("note a card leaving sight", () -> {
                if (event.card() != null) {
                    shownCards.moved(event.card().getId(), event.from() == null ? null : event.from().zoneType(),
                            event.to() == null ? null : event.to().zoneType(), getGame().getPhaseHandler().getTurn());
                }
            });
        }
    }

    @Override
    protected void revealed(forge.game.card.CardCollectionView cards, ZoneType zone) {
        guarded("note revealed cards", () -> shownCards.revealed(player, cards, zone));
    }

    /** The cards the seat's opponents have shown so far. */
    public forge.llm.state.ShownCards shownCards() {
        return shownCards;
    }

    /** A spell or ability went on the stack: copies are noted while the game still knows them as copies. */
    public final class StackWatch {
        @Subscribe
        public void onPutOnTheStack(forge.game.event.GameEventSpellAbilityCast event) {
            guarded("note spell copies", () -> forge.llm.state.MatchLogView.noteCopiesOnTheStack(getGame()));
        }
    }

    /** One entry in the game's event log, for this seat. */
    private void log(String kind, Object... keyValues) {
        cfg.log.write(kind, player.getName(), keyValues);
    }

    private void guarded(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: failed to {}", player.getName(), what);
        }
    }

    // ---- priority ---------------------------------------------------------------------------------------

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        noteGameThread();
        // with priority nothing is half-resolved: what is face up on the table now has been shown to every player
        guarded("look at the table", () -> shownCards.look(player));
        try {
            return choosePriorityAction(0);
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: the priority decision failed; passing", player.getName());
            stats.defaults.incrementAndGet();
            log("default", "what", "priority", "answer", "pass", "error", String.valueOf(e));
            return null;
        }
    }

    private static String stackTopLabel(Game game) {
        final SpellAbility top = game.getStack().peekAbility();
        return top == null || top.getHostCard() == null ? "the top item" : PriorityActionEnumerator.cardLabel(top.getHostCard());
    }

    private List<SpellAbility> choosePriorityAction(int replans) {
        final Game game = getGame();
        final PhaseHandler ph = game.getPhaseHandler();
        lastChosen = null;
        if (turnClosed) {
            return null; // a repeated cleanup step: the turn is written up
        }
        final boolean ownTurn = ph.isPlayerTurn(player);
        refreshFailureWindow(game);

        // Hard logic first: if the engine says there is nothing legal to do, nobody needs to be asked.
        final ActionSet set = priorityEnum.enumerate(player, excludedKeys());
        if (set.isEmpty()) {
            stats.autoPassedNoActions.incrementAndGet();
            log("auto-pass", "reason", "nothing legal to do");
            return null;
        }

        final boolean stackEmpty = game.getStack().isEmpty();
        final boolean topMine = !stackEmpty && player.equals(game.getStack().peekAbility().getActivatingPlayer());
        final PriorityGate.Verdict verdict = PriorityGate.evaluate(
                new PriorityGate.Situation(ownTurn, ph.getPhase(), stackEmpty, topMine, consultationsThisTurn), cfg);
        if (!verdict.consult()) {
            stats.autoPassedByGate.incrementAndGet();
            log("auto-pass", "reason", verdict.reason(), "legalActions", set.actions().size() - 1);
            return null;
        }

        final String headline = topMine
                ? "Your own spell or ability (" + stackTopLabel(game) + ") is on top of the stack. Pass (id 0) to let it resolve;"
                        + " choose another action only if acting before it resolves gains you something. Choose ONE action."
                : ownTurn
                ? "You have priority. Choose ONE action (id 0 passes)."
                : PromptBuilder.teammatesTurn(player)
                ? "Your teammate " + ph.getPlayerTurn().getName() + "'s turn: you have priority and could act. Choose ONE action (id 0 passes)."
                : "An opponent's turn: you have priority and could respond. Choose ONE action (id 0 passes).";
        final AgentChoice choice = consult(DecisionKind.PRIORITY, set, headline, c -> validateSingle(set, c));
        if (choice == null) {
            stats.defaults.incrementAndGet();
            log("default", "what", "priority", "answer", "pass");
            record(ownTurn, ph, "passed (no answer from the model)", "");
            return null;
        }

        final GameAction action = set.byId(choice.actionIds().get(0));
        if (action instanceof PassAction) {
            record(ownTurn, ph, null, choice.reasoning());
            return null;
        }

        final PriorityAction chosen = (PriorityAction) action;
        final SpellAbility sa = chosen.spellAbility();
        sa.setActivatingPlayer(player);
        Rules.resetChoices(sa); // targets/X may be left over from an earlier look at this long-lived object
        if (chosen.target() != null && !(sa.usesTargeting() && Rules.canTarget(sa, chosen.target()))) {
            Logger.warn("LLM player {}: '{}' can no longer target what was chosen", player.getName(), chosen.describe());
            log("not-played", "action", chosen.describe(), "reason", "the chosen target is no longer legal");
            markFailed(chosen);
            return replans < MAX_REPLANS ? choosePriorityAction(replans + 1) : null;
        }
        record(ownTurn, ph, chosen.describe(), choice.reasoning());
        lastChosen = chosen;
        return List.of(sa);
    }

    /**
     * Plays the chosen ability the way the engine plays a human's: {@link PlaySpellAbility} asks this controller for
     * the alternative and optional costs, modes, X, targets, the other costs and the mana, and each question goes to
     * the model. Success is judged by whether anything actually happened.
     */
    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        final PriorityAction chosen = lastChosen;
        lastChosen = null;
        if (chosen == null) {
            return PlaySpellAbility.playSpellAbility(this, player, sa);
        }
        final long before = signature(chosen.host());
        final int stackBefore = getGame().getStack().size();
        final int landsBefore = player.getLandsPlayedThisTurn();
        playing = sa;
        chosenTarget = chosen.target();
        boolean engineSaysPlayed = false;
        try {
            engineSaysPlayed = PlaySpellAbility.playSpellAbility(this, player, sa);
        } finally {
            playing = null;
            chosenTarget = null;
        }
        // an action that uses no stack (rolling the planar die) may leave nothing to see: the engine's word is all there is
        if (sa instanceof AbilityStatic ? engineSaysPlayed : wasPlayed(sa, chosen, before, stackBefore, landsBefore)) {
            log("played", "action", chosen.describe());
            return true;
        }
        Logger.warn("LLM player {}: the engine did not play '{}'", player.getName(), chosen.describe());
        log("not-played", "action", chosen.describe(), "reason", "the engine did not play it (a cost or target could not be completed, or a choice was declined)");
        sa.setSkip(false);
        markFailed(chosen);
        return false;
    }

    // triggered abilities and abilities that effects play

    @Override
    public boolean playTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        return PlaySpellAbility.playSpellAbilityNoStack(this, player, wrapperAbility, false);
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        return PlaySpellAbility.playSpellAbility(this, player, tgtSA);
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean canSetupTargets) {
        PlaySpellAbility.playSpellAbilityNoStack(this, player, effectSA, !canSetupTargets);
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (activePlayerSAs == null || activePlayerSAs.size() < 2) {
            return activePlayerSAs;
        }
        return ask("the order of triggered abilities", () -> {
            final List<ChoiceOption<SpellAbility>> options = new ArrayList<>();
            for (int i = 0; i < activePlayerSAs.size(); i++) {
                final SpellAbility sa = activePlayerSAs.get(i);
                final Player whose = sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : sa.getHostCard().getController();
                options.add(ChoiceLabels.plain(sa, PriorityActionEnumerator.subject(sa)
                        + (player.equals(whose) ? "" : " (your teammate " + whose.getName() + "'s)") + ": " + ChoiceLabels.mode(sa), "t" + i));
            }
            return pick("Order of your triggered abilities",
                    (player.getSharedTeam().size() > 1 ? "Several abilities of your team" : "Several of your abilities")
                            + " go on the stack at once. List all of them in the order they go on the stack:"
                            + " the first id resolves first (it is put on the stack last).", options, options.size(), options.size());
        }, () -> activePlayerSAs);
    }

    /** As the engine does for a human: order the abilities, then put them on the stack so the first listed resolves first. */
    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        final List<SpellAbility> ordered = orderSimultaneousSa(activePlayerSAs);
        for (int i = ordered.size() - 1; i >= 0; i--) {
            final SpellAbility next = ordered.get(i);
            if (playedByTeammate(next)) {
                continue; // the team's triggers come in one order (CR 805.7), and each stays its controller's to play
            }
            if (next.isTrigger() && !next.isCopied()) {
                PlaySpellAbility.playSpellAbility(this, player, next);
            } else {
                if (next.isCopied()) {
                    if (next.isSpell()) {
                        if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                            next.setHostCard(player.getGame().getAction().moveToStack(next.getHostCard(), next));
                        } else {
                            player.getGame().getStackZone().add(next.getHostCard());
                        }
                    }
                    if (next.isMayChooseNewTargets()) {
                        next.setupNewTargets(player);
                    }
                }
                player.getGame().getStack().add(next);
            }
        }
    }


    /**
     * Lands count when the land drop was used; spells and activated abilities only when they reached the stack
     * (a spell whose casting fails midway can already have left the hand without ever being cast, so a changed
     * fingerprint alone is not proof). Anything else (special actions that do not use the stack) is judged by
     * the fingerprint.
     */
    private boolean wasPlayed(SpellAbility sa, PriorityAction chosen, long signatureBefore, int stackBefore, int landsBefore) {
        if (sa.isLandAbility()) {
            return player.getLandsPlayedThisTurn() > landsBefore;
        }
        if (sa.isSpell() || sa.isActivatedAbility()) {
            return getGame().getStack().size() > stackBefore;
        }
        return signature(chosen.host()) != signatureBefore;
    }

    /** Cheap fingerprint of the things playing a special action changes. */
    private long signature(Card host) {
        final Game game = getGame();
        long h = game.getStack().size();
        h = h * 31 + player.getLandsPlayedThisTurn();
        h = h * 31 + (host.getZone() == null ? -1 : host.getZone().getZoneType().ordinal());
        h = h * 31 + (host.isTapped() ? 1 : 0);
        h = h * 31 + player.getCardsIn(ZoneType.Hand).size();
        int tapped = 0;
        for (Card c : player.getCardsIn(ZoneType.Battlefield)) {
            if (c.isTapped()) {
                tapped++;
            }
        }
        h = h * 31 + tapped;
        return h;
    }

    private void markFailed(PriorityAction action) {
        failedKeys.add(action.key());
        failuresThisTurn.merge(action.key(), 1, Integer::sum);
        stats.failedExecutions.incrementAndGet();
    }

    private Set<String> excludedKeys() {
        final Set<String> excluded = new HashSet<>(failedKeys);
        failuresThisTurn.forEach((key, n) -> {
            if (n >= MAX_FAILURES_PER_TURN) {
                excluded.add(key);
            }
        });
        return excluded;
    }

    private void refreshFailureWindow(Game game) {
        final String window = game.getPhaseHandler().getTurn() + "|" + game.getPhaseHandler().getPhase() + "|"
                + game.getStack().size();
        if (!window.equals(failureWindow)) {
            failureWindow = window;
            failedKeys.clear();
        }
    }

    /**
     * An empty answer to "you have priority" can only mean a pass, and is read as one. Refusing it had the question
     * put again one model up, which then answered the same pass.
     */
    private static AgentChoice emptyMeansPass(DecisionKind kind, ActionSet set, AgentChoice choice) {
        final boolean emptyPriorityAnswer = kind == DecisionKind.PRIORITY && choice != null && choice.actionIds().isEmpty();
        return emptyPriorityAnswer && set.byId(0) instanceof PassAction ? AgentChoice.pass(choice.reasoning()) : choice;
    }

    private static String validateSingle(ActionSet set, AgentChoice choice) {
        if (choice.actionIds().size() != 1) {
            return "Choose exactly one id (or PASS).";
        }
        int id = choice.actionIds().get(0);
        return set.byId(id) == null ? "Id " + id + " is not in the list of available actions." : null;
    }

    // ---- combat -----------------------------------------------------------------------------------------

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        noteGameThread();
        if (attacker.equals(player)) {
            try {
                if (declareAttackersWithAgent(combat)) {
                    return;
                }
            } catch (RuntimeException | StackOverflowError e) {
                Logger.warn(e, "LLM player {}: the attack declaration failed; using the default", player.getName());
            }
            stats.defaults.incrementAndGet();
            log("default", "what", "attacks", "answer", "no attack (or every creature that must attack)");
        }
        defaultAttacks(attacker, combat);
    }

    /**
     * The fixed default when the model gave no attack (or declares for another player it controls): no attack, or,
     * where some creature must attack, every creature that can attacks the first defender it can.
     */
    private static void defaultAttacks(Player attacker, Combat combat) {
        withdrawAttackers(attacker, combat);
        if (ownAttackIsLegal(attacker, combat)) {
            return;
        }
        for (Card c : attacker.getCreaturesInPlay()) {
            for (GameEntity defender : combat.getDefenders()) {
                if (CombatUtil.canAttack(c, defender)) {
                    combat.addAttacker(c, defender);
                    break;
                }
            }
        }
        if (!ownAttackIsLegal(attacker, combat)) {
            withdrawAttackers(attacker, combat);
        }
    }

    /** Takes {@code attacker}'s creatures out of the attack. A teammate's part of a team's one attack stays (CR 805.10b). */
    private static void withdrawAttackers(Player attacker, Combat combat) {
        for (Card own : CardLists.filterControlledBy(combat.getAttackers(), attacker)) {
            combat.removeFromCombat(own);
        }
    }

    /**
     * True if the attack is legal as far as {@code attacker}'s creatures go. In a team that attacks together each
     * player declares in turn, so an attack that is not legal yet is judged with the teammates' creatures that are not
     * in it attacking as the rules require of them: what a teammate still has to declare is not this player's fault.
     */
    private static boolean ownAttackIsLegal(Player attacker, Combat combat) {
        if (CombatUtil.validateAttackers(combat)) {
            return true;
        }
        if (attacker.getSharedTeam().size() < 2) {
            return false;
        }
        final AttackConstraints constraints = combat.getAttackConstraints();
        final Pair<Map<Card, GameEntity>, Integer> best = constraints.getLegalAttackers();
        final Map<Card, GameEntity> attack = new HashMap<>(combat.getAttackersAndDefenders());
        best.getLeft().forEach((creature, defender) -> {
            if (!attacker.equals(creature.getController())) {
                attack.putIfAbsent(creature, defender);
            }
        });
        final int violations = constraints.countViolations(attack);
        return violations != -1 && violations <= best.getRight();
    }

    private boolean declareAttackersWithAgent(Combat combat) {
        final ActionSet set = combatEnum.attacks(player, combat);
        if (set.isEmpty()) {
            return true; // nothing is able to attack: nothing to ask
        }
        if (consultationsThisTurn >= cfg.maxConsultationsPerTurn) {
            return false;
        }
        final Set<Card> forced = new HashSet<>();
        for (GameAction a : set.actions()) {
            if (((AttackAction) a).mustAttack()) {
                forced.add(((AttackAction) a).attacker());
            }
        }
        final String headline = forced.isEmpty()
                ? "Declare attackers. Choose any number of the 'Attack' options below (at most one per creature), "
                        + "or NONE to not attack. Creatures you leave out stay home as potential blockers."
                : "Declare attackers. " + plural(forced.size(), "creature") + " must attack this turn (marked below): choose an 'Attack' option"
                        + " for each of them, and any other attacks you want (at most one per creature). NONE is not allowed."
                        + " The other creatures you leave out stay home as potential blockers.";
        final AgentChoice choice = consult(DecisionKind.ATTACK, set, headline, c -> applyAttacks(set, c, combat));
        if (choice == null) {
            return false;
        }
        record(true, getGame().getPhaseHandler(), "Declared attackers: " + describeAll(set, choice), choice.reasoning());
        return true;
    }

    /** Applies the chosen attacks to the combat; returns a problem description if they are not acceptable. */
    private String applyAttacks(ActionSet set, AgentChoice choice, Combat combat) {
        final String problem = validateIds(set, choice);
        if (problem != null) {
            return problem;
        }
        final Set<Card> seen = new HashSet<>();
        final List<AttackAction> attacks = new ArrayList<>();
        for (int id : choice.actionIds()) {
            AttackAction a = (AttackAction) set.byId(id);
            if (!seen.add(a.attacker())) {
                return a.attacker().getName() + " (#" + a.attacker().getId() + ") is attacking more than once.";
            }
            attacks.add(a);
        }
        withdrawAttackers(player, combat);
        for (AttackAction a : attacks) {
            combat.addAttacker(a.attacker(), a.defender());
        }
        if (!ownAttackIsLegal(player, combat)) {
            withdrawAttackers(player, combat);
            final List<String> leftOut = new ArrayList<>();
            for (GameAction a : set.actions()) {
                final AttackAction atk = (AttackAction) a;
                final String name = atk.attacker().getName() + " (#" + atk.attacker().getId() + ")";
                if (atk.mustAttack() && !seen.contains(atk.attacker()) && !leftOut.contains(name)) {
                    leftOut.add(name);
                }
            }
            final List<String> misdirected = new ArrayList<>();
            for (AttackAction a : attacks) {
                if (!a.meetsRequirement()) {
                    misdirected.add(a.attacker().getName() + " (#" + a.attacker().getId() + ") must attack " + a.owed()
                            + " this turn if it can: choose that option for it");
                }
            }
            if (leftOut.isEmpty() && !misdirected.isEmpty()) {
                return String.join("; ", misdirected) + ".";
            }
            return leftOut.isEmpty() ? "That attack declaration breaks a rule" + (player.getSharedTeam().size() > 1
                    ? " (together with the attackers your teammate has declared)." : ".")
                    : String.join(", ", leftOut) + " must attack this turn and was left out.";
        }
        return null;
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        noteGameThread();
        if (defender.equals(player)) {
            try {
                if (declareBlockersWithAgent(combat)) {
                    return;
                }
            } catch (RuntimeException | StackOverflowError e) {
                Logger.warn(e, "LLM player {}: the block declaration failed; not blocking", player.getName());
            }
            stats.defaults.incrementAndGet();
            log("default", "what", "blocks", "answer", "no blocks");
        }
        for (Card creature : defender.getCreaturesInPlay()) {
            combat.undoBlockingAssignment(creature); // the fixed default: no blocks
        }
    }

    /** The combat whose blocks this seat was last asked for, and how often: a team's block can be declared again (CR 805.10d). */
    private Combat blocksAskedFor;
    private int blockDeclarations;
    /** After this many declarations in one combat, a seat whose team's block is still illegal withdraws its own. */
    private static final int MAX_BLOCK_DECLARATIONS = 3;

    private boolean declareBlockersWithAgent(Combat combat) {
        blockDeclarations = combat == blocksAskedFor ? blockDeclarations + 1 : 1;
        blocksAskedFor = combat;
        undoAllBlocks(combat); // a block declared again replaces the first one
        final ActionSet set = combatEnum.blocks(player, combat);
        if (set.isEmpty()) {
            return true; // nothing is able to block: nothing to ask
        }
        if (consultationsThisTurn >= cfg.maxConsultationsPerTurn) {
            return false;
        }
        if (blockDeclarations > MAX_BLOCK_DECLARATIONS) {
            // the team keeps declaring a block the rules refuse: this seat stays out of it, so the game goes on
            log("default", "what", "blocks", "answer", "no blocks (the team's block was refused " + MAX_BLOCK_DECLARATIONS + " times)");
            stats.defaults.incrementAndGet();
            return true;
        }
        final AgentChoice choice = consult(DecisionKind.BLOCK, set,
                "Declare blockers. Choose any number of the 'Block' options below (each of your creatures blocks "
                        + "at most one attacker; several creatures may gang-block one attacker), or NONE to not block."
                        + ifNothingBlocks(combat),
                c -> applyBlocks(set, c, combat));
        if (choice == null) {
            undoAllBlocks(combat);
            return false;
        }
        record(false, getGame().getPhaseHandler(), "Declared blockers: " + describeAll(set, choice), choice.reasoning());
        return true;
    }

    private String applyBlocks(ActionSet set, AgentChoice choice, Combat combat) {
        final String problem = validateIds(set, choice);
        if (problem != null) {
            return problem;
        }
        final Set<Card> usedBlockers = new HashSet<>();
        final List<BlockAction> blocks = new ArrayList<>();
        for (int id : choice.actionIds()) {
            BlockAction b = (BlockAction) set.byId(id);
            if (!usedBlockers.add(b.blocker())) {
                return b.blocker().getName() + " (#" + b.blocker().getId() + ") is blocking more than once.";
            }
            blocks.add(b);
        }
        // Add one at a time against the combat as it stands, so limits that depend on the other blocks
        // (e.g. "no more than one creature can block each combat") are enforced.
        final List<BlockAction> added = new ArrayList<>();
        for (BlockAction b : blocks) {
            if (!CombatUtil.canBlock(b.blocker(), combat) || !CombatUtil.canBlock(b.attacker(), b.blocker(), combat)) {
                undo(combat, added);
                return b.describe() + " is not allowed together with the other blocks you chose.";
            }
            combat.addBlocker(b.attacker(), b.blocker());
            added.add(b);
        }
        final String error = CombatUtil.validateBlocks(combat, player);
        if (error != null && !error.isEmpty()) {
            undo(combat, added);
            return "That block declaration breaks a rule: " + error;
        }
        return null;
    }

    /**
     * What the attack deals if nothing blocks, for the block question. Arithmetic is the one thing the seat is given
     * beyond the rules and the state of the game - a calculator; what to do with the figures is the model's call.
     */
    private String ifNothingBlocks(Combat combat) {
        final int life = player.getLife();
        final int after = life - CombatMath.damageTo(player, combat);
        final boolean team = player.getSharedTeam().size() > 1;
        return (team ? " Your team blocks together: you choose for your own creatures, and blocks your teammate has declared"
                + " are in the combat shown above. If you block nothing, the attackers deal " + (life - after)
                + " combat damage to your team: its life goes from " + life + " to " + after + (after <= 0 ? ", and your team loses the game." : ".")
                : " If you block nothing, the attackers deal " + (life - after) + " combat damage to you: your life goes from "
                + life + " to " + after + (after <= 0 ? ", and you lose the game." : "."))
                + " After each option is what happens if that creature blocks that attacker alone. These figures are plain"
                + " arithmetic of power, toughness, damage already marked, first strike, double strike, deathtouch, trample"
                + " and indestructible; other effects are not counted.";
    }

    private static void undo(Combat combat, List<BlockAction> added) {
        for (BlockAction b : added) {
            combat.removeBlockAssignment(b.attacker(), b.blocker());
        }
    }

    private void undoAllBlocks(Combat combat) {
        for (Card creature : player.getCreaturesInPlay()) {
            combat.undoBlockingAssignment(creature);
        }
    }

    private static String validateIds(ActionSet set, AgentChoice choice) {
        for (int id : choice.actionIds()) {
            if (set.byId(id) == null) {
                return "Id " + id + " is not in the list of available actions.";
            }
        }
        return null;
    }

    private static String describeAll(ActionSet set, AgentChoice choice) {
        final StringBuilder what = new StringBuilder();
        for (int id : choice.actionIds()) {
            what.append(what.length() == 0 ? "" : "; ").append(set.byId(id).describe());
        }
        return what.length() == 0 ? "none" : what.toString();
    }

    // ---- targets, X, optional costs -------------------------------------------------------------------

    /** The target the model named with its priority action; used for the first targeting part of that ability. */
    private GameObject chosenTarget;

    @Override
    public boolean chooseTargetsFor(SpellAbility part) {
        return chooseTargets(part, null, null, false);
    }

    @Override
    public TargetChoices chooseNewTargetsFor(SpellAbility ability, Predicate<GameObject> filter, boolean optional) {
        final SpellAbility sa = ability.isWrapper() ? ((WrappedAbility) ability).getWrappedAbility() : ability;
        if (!sa.usesTargeting()) {
            return null;
        }
        final TargetChoices old = sa.getTargets();
        if (optional) {
            final Boolean change = ask("new targets", () -> yesNo("New targets" + about(sa),
                    "You may choose new targets for " + PriorityActionEnumerator.subject(sa) + " (now: " + old + ").",
                    "Choose new targets", "Keep the targets"), () -> Boolean.FALSE);
            if (!Boolean.TRUE.equals(change)) {
                return null;
            }
        }
        sa.clearTargets();
        if (chooseTargets(sa, old.size(), filter, optional)) {
            return sa.getTargets();
        }
        sa.setTargets(old);
        return null;
    }

    @Override
    public Pair<SpellAbilityStackInstance, GameObject> chooseTarget(SpellAbility sa,
                                                                    List<Pair<SpellAbilityStackInstance, GameObject>> allTargets) {
        if (allTargets == null || allTargets.size() < 2) {
            return allTargets == null || allTargets.isEmpty() ? null : allTargets.get(0);
        }
        final List<Pair<SpellAbilityStackInstance, GameObject>> picked = ask("a target to change", () -> {
            final List<ChoiceOption<Pair<SpellAbilityStackInstance, GameObject>>> options = new ArrayList<>();
            for (int i = 0; i < allTargets.size(); i++) {
                final Pair<SpellAbilityStackInstance, GameObject> p = allTargets.get(i);
                options.add(ChoiceLabels.plain(p, p.getRight() + " - targeted by " + p.getLeft().getSpellAbility().getHostCard().getName(), "t" + i));
            }
            return pick("Target to change" + about(sa), "Choose which target to change" + about(sa) + ".", options, 1, 1);
        }, () -> List.of(allTargets.get(0)));
        return picked.get(0);
    }

    /**
     * Chooses the targets of one targeting part. The model picks them, except that a target it already named with its
     * priority action is used without asking again. With no answer from the model, the first legal targets are taken.
     *
     * @param count an exact number of targets (new targets for a copy), or null for the ability's own range
     */
    private boolean chooseTargets(SpellAbility part, Integer count, Predicate<GameObject> filter, boolean optional) {
        if (!part.usesTargeting()) {
            return true;
        }
        final int min = count != null ? count : part.getMinTargets();
        final int max = count != null ? count : part.getMaxTargets();
        if (max == 0 && min == 0) {
            return true;
        }
        if (chosenTarget != null && playing != null && part == playing) {
            final GameObject named = chosenTarget;
            chosenTarget = null;
            if (Rules.canTarget(part, named) && (filter == null || filter.test(named))) {
                part.getTargets().add(named);
                if (part.getTargets().size() >= max) {
                    divide(part);
                    return part.isTargetNumberValid();
                }
            }
        }
        final List<GameObject> already = new ArrayList<>(part.getTargets());
        final List<GameObject> candidates = new ArrayList<>();
        for (GameObject t : Rules.targetCandidates(part)) {
            if (!already.contains(t) && (filter == null || filter.test(t))) {
                candidates.add(t);
            }
        }
        if (candidates.size() + already.size() < min) {
            return false;
        }
        if (candidates.isEmpty()) {
            return part.isTargetNumberValid();
        }
        if (part.getTargetRestrictions().isRandomTarget() && count == null) {
            // the card picks at random, not the player
            final int num = Math.max(1, Math.min(min, candidates.size()));
            for (int i = 0; i < num; i++) {
                part.getTargets().add(candidates.remove(MyRandom.getRandom().nextInt(candidates.size())));
            }
            return part.isTargetNumberValid();
        }
        final int lo = optional ? 0 : Math.max(0, min - already.size());
        final int hi = Math.min(max - already.size(), candidates.size());
        if (hi <= 0) {
            return part.isTargetNumberValid();
        }
        final List<GameObject> picked = ask("targets", () -> {
            final List<ChoiceOption<GameObject>> options = new ArrayList<>();
            for (GameObject t : candidates) {
                options.add(new ChoiceOption<>(t, PriorityActionEnumerator.targetLabel(player, t),
                        PriorityActionEnumerator.targetKey(t), PriorityActionEnumerator.targetKind(player, t)));
            }
            final String divided = part.isDividedAsYouChoose() ? " You divide " + part.getDividedValue() + " among them next." : "";
            return pick("Targets of " + PriorityActionEnumerator.subject(part.getRootAbility()),
                    "Choose the targets for " + PriorityActionEnumerator.subject(part.getRootAbility())
                            + (part == part.getRootAbility() ? "" : " (the part: " + part.getDescription() + ")") + "." + divided,
                    options, lo, hi, ts -> trySetTargets(part, already, ts) ? null
                            : "That set of targets is not legal together for this ability.");
        }, () -> firstLegalTargets(part, already, candidates, lo));
        if (picked == null || !trySetTargets(part, already, picked)) {
            setTargets(part, already);
            return false;
        }
        setTargets(part, already);
        for (GameObject t : picked) {
            part.getTargets().add(t);
        }
        divide(part);
        return part.isTargetNumberValid() || optional && picked.isEmpty();
    }

    /** Whether {@code extra} can be added to {@code already} as targets of the part; the part is left as it was. */
    private static boolean trySetTargets(SpellAbility part, List<GameObject> already, List<GameObject> extra) {
        setTargets(part, already);
        boolean ok = true;
        for (GameObject t : extra) {
            if (!Rules.canTarget(part, t)) {
                ok = false;
                break;
            }
            part.getTargets().add(t);
        }
        ok = ok && (part.isTargetNumberValid() || extra.isEmpty());
        setTargets(part, already);
        return ok;
    }

    private static void setTargets(SpellAbility part, List<GameObject> targets) {
        part.resetTargets();
        for (GameObject t : targets) {
            part.getTargets().add(t);
        }
    }

    private static List<GameObject> firstLegalTargets(SpellAbility part, List<GameObject> already, List<GameObject> candidates, int lo) {
        final List<GameObject> out = new ArrayList<>();
        setTargets(part, already);
        for (GameObject t : candidates) {
            if (out.size() >= Math.max(lo, 1)) {
                break;
            }
            if (Rules.canTarget(part, t)) {
                part.getTargets().add(t);
                out.add(t);
            }
        }
        setTargets(part, already);
        return out.size() >= lo ? out : null;
    }

    /** "Divided as you choose": the model splits the amount among the targets, at least 1 each. */
    private void divide(SpellAbility part) {
        if (!part.isDividedAsYouChoose() || part.getDividedValue() == null) {
            return;
        }
        final List<GameObject> targets = new ArrayList<>(part.getTargets());
        if (targets.isEmpty()) {
            return;
        }
        int left = part.getDividedValue();
        for (int i = 0; i < targets.size(); i++) {
            final GameObject t = targets.get(i);
            final int othersAfter = targets.size() - i - 1;
            final int amount;
            if (othersAfter == 0) {
                amount = left;
            } else {
                final int most = left - othersAfter;
                final int remaining = left;
                final boolean first = i == 0;
                amount = ask("a division", () -> number("Divide " + PriorityActionEnumerator.subject(part.getRootAbility()),
                        "Divide " + remaining + " among the targets of " + PriorityActionEnumerator.subject(part.getRootAbility())
                                + ", at least 1 each. How much goes to " + PriorityActionEnumerator.targetLabel(player, t) + "?",
                        1, most), () -> first ? most : 1);
            }
            part.addDividedAllocation(t, amount);
            left -= amount;
        }
    }

    @Override
    public Integer announceRequirements(SpellAbility ability, int min, int max, String announce) {
        final boolean manaX = "X".equalsIgnoreCase(announce) && ability.getPayCosts() != null && ability.getPayCosts().hasXInAnyCostPart();
        final int hi = manaX ? Math.max(min, Math.min(max, ManaPlanner.maxX(ability, player))) : max;
        if (hi <= min) {
            return min;
        }
        final String subject = PriorityActionEnumerator.subject(ability.getRootAbility());
        // a large X is where a spell is made or wasted: it goes straight to the strongest model, as one question
        strategistFirst = manaX && cfg.strategistXFrom > 0 && hi >= cfg.strategistXFrom;
        try {
            return ask("a value for " + announce, () -> number(announce + " for " + subject,
                    "Choose " + announce + " for " + subject + "." + (manaX ? " You look able to pay for up to " + hi + "." : ""),
                    min, hi), () -> min);
        } finally {
            strategistFirst = false;
        }
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        if (abilities == null || abilities.isEmpty()) {
            return null;
        }
        if (abilities.size() == 1) {
            return abilities.get(0);
        }
        if (playing != null && abilities.contains(playing)) {
            return playing; // the model already chose this version of the spell
        }
        final List<SpellAbility> picked = ask("which ability to play", () -> {
            final List<ChoiceOption<SpellAbility>> options = new ArrayList<>();
            for (int i = 0; i < abilities.size(); i++) {
                options.add(ChoiceLabels.plain(abilities.get(i), ChoiceLabels.mode(abilities.get(i)), "a" + i));
            }
            return pick("How to play " + hostCard.getName(), "Choose how to play " + hostCard.getName() + ".", options, 1, 1);
        }, () -> List.of(abilities.get(0)));
        return picked.get(0);
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility chosen, List<OptionalCostValue> optionalCostValues) {
        if (optionalCostValues == null || optionalCostValues.isEmpty()) {
            return optionalCostValues;
        }
        // only what the seat has the mana for: a kicker of a color it cannot make would sink the whole cast
        final List<OptionalCostValue> payable = new ArrayList<>();
        for (OptionalCostValue v : optionalCostValues) {
            if (canPayWith(chosen, List.of(v))) {
                payable.add(v);
            }
        }
        if (payable.isEmpty()) {
            return List.of();
        }
        return ask("optional costs", () -> {
            final List<ChoiceOption<OptionalCostValue>> options = new ArrayList<>();
            for (int i = 0; i < payable.size(); i++) {
                final OptionalCostValue v = payable.get(i);
                options.add(ChoiceLabels.plain(v, v.toString(), "o" + i));
            }
            return pick("Optional costs of " + PriorityActionEnumerator.subject(chosen),
                    "You may pay optional costs for " + PriorityActionEnumerator.subject(chosen) + " (kicker and the like).",
                    options, 0, options.size(),
                    picked -> picked.size() < 2 || canPayWith(chosen, picked) ? null : "You cannot pay for all of these together.");
        }, List::of);
    }

    /**
     * Whether the seat can pay for the spell with these optional costs added: the mana, and what is not mana
     * (Bargain needs something to sacrifice).
     */
    private boolean canPayWith(SpellAbility chosen, List<OptionalCostValue> costs) {
        try {
            final SpellAbility with = GameActionUtil.addOptionalCosts(chosen, costs);
            with.setActivatingPlayer(player);
            return ManaPlanner.canPay(with, player) && CostPayment.canPayAdditionalCosts(with.getPayCosts(), with, false, player);
        } catch (RuntimeException e) {
            return true; // cannot tell: leave it to the payment
        }
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        // "any number of times" arrives with no upper limit: the mana left after the spell itself sets one
        final int each = cost != null && cost.hasManaCost() ? cost.getTotalMana().getCMC() : 0;
        final int most = each > 0 ? Math.min(max, ManaPlanner.manaLeftAfter(sa, player) / each) : max;
        if (most <= 0) {
            return 0;
        }
        return ask("a keyword cost", () -> number("Keyword cost" + about(sa),
                (prompt == null || prompt.isBlank() ? "How many times do you pay " + cost + "?" : prompt.trim()) + about(sa), 0, most), () -> 0);
    }

    @Override
    public int chooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        if (max <= min) {
            return max;
        }
        return ask("a cost reduction", () -> number("Cost reduction" + about(sa),
                "Choose the amount of the cost reduction" + about(sa) + ".", min, max), () -> max);
    }

    // ---- paying costs -----------------------------------------------------------------------------------

    @Override
    public CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String orString) {
        return new LlmCostDecision(this, p, ability, effect, orString);
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
    }

    @Override
    public boolean payCostDuringRoll(Cost cost, SpellAbility sa) {
        return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, null);
    }

    @Override
    public boolean payCombatCost(Card card, Cost cost, SpellAbility sa, String prompt) {
        return PlaySpellAbility.payCostDuringAbilityResolve(this, player, cost, sa, prompt);
    }

    @Override
    public boolean committedTo(SpellAbility sa) {
        if (playing == null || sa == null || sa.getHostCard() == null || playing.getHostCard() == null) {
            return false;
        }
        return sa.isManaAbility() || sa.getHostCard().getId() == playing.getHostCard().getId();
    }

    @Override
    public boolean confirmPayment(CostPart costPart, String question, SpellAbility sa) {
        if (committedTo(sa) && !sa.isTrigger()) {
            return true;
        }
        return ask("a payment", () -> yesNo("Pay" + about(sa),
                (question == null || question.isBlank() ? "Pay " + costPart + "?" : question.replace("{0}", String.valueOf(costPart)).trim())
                        + about(sa), "Pay", "Don't pay"), () -> Boolean.FALSE);
    }

    @Override
    public CardCollectionView chooseCardsForCost(CardCollectionView optionList, SpellAbility sa, CostPartWithList cpl, int amount,
                                                 boolean isOptional, String prompt) {
        if (optionList == null || optionList.size() < amount) {
            return null;
        }
        return ask("cards for a cost", () -> {
            final List<Card> picked = pick("Cost" + about(sa), (prompt == null || prompt.isBlank() ? "Choose the cards for the cost" : prompt.trim())
                    + about(sa) + ".", cardOptions(optionList, false), isOptional ? 0 : amount, amount);
            return picked == null ? null : picked.size() < amount ? new CardCollection() : new CardCollection(picked);
        }, () -> isOptional ? new CardCollection() : new CardCollection(optionList.subList(0, amount)));
    }

    @Override
    public List<CostPart> orderCosts(List<CostPart> costs) {
        return costs; // the engine's order, as for a human who has not asked to order costs
    }

    @Override
    public boolean helpPayForAssistSpell(ManaCostBeingPaid cost, SpellAbility sa, int max, int requested) {
        final Integer amount = ask("help with an Assist spell", () -> number("Assist" + about(sa),
                "Another player asks you to help pay for " + PriorityActionEnumerator.subject(sa) + " (Assist). How much generic mana"
                        + " do you pay (they asked for " + requested + ")?", 0, max), () -> 0);
        if (amount == null || amount <= 0) {
            return true;
        }
        final ManaCostBeingPaid part = new ManaCostBeingPaid(ManaCost.get(amount));
        if (!applyManaToCost(part, sa, null, null, false)) {
            return false;
        }
        cost.decreaseGenericMana(amount);
        return true;
    }

    @Override
    public Player choosePlayerToAssistPayment(FCollectionView<Player> optionList, SpellAbility sa, String title, int max) {
        return chooseSingleEntityForEffect(optionList, null, sa, title, true, null, null);
    }

    // ---- mana -------------------------------------------------------------------------------------------

    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt,
                               ManaConversionMatrix matrix, boolean effect) {
        return PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, player, prompt, matrix, effect);
    }

    /** Most rounds of "choose mana" for one payment before giving up (each round taps at least one source or spends pool mana). */
    private static final int MAX_MANA_ROUNDS = 12;

    /**
     * Pays a mana cost the way a human does, one mana ability at a time, with the model choosing which abilities to
     * use and which color each makes. Mana in the pool is offered too. Giving the payment up is an option of its own:
     * an answer that picks nothing is not read as one (a model's reason once named a land while its answer held no id).
     */
    /** How deep payments may nest (paying for a Signet while paying for a spell): beyond this a payment gives up. */
    private static final int MAX_PAYMENT_DEPTH = 3;
    private int paymentDepth;

    @Override
    public boolean applyManaToCost(ManaCostBeingPaid toPay, SpellAbility ability, String prompt, ManaConversionMatrix matrix,
                                   boolean effect) {
        if (paymentDepth >= MAX_PAYMENT_DEPTH) {
            return false;
        }
        paymentDepth++;
        try {
            return payMana(toPay, ability);
        } finally {
            paymentDepth--;
        }
    }

    private boolean payMana(ManaCostBeingPaid toPay, SpellAbility ability) {
        for (int round = 0; round < MAX_MANA_ROUNDS && !toPay.isPaid(); round++) {
            final List<ManaOption> sources = ManaPlanner.options(player, ability, toPay);
            final boolean lifeForPhyrexian = toPay.containsPhyrexianMana() && player.canPayLife(2, false, ability);
            if (sources.isEmpty() && !lifeForPhyrexian) {
                return toPay.isPaid();
            }
            final Set<Card> aimedAt = targetsOf(ability);
            final Set<Card> attackers = sourcesThatCouldAttack(sources);
            final List<ManaOption> sourcePlan = sparingPlan(sources, toPay, aimedAt, attackers);
            final List<ManaOption> options = new ArrayList<>(sources);
            final List<ManaOption> plan = sourcePlan == null ? null : new ArrayList<>(sourcePlan);
            if (lifeForPhyrexian) {
                // a Phyrexian symbol is paid with mana of its color or with 2 life: the life is an option like a source
                options.add(ManaOption.LIFE);
                if (plan != null && !paysAPhyrexianSymbol(sources, toPay)) {
                    plan.add(ManaOption.LIFE); // the marked way to pay leaves that symbol to life
                }
            }
            final List<ManaOption> asked = ask("mana payment", () -> {
                final List<ChoiceOption<ManaOption>> choices = new ArrayList<>();
                for (ManaOption o : options) {
                    final String note = o.fromPool() || o.isLife() ? ""
                            : aimedAt.contains(o.source()) ? " [the target of what you are paying for: if it is tapped for mana it stays tapped]"
                            : attackers.contains(o.source()) ? " [could attack this turn: tapped for mana, it cannot]" : "";
                    choices.add(new ChoiceOption<>(o, o.describe() + note, o.key(), TargetKind.NONE, plan != null && plan.contains(o) ? 1 : 0));
                }
                choices.add(new ChoiceOption<>(ManaOption.GIVE_UP, ManaOption.GIVE_UP.describe(), ManaOption.GIVE_UP.key(), TargetKind.NONE, 0));
                final String hint = plan == null ? "" : " One way that pays: " + plan.size() + " options marked [1].";
                return pick("Pay " + toPay + about(ability),
                        "Pay " + toPay + " for" + about(ability).replace(" (", " ").replace(")", "")
                                + ": choose the mana to use (a source picked twice is used once). Your sources are used one at a time until the cost is paid, and"
                                + " what is left of your pick stays untapped. A source that makes several mana at once is used last, so the one-mana sources you"
                                + " pick with it pay too (a source that costs mana itself is used earlier). To give the payment up, pick that option alone:"
                                + " picked together with a way to pay, it is left aside." + hint,
                        choices, 1, choices.size());
            }, () -> plan == null ? List.of() : plan);
            // giving up picked beside a way to pay: the answer means to pay
            final boolean givenUp = asked.size() == 1 && asked.get(0).isGiveUp();
            if (asked.isEmpty() || givenUp) {
                return false;
            }
            final List<ManaOption> picked = sparingTheTarget(asked.stream().filter(o -> !o.isGiveUp()).toList(), toPay, aimedAt);
            stats.manaPayments.incrementAndGet();
            boolean progressed = false;
            final Set<Card> used = new HashSet<>();
            // step by step: first one mana of a color the cost still needs, then a source that costs mana itself (paid
            // from what is still untapped), then the rest, the source that makes less mana first, and last a source
            // that makes several mana of a color the cost needs. So every source the model picked gets to pay if it
            // can: a Grim Monolith used first would pay all of {2}{C} with its three mana, and the Mox picked with it
            // for its color would never be tapped
            final ManaPool pool = player.getManaPool();
            final List<ManaOption> left = new ArrayList<>(picked);
            while (!left.isEmpty() && !toPay.isPaid()) {
                ManaOption next = null;
                int best = Integer.MAX_VALUE;
                for (ManaOption o : left) {
                    final int step = o.isLife() ? 4 : o.costCmc() > 0 ? 1 : !toPay.needsColor(o.color(), pool) ? 2 : o.amount() > 1 ? 3 : 0;
                    final int rank = step * 1000 + (step == 2 ? Math.min(o.amount(), 999) : 0);
                    if (rank < best) {
                        best = rank;
                        next = o;
                    }
                }
                left.remove(next);
                if (next.isLife()) { // last of all: only for a Phyrexian symbol that the mana picked did not pay
                    if (toPay.containsPhyrexianMana() && player.canPayLife(2, false, ability) && toPay.payPhyrexian()) {
                        player.payLife(2, ability, false);
                        progressed = true;
                    }
                    continue;
                }
                if (!next.fromPool() && !used.add(next.source())) {
                    continue; // a second color of a source already used: each source makes its mana once
                }
                progressed |= useMana(next, toPay, ability);
            }
            if (!progressed) {
                return false;
            }
        }
        return toPay.isPaid();
    }

    /** The permanents the spell or ability being paid for is aimed at: tapping one of them for its own cost is rarely meant. */
    private Set<Card> targetsOf(SpellAbility ability) {
        final Set<Card> out = new HashSet<>();
        if (chosenTarget instanceof Card c) {
            out.add(c);
        }
        for (SpellAbility s = ability; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting() && s.getTargets() != null) {
                for (Card c : s.getTargets().getTargetCards()) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** Mana sources that are creatures able to attack in this turn's combat, which a tap for mana would keep home. */
    private Set<Card> sourcesThatCouldAttack(List<ManaOption> options) {
        final Set<Card> out = new HashSet<>();
        final PhaseHandler ph = getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(player) || ph.getPhase() == null || !ph.getPhase().isBefore(PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return out;
        }
        for (ManaOption o : options) {
            if (!o.fromPool() && o.source().isCreature() && CombatUtil.canAttack(o.source())) {
                out.add(o.source());
            }
        }
        return out;
    }

    /** True if one of the mana options makes a color that pays a Phyrexian symbol still owed. */
    private static boolean paysAPhyrexianSymbol(List<ManaOption> sources, ManaCostBeingPaid toPay) {
        for (ManaCostShard shard : toPay.getUnpaidShards()) {
            if (!shard.isPhyrexian()) {
                continue;
            }
            for (ManaOption o : sources) {
                if (shard.canBePaidWithManaOfColor(o.color())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<ManaOption> without(List<ManaOption> options, Set<Card> sources) {
        final List<ManaOption> out = new ArrayList<>();
        for (ManaOption o : options) {
            if (o.fromPool() || o.isLife() || !sources.contains(o.source())) {
                out.add(o);
            }
        }
        return out;
    }

    /**
     * The way to pay that is marked for the model: one that leaves the target of the ability and the creatures that
     * could attack untapped if the rest can pay, else one that leaves the target untapped, else any.
     */
    private static List<ManaOption> sparingPlan(List<ManaOption> options, ManaCostBeingPaid toPay, Set<Card> aimedAt, Set<Card> attackers) {
        final Set<Card> both = new HashSet<>(aimedAt);
        both.addAll(attackers);
        for (Set<Card> spared : List.of(both, aimedAt)) {
            if (!spared.isEmpty()) {
                final List<ManaOption> plan = ManaPlanner.simplePlan(without(options, spared), toPay);
                if (plan != null) {
                    return plan;
                }
            }
        }
        return ManaPlanner.simplePlan(options, toPay);
    }

    /**
     * What the model picked, without the target of the ability if the rest of its pick pays: a model that offers every
     * source it has must not lose the permanent it is aiming at to its own payment.
     */
    private static List<ManaOption> sparingTheTarget(List<ManaOption> picked, ManaCostBeingPaid toPay, Set<Card> aimedAt) {
        if (aimedAt.isEmpty()) {
            return picked;
        }
        final List<ManaOption> rest = without(picked, aimedAt);
        final List<ManaOption> mana = new ArrayList<>(rest);
        mana.removeIf(ManaOption::isLife); // the planner counts mana sources only
        return rest.size() < picked.size() && ManaPlanner.simplePlan(mana, toPay) != null ? rest : picked;
    }

    /** Adds one option's mana to the payment, as the engine does when a human clicks a source; true if anything was paid. */
    private boolean useMana(ManaOption o, ManaCostBeingPaid toPay, SpellAbility paidFor) {
        final ManaPool pool = player.getManaPool();
        if (o.fromPool()) {
            // floating mana is lost when the step ends: a color picked from the pool pays as much of the cost as it can
            boolean paid = false;
            for (int spent = 0; spent < 1000 && !toPay.isPaid()
                    && pool.tryPayCostWithColor(o.color(), paidFor, toPay, paidFor.getPayingMana()); spent++) {
                paid = true;
            }
            return paid;
        }
        final SpellAbility ma = o.ability();
        ma.setActivatingPlayer(player);
        if (!ma.canPlay() || !Rules.allowedByOtherCards(ma, player)) {
            return false;
        }
        ma.setManaExpressChoice(ColorSet.fromMask(o.color() == (byte) ManaAtom.COLORLESS ? 0 : o.color()));
        final String before = toPay.toString();
        if (!PlaySpellAbility.playSpellAbility(this, player, ma)) {
            return false;
        }
        boolean restrictionsMet = true;
        for (AbilityManaPart part : ma.getAllManaParts()) {
            if (!part.meetsManaRestrictions(paidFor)) {
                restrictionsMet = false;
                break;
            }
        }
        if (restrictionsMet) {
            pool.payManaFromAbility(paidFor, toPay, ma);
        }
        return !before.equals(toPay.toString()) || restrictionsMet;
    }

    @Override
    public Mana chooseManaFromPool(List<Mana> manaChoices) {
        if (manaChoices == null || manaChoices.size() < 2) {
            return manaChoices == null || manaChoices.isEmpty() ? null : manaChoices.get(0);
        }
        final List<Mana> picked = ask("mana from the pool", () -> {
            final List<ChoiceOption<Mana>> options = new ArrayList<>();
            for (int i = 0; i < manaChoices.size(); i++) {
                options.add(ChoiceLabels.plain(manaChoices.get(i), manaChoices.get(i).toString(), "p" + i));
            }
            return pick("Mana from your pool", "Choose which mana in your pool to spend.", options, 1, 1);
        }, () -> List.of(manaChoices.get(0)));
        return picked.get(0);
    }

    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colorSet, int manaAmount, boolean different) {
        final Map<Byte, Integer> out = new HashMap<>();
        final List<Byte> colors = new ArrayList<>();
        for (MagicColor.Color c : colorSet) {
            colors.add(c.getColorMask());
        }
        if (colors.isEmpty()) {
            return out;
        }
        for (int i = 0; i < manaAmount; i++) {
            final int nth = i + 1;
            final List<ChoiceOption<Byte>> options = new ArrayList<>();
            for (byte b : colors) {
                if (!different || !out.containsKey(b)) {
                    options.add(ChoiceLabels.plain(b, MagicColor.toLongString(b), "k" + b));
                }
            }
            if (options.isEmpty()) {
                break;
            }
            final List<Byte> picked = ask("a mana color", () -> pick("Mana" + about(sa), "Choose the color of mana " + nth + " of "
                    + manaAmount + about(sa) + (different ? " (each a different color)." : "."), options, 1, 1),
                    () -> List.of(options.get(0).payload()));
            out.merge(picked.get(0), 1, Integer::sum);
        }
        return out;
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost, CardCollectionView untappedCards,
                                                                     boolean artifacts, boolean creatures, Integer maxReduction) {
        final Map<Card, ManaCostShard> out = new HashMap<>();
        if (untappedCards == null || untappedCards.isEmpty()) {
            return out;
        }
        final String how = artifacts ? "Improvise" : "Convoke";
        final int most = Math.min(untappedCards.size(), maxReduction == null ? manaCost.getCMC() : maxReduction);
        final List<Card> picked = ask(how.toLowerCase(), () -> pick(how + about(sa), how + ": choose the "
                + (artifacts ? "artifacts" : "creatures") + " to tap to help pay " + manaCost + about(sa) + " (each pays 1 generic"
                + (creatures ? ", or one mana of its color" : "") + "). The rest is paid with mana.", cardOptions(untappedCards, false), 0, most),
                List::of);
        final ManaCostBeingPaid left = new ManaCostBeingPaid(manaCost);
        for (Card c : picked) {
            ManaCostShard shard = null;
            if (creatures) {
                for (MagicColor.Color color : c.getColor()) {
                    if (left.needsColor(color.getColorMask(), player.getManaPool())) {
                        shard = left.payManaViaConvoke(color.getColorMask());
                        break;
                    }
                }
            }
            if (shard == null) {
                if (left.getGenericManaAmount() <= 0) {
                    continue;
                }
                left.decreaseGenericMana(1);
                shard = ManaCostShard.GENERIC;
            }
            out.put(c, shard);
        }
        return out;
    }

    // ---- combat damage ----------------------------------------------------------------------------------

    /**
     * The model splits an attacker's combat damage among its blockers in order, and with trample how much goes on to
     * the player or planeswalker. As the engine requires, a blocker gets lethal damage before the next one gets any.
     */
    @Override
    public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining, int damageDealt,
                                                 GameEntity defender, boolean overrideOrder) {
        final Map<Card, Integer> out = new HashMap<>();
        final List<Card> order = new ArrayList<>(blockers == null ? List.of() : blockers);
        final boolean trample = defender != null && (attacker.hasKeyword(Keyword.TRAMPLE)
                || attacker.hasKeyword("Trample:Planeswalker") && defender instanceof Card || order.isEmpty());
        if (order.isEmpty()) {
            if (defender != null) {
                out.put(null, damageDealt);
            }
            return out;
        }
        if (order.size() == 1 && !trample) {
            out.put(order.get(0), damageDealt);
            return out;
        }
        final boolean deathtouch = attacker.hasKeyword(Keyword.DEATHTOUCH);
        int left = damageDealt;
        for (int i = 0; i < order.size() && left > 0; i++) {
            final Card b = order.get(i);
            final boolean lastBlocker = i == order.size() - 1;
            final int lethal = deathtouch ? Math.min(1, b.getLethalDamage()) : b.getLethalDamage();
            final int remainingNow = left;
            final int amount;
            if (lastBlocker && !trample) {
                amount = left;
            } else {
                final int lo = Math.min(lethal, left);
                amount = ask("combat damage", () -> number("Combat damage of " + attacker.getName(),
                        attacker.getName() + " (#" + attacker.getId() + ") has " + remainingNow + " combat damage left to assign. How much goes to "
                                + PriorityActionEnumerator.cardLabel(b) + "? It must get lethal damage (" + lethal + ") before "
                                + (lastBlocker ? defender + " gets any." : "the next blocker gets any."), lo, remainingNow), () -> lo);
            }
            if (amount > 0) {
                out.put(b, amount);
            }
            left -= amount;
            if (amount < lethal) {
                break; // nothing may go further down the order
            }
        }
        if (left > 0) {
            if (trample) {
                out.put(null, left); // the engine's convention for damage to the defender
            } else {
                out.merge(order.get(order.size() - 1), left, Integer::sum);
            }
        }
        return out;
    }

    /** Null if the answer picks between {@code min} and {@code max} distinct listed ids, else the problem. */
    private static String validatePicks(ActionSet set, AgentChoice choice, int min, int max) {
        final List<Integer> ids = choice.actionIds();
        if (ids.size() < min || ids.size() > max) {
            return "Pick " + (min == max ? "exactly " + min : "between " + min + " and " + max) + " of the listed ids; you picked " + ids.size() + ".";
        }
        if (new HashSet<>(ids).size() != ids.size()) {
            return "Do not pick the same id twice.";
        }
        for (int id : ids) {
            if (set.byId(id) == null) {
                return "There is no option [" + id + "].";
            }
        }
        return null;
    }

    // ---- the engine's other questions -------------------------------------------------------------------

    /** Threads on which another player's AI evaluates plays; questions from there are not decisions of this game. */
    private static final Set<String> AI_THREADS = Set.of("Game AI Eval");

    private void noteGameThread() {
        if (gameThread == null) {
            gameThread = Thread.currentThread();
        }
    }

    /**
     * Whether a question is a real decision of this game, made on the game's own thread. Other players' AIs ask
     * questions of their own while they look ahead on helper threads and in simulated copies of the game; those get the
     * fixed default.
     */
    private boolean onGameThread() {
        final Game game = getGame();
        if (game == null || game.isSimulationCopy() || game.isGameOver()) {
            return false;
        }
        final Thread t = Thread.currentThread();
        return gameThread != null ? t == gameThread : !AI_THREADS.contains(t.getName());
    }

    @Override
    public <R> R ask(String what, Supplier<R> modelAnswer, Supplier<R> defaultAnswer) {
        if (!onGameThread()) {
            stats.hypothetical.incrementAndGet();
            return defaultAnswer.get(); // not a decision of this game: not logged, it would only add noise
        }
        try {
            final R answer = modelAnswer.get();
            if (answer != null) {
                return answer;
            }
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: asking about {} failed", player.getName(), what);
        }
        stats.defaults.incrementAndGet();
        Logger.info("LLM player {}: no answer about {}; the default was used", player.getName(), what);
        final R answer = defaultAnswer.get();
        log("default", "what", what, "answer", String.valueOf(answer));
        return answer;
    }

    @Override
    public <T> List<T> pick(String subject, String question, List<ChoiceOption<T>> options, int min, int max) {
        return pick(subject, question, options, min, max, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> pick(String subject, String question, List<ChoiceOption<T>> options, int min, int max,
                            Function<List<T>, String> check) {
        final int hi = Math.min(max, options.size());
        final int lo = Math.max(0, min);
        if (options.isEmpty() || lo > hi) {
            return null;
        }
        if (hi == 0) {
            return new ArrayList<>();
        }
        final ActionSet set = new ActionSet(options, List.of());
        final String count = lo == hi ? String.valueOf(lo) : lo + " to " + hi;
        final String headline = question + " Pick " + count + (hi == 1 ? " (ACTION id" : " (ACTION id, or ACTIONS id, id")
                + (lo == 0 ? "; NONE picks nothing)." : ").");
        final AgentChoice choice = consult(DecisionKind.CHOICE, set, headline, lo, hi, c -> {
            final String problem = validatePicks(set, c, lo, hi);
            if (problem != null || check == null) {
                return problem;
            }
            final List<T> picked = new ArrayList<>();
            for (int id : c.actionIds()) {
                picked.add(((ChoiceOption<T>) set.byId(id)).payload());
            }
            return check.apply(picked);
        });
        if (choice == null) {
            return null;
        }
        stats.choices.incrementAndGet();
        final List<T> out = new ArrayList<>();
        for (int id : choice.actionIds()) {
            out.add(((ChoiceOption<T>) set.byId(id)).payload());
        }
        final PhaseHandler ph = getGame().getPhaseHandler();
        record(ph.getPlayerTurn() != null && ph.isPlayerTurn(player), ph, subject + ": " + describeAll(set, choice), choice.reasoning());
        return out;
    }

    /** Numbers are listed one option each up to this many; a wider range is asked in two steps (tens, then the number). */
    private static final int NUMBERS_IN_ONE_LIST = 41;
    /** The same for a decision that goes straight to the strategist: it is asked once, for the number itself. */
    private static final int NUMBERS_IN_ONE_LIST_FOR_THE_STRATEGIST = 201;

    @Override
    public Integer number(String subject, String question, int min, int max) {
        if (min > max) {
            return null;
        }
        if (min == max) {
            return min;
        }
        // long arithmetic: a range up to Integer.MAX_VALUE must neither overflow nor be listed number by number
        long lo = min;
        long hi = max;
        final int inOneList = strategistFirst ? NUMBERS_IN_ONE_LIST_FOR_THE_STRATEGIST : NUMBERS_IN_ONE_LIST;
        while (hi - lo + 1 > inOneList) {
            final long step = (long) Math.ceil((hi - lo + 1) / (double) (inOneList - 1));
            final List<ChoiceOption<Integer>> ranges = new ArrayList<>();
            for (long from = lo; from <= hi; from += step) {
                final long to = Math.min(hi, from + step - 1);
                ranges.add(ChoiceLabels.plain((int) from, from == to ? String.valueOf(from) : from + " to " + to, "r" + from));
            }
            final List<Integer> range = pick(subject, question + " First, which range is your number in?", ranges, 1, 1);
            if (range == null) {
                return null;
            }
            lo = range.get(0);
            hi = Math.min(hi, lo + step - 1);
            if (lo == hi) {
                return (int) lo;
            }
        }
        final List<ChoiceOption<Integer>> options = new ArrayList<>();
        for (int n = (int) lo; n <= hi && n >= lo; n++) {
            options.add(ChoiceLabels.plain(n, String.valueOf(n), "n" + n));
        }
        final List<Integer> picked = pick(subject, question, options, 1, 1);
        return picked == null ? null : picked.get(0);
    }

    @Override
    public Boolean yesNo(String subject, String question, String yes, String no) {
        final List<Boolean> answer = pick(subject, question,
                List.of(ChoiceLabels.plain(Boolean.TRUE, yes, "yes"), ChoiceLabels.plain(Boolean.FALSE, no, "no")), 1, 1);
        return answer == null ? null : answer.get(0);
    }

    @Override
    public List<ChoiceOption<Card>> cardOptions(Iterable<Card> cards, boolean seen) {
        final List<ChoiceOption<Card>> options = new ArrayList<>();
        for (Card c : cards) {
            options.add(ChoiceLabels.card(player, c, seen || shownForChoice(c)));
        }
        return options;
    }

    /** Cards in a library or a hand are shown to whoever chooses among them (a search, a look at a hand). */
    private static boolean shownForChoice(Card c) {
        return c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Hand);
    }

    @Override
    public String about(SpellAbility sa) {
        return aboutAbility(sa);
    }

    private static String aboutAbility(SpellAbility sa) {
        return sa == null || sa.getHostCard() == null ? "" : " (" + PriorityActionEnumerator.subject(sa.getRootAbility()) + ")";
    }

    private static String plural(int n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    // mulligans

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        noteGameThread();
        return ask("the mulligan decision", () -> {
            final String who = firstPlayer == null ? "" : player.equals(firstPlayer) ? " You play first." : " " + firstPlayer.getName() + " plays first.";
            final String keep = cardsToReturn > 0
                    ? "Keep this hand, then put " + plural(cardsToReturn, "card") + " from it on the bottom of your library"
                    : "Keep this hand";
            return yesNo("Opening hand", "Your opening hand is the hand shown under YOU." + who
                    + " Keep it, or mulligan (shuffle it away and draw a new hand of " + player.getStartingHandSize() + ")?", keep, "Mulligan");
        }, () -> Boolean.TRUE);
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        return ask("the mulligan bottom", () -> {
            final List<Card> bottom = pick("Put on the bottom after the mulligan",
                    "You took a mulligan and drew a new hand. Choose " + plural(cardsToReturn, "card") + " from it to put on the bottom of your"
                            + " library. After that you are asked whether to keep what is left.",
                    cardOptions(hand, true), cardsToReturn, cardsToReturn);
            return bottom == null ? null : new CardCollection(bottom);
        }, () -> new CardCollection(hand.subList(0, Math.min(cardsToReturn, hand.size()))));
    }

    // modes

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        if (possible == null || possible.isEmpty()) {
            return new ArrayList<>();
        }
        final List<ChoiceOption<AbilitySub>> options = new ArrayList<>();
        for (int i = 0; i < possible.size(); i++) {
            options.add(ChoiceLabels.plain(possible.get(i), ChoiceLabels.mode(possible.get(i)), "m" + i));
        }
        final String subject = PriorityActionEnumerator.subject(sa);
        if (!allowRepeat) {
            if (min >= possible.size()) {
                return new ArrayList<>(possible);
            }
            final List<AbilitySub> modes = ask("the choice of modes", () -> pick("Modes of " + subject,
                    "Choose the modes of " + subject + ".", options, Math.max(min, 1), num),
                    () -> new ArrayList<>(possible.subList(0, Math.min(Math.max(min, 1), possible.size()))));
            return new ArrayList<>(modes);
        }
        // a mode may be chosen more than once: one mode at a time
        final List<AbilitySub> modes = new ArrayList<>();
        for (int i = 0; i < num; i++) {
            final int nth = i + 1;
            final boolean mayStop = modes.size() >= Math.max(min, 1);
            final List<AbilitySub> one = ask("a mode", () -> pick("Mode " + nth + " of " + subject, "Choose mode " + nth + " of up to "
                    + num + " for " + subject + " (a mode may be chosen again)." + (mayStop ? " NONE stops here." : ""),
                    options, mayStop ? 0 : 1, 1), () -> mayStop ? List.of() : List.of(possible.get(0)));
            if (one.isEmpty()) {
                break;
            }
            modes.add(one.get(0));
        }
        return modes;
    }

    // numbers, colors, yes or no

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (max <= min) {
            return min;
        }
        return ask("a number", () -> number("Number" + about(sa), "Choose a number" + about(sa) + ": " + title, min, max), () -> min);
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> options, Player relatedPlayer) {
        if (options == null || options.isEmpty()) {
            return 0;
        }
        if (options.size() == 1) {
            return options.get(0);
        }
        return ask("a number", () -> {
            final List<ChoiceOption<Integer>> choices = new ArrayList<>();
            for (int n : options) {
                choices.add(ChoiceLabels.plain(n, String.valueOf(n), "n" + n));
            }
            final List<Integer> picked = pick("Number" + about(sa), "Choose a number" + about(sa) + ": " + title, choices, 1, 1);
            return picked == null ? null : picked.get(0);
        }, () -> options.get(0));
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        final List<Byte> masks = new ArrayList<>();
        if (colors != null) {
            for (MagicColor.Color color : colors) {
                masks.add(color.getColorMask());
            }
        }
        if (masks.isEmpty()) {
            return 0;
        }
        if (masks.size() == 1) {
            return masks.get(0);
        }
        return ask("a color", () -> {
            final List<ChoiceOption<Byte>> options = new ArrayList<>();
            for (byte b : masks) {
                options.add(ChoiceLabels.plain(b, MagicColor.toLongString(b), "k" + b));
            }
            final List<Byte> picked = pick("Color" + about(sa), "Choose a color" + about(sa) + ": " + message, options, 1, 1);
            return picked == null ? null : picked.get(0);
        }, () -> masks.get(0));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
                                 Card cardToShow, Map<String, Object> params) {
        return ask("a yes-or-no question", () -> {
            final String yes = options != null && options.size() == 2 ? options.get(0) : "Yes";
            final String no = options != null && options.size() == 2 ? options.get(1) : "No";
            return yesNo("Question" + about(sa), (message == null || message.isBlank() ? "Do you want to do this?" : message.trim()) + about(sa), yes, no);
        }, () -> Boolean.FALSE);
    }

    /** Optional ("you may") triggers are the model's to accept or decline; their targets are asked when they go on the stack. */
    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (wrapper.isMandatory()) {
            return true;
        }
        final SpellAbility sa = wrapper.getWrappedAbility();
        return ask("an optional trigger", () -> yesNo("Optional trigger" + about(sa),
                "A triggered ability of " + PriorityActionEnumerator.cardLabel(sa.getHostCard()) + " is optional: "
                        + ChoiceLabels.mode(sa) + " Use it?", "Yes, use it", "No"), () -> Boolean.FALSE);
    }

    // cards, players and other objects

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
                                                   int max, boolean isOptional, Map<String, Object> params) {
        final int lo = isOptional ? 0 : min;
        if (sourceList == null || sourceList.isEmpty()) {
            return new CardCollection();
        }
        if (lo >= sourceList.size()) {
            return new CardCollection(sourceList);
        }
        return ask("a choice of cards", () -> {
            final List<Card> picked = pick("Cards" + about(sa), choiceQuestion(title, sa), cardOptions(sourceList, false), lo, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> new CardCollection(sourceList.subList(0, Math.min(lo, sourceList.size()))));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
                                                                SpellAbility sa, String title, boolean isOptional,
                                                                Player targetedPlayer, Map<String, Object> params) {
        if (optionList == null || optionList.isEmpty()) {
            return null;
        }
        if (optionList.size() == 1 && !isOptional) {
            if (delayedReveal != null) {
                reveal(delayedReveal);
            }
            return optionList.get(0);
        }
        final boolean seen = delayedReveal != null;
        final List<T> picked = ask("a choice", () -> {
            final List<ChoiceOption<T>> options = new ArrayList<>();
            for (T e : optionList) {
                options.add(ChoiceLabels.entity(player, e, seen || e instanceof Card c && shownForChoice(c)));
            }
            return pick("Choice" + about(sa), choiceQuestion(title, sa), options, isOptional ? 0 : 1, 1);
        }, () -> isOptional ? List.of() : List.of(optionList.get(0)));
        if (delayedReveal != null) {
            reveal(delayedReveal);
        }
        return picked.isEmpty() ? null : picked.get(0);
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
                                                                  DelayedReveal delayedReveal, SpellAbility sa, String title,
                                                                  Player targetedPlayer, Map<String, Object> params) {
        if (optionList == null || optionList.isEmpty()) {
            return new ArrayList<>();
        }
        if (min >= optionList.size()) {
            return new ArrayList<>(optionList);
        }
        final boolean seen = delayedReveal != null;
        final List<T> picked = ask("a choice", () -> {
            final List<ChoiceOption<T>> options = new ArrayList<>();
            for (T e : optionList) {
                options.add(ChoiceLabels.entity(player, e, seen || e instanceof Card c && shownForChoice(c)));
            }
            return pick("Choice" + about(sa), choiceQuestion(title, sa), options, min, max);
        }, () -> new ArrayList<>(optionList.subList(0, Math.max(0, min))));
        if (delayedReveal != null) {
            reveal(delayedReveal);
        }
        return new ArrayList<>(picked);
    }

    private static String choiceQuestion(String title, SpellAbility sa) {
        return (title == null || title.isBlank() ? "Choose" : title.trim()) + aboutAbility(sa) + ".";
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                          String message) {
        if (validTargets == null || validTargets.isEmpty()) {
            return new CardCollection();
        }
        if (min >= validTargets.size()) {
            return new CardCollection(validTargets);
        }
        return ask("a sacrifice", () -> {
            final List<Card> picked = pick("Sacrifice" + about(sa),
                    "Choose what to sacrifice" + about(sa) + (message == null || message.isBlank() ? "." : ": " + message.trim()),
                    cardOptions(validTargets, false), min, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> new CardCollection(validTargets.subList(0, Math.max(0, min))));
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max,
                                                   DelayedReveal delayedReveal) {
        if (validCards == null || validCards.isEmpty()) {
            return new CardCollection();
        }
        if (min >= validCards.size()) {
            return new CardCollection(validCards);
        }
        return ask("a discard", () -> {
            final String whose = player.equals(p) ? "from your hand" : "from " + p.getName() + "'s hand";
            final List<Card> picked = pick("Discard" + about(sa), "Choose the cards to discard " + whose + about(sa) + ".",
                    cardOptions(validCards, true), min, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> new CardCollection(validCards.subList(0, Math.max(0, min))));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        final CardCollectionView hand = player.getCardsIn(ZoneType.Hand);
        if (numDiscard <= 0) {
            return new CardCollection();
        }
        if (numDiscard >= hand.size()) {
            return new CardCollection(hand);
        }
        return ask("the cleanup discard", () -> {
            final List<Card> picked = pick("Discard to hand size",
                    "Your hand is over its maximum size. Choose " + plural(numDiscard, "card") + " to discard.",
                    cardOptions(hand, true), numDiscard, numDiscard);
            return picked == null ? null : new CardCollection(picked);
        }, () -> new CardCollection(hand.subList(0, numDiscard)));
    }

    // the top of the library

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        return arrange(topN, "Scry", "on the bottom of your library");
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        return arrange(topN, "Surveil", "into your graveyard");
    }

    private ImmutablePair<CardCollection, CardCollection> arrange(CardCollection topN, String what, String away) {
        if (topN == null || topN.isEmpty()) {
            return ImmutablePair.of(new CardCollection(), new CardCollection());
        }
        return ask(what.toLowerCase(), () -> {
            final List<Card> moved = pick(what, what + " " + topN.size() + ": choose the cards to put " + away
                    + "; the rest stay on top in the order listed.", cardOptions(topN, true), 0, topN.size());
            if (moved == null) {
                return null;
            }
            final CardCollection top = new CardCollection(topN);
            top.removeAll(moved);
            return ImmutablePair.of(top, new CardCollection(moved));
        }, () -> ImmutablePair.of(new CardCollection(topN), new CardCollection()));
    }

    // ---- the rest of the controller: no decisions, nothing left to the built-in AI ----------------------

    @Override
    public int chooseNumber(SpellAbility sa, String string, int min, int max, Map<String, Object> params) {
        return chooseNumber(sa, string, min, max);
    }

    /** The AI's "cheat shuffle" option does not apply to an LLM seat: the library stays as the shuffle left it. */
    @Override
    public CardCollectionView cheatShuffle(CardCollectionView list) {
        return list;
    }

    /** Sideboarding is not done for an LLM seat; saying it sideboards by itself keeps another player's screen from doing it. */
    @Override
    public boolean sideboardsByItself() {
        return true;
    }

    @Override
    public List<String> getSideboardingReport() {
        return List.of();
    }

    @Override
    public Map<DeckSection, List<? extends PaperCard>> complainCardsCantPlayWell(Deck myDeck) {
        return null;
    }

    @Override
    public void resetAtEndOfTurn() {
        // nothing to reset: the built-in AI's card memory is not used
    }

    @Override
    public void autoPassCancel() {
        // no user interface
    }

    @Override
    public void awaitNextInput() {
        // no user interface
    }

    @Override
    public void cancelAwaitNextInput() {
        // no user interface
    }

    // ---- consulting the agent ---------------------------------------------------------------------------

    /**
     * Builds the prompt for this decision, asks the agent and validates the answer, re-asking up to
     * {@code maxRetries} times with the problem spelled out.
     *
     * If the agent reports that its context window overflowed, the conversation is thrown away and the decision
     * is put to a fresh session with a compact full prompt (once; if even that does not fit, the fixed default is used).
     *
     * @param validator returns null if the choice is acceptable (and may apply it), else a problem description
     * @return the accepted choice, or null if the agent failed or never produced an acceptable answer
     */
    private AgentChoice consult(DecisionKind kind, ActionSet set, String headline,
                                Function<AgentChoice, String> validator) {
        final boolean single = kind == DecisionKind.PRIORITY;
        return consult(kind, set, headline, single ? 1 : 0, single ? 1 : set.actions().size(), validator);
    }

    private AgentChoice consult(DecisionKind kind, ActionSet set, String headline, int minPicks, int maxPicks,
                                Function<AgentChoice, String> validator) {
        // The people at the table see whom they are waiting for: this seat, for as long as it is asked, whoever
        // holds priority. Forge says so itself; the model is not asked for it and is told nothing of it
        final boolean announced = onGameThread();
        if (announced) {
            tellScreens(player.getId());
        }
        try {
            return consultTheModel(kind, set, headline, minPicks, maxPicks, validator);
        } finally {
            if (announced) {
                tellScreens(-1); // also when the game ended meanwhile: what was said is taken back
            }
        }
    }

    /**
     * Tells each person's screen, once, which player is deciding; -1 for nobody. A screen that fails is passed over.
     * A person is found by their own controller: while another player controls them they still watch their screen.
     */
    private void tellScreens(final int decidingPlayerId) {
        final Set<IGuiGame> told = new HashSet<>();
        for (final Player p : getGame().getRegisteredPlayers()) {
            if (p.getOwnController() instanceof PlayerControllerHuman person && person.getGui() != null && told.add(person.getGui())) {
                guarded("tell a screen who is deciding", () -> person.getGui().setDecidingPlayer(decidingPlayerId));
            }
        }
    }

    private AgentChoice consultTheModel(DecisionKind kind, ActionSet set, String headline, int minPicks, int maxPicks,
                                        Function<AgentChoice, String> validator) {
        final PhaseHandler ph = getGame().getPhaseHandler();
        final boolean ownTurn = ph.isPlayerTurn(player);
        final String sessionKey = player.getName() + "-T" + ph.getTurn() + (ownTurn ? "-own" : "-resp");
        SessionState session = ctx.session(sessionKey);
        final String newPlanNotice = makePlans(ph, ownTurn, kind, set, headline, minPicks, maxPicks, session);
        AgentChoice planned = ctx.takePlannedChoice(); // the strategist's answer to this decision, if a plan was just made with one

        boolean compact = false;
        boolean fresh = session.isNew();
        session.checkpoint();
        String prompt = fresh
                ? prompts.full(player, kind, set, memory(), session, headline, false)
                : newPlanNotice + prompts.delta(player, kind, set, memory(), session, headline);

        consultationsThisTurn++;
        stats.consultations.incrementAndGet();
        final DecisionContext context = decisionContext(kind, set, headline, ph, ownTurn);
        final List<String> optionLines = new ArrayList<>();
        for (GameAction a : set.actions()) {
            optionLines.add("[" + a.id() + "] " + a.describe());
        }

        int invalid = 0;
        int failures = 0;
        boolean sessionStarted = false;
        boolean contradictionPutBack = false;
        try {
            while (true) {
                String problem = null;
                final AgentChoice choice;
                log("request", "decision", kind.name(), "question", headline, "session", session.key(),
                        "newSession", !sessionStarted && fresh, "attempt", invalid + failures + 1, "picks", minPicks + ".." + maxPicks,
                        "options", String.join("\n", optionLines), "prompt", prompt);
                final long askedAt = System.currentTimeMillis();
                try {
                    final AgentRequest request = new AgentRequest(session.key(), !sessionStarted && fresh,
                            kind, prompt, set.actions(), minPicks, maxPicks, context.retry(invalid));
                    if (planned != null && invalid == 0 && failures == 0) {
                        // the plan came with the answer: it is played, and the agent is told instead of asked
                        choice = emptyMeansPass(kind, set, planned);
                        agent.noteDecided(request, planned);
                        stats.decidedWithPlan.incrementAndGet();
                        planned = null;
                    } else {
                        choice = emptyMeansPass(kind, set, agent.decide(request));
                    }
                } catch (ContextOverflowException e) {
                    if (compact) {
                        Logger.warn("LLM player {}: even a compact prompt does not fit the model's context ({})", player.getName(), e.getMessage());
                        final AgentChoice resolved = askThePerson("Even a shortened prompt does not fit the model's context window.",
                                headline, set, minPicks, maxPicks, validator);
                        if (resolved != RETRY) {
                            return resolved;
                        }
                        continue;
                    }
                    Logger.info("LLM player {}: context window overflow ({}); restarting the session with a compact prompt", player.getName(), e.getMessage());
                    log("context-overflow", "error", e.getMessage(), "action", "a new session with a shortened prompt");
                    stats.contextRestarts.incrementAndGet();
                    compact = true;
                    session = ctx.restartSession(sessionKey);
                    fresh = true;
                    session.checkpoint();
                    sessionStarted = false;
                    invalid = 0;
                    prompt = prompts.full(player, kind, set, memory(), session, headline, true);
                    continue;
                } catch (PermanentModelException e) {
                    Logger.warn(e, "LLM player {}: agent failed on a {} decision, and trying again cannot help", player.getName(), kind);
                    log("model-error", "error", String.valueOf(e.getMessage()), "permanent", true, "retriesLeft", 0, "waitMs", 0,
                            "ms", System.currentTimeMillis() - askedAt);
                    final AgentChoice resolved = askThePerson("The model cannot answer: " + e.getMessage()
                            + ". Trying again will not help until that is put right.", headline, set, minPicks, maxPicks, validator);
                    if (resolved != RETRY) {
                        return resolved;
                    }
                    failures = 0;
                    continue;
                } catch (RuntimeException | StackOverflowError e) {
                    Logger.warn(e, "LLM player {}: agent failed on a {} decision (try {} of {})", player.getName(), kind,
                            failures + 1, cfg.failureRetries + 1);
                    failures++;
                    log("model-error", "error", String.valueOf(e), "failuresInARow", failures, "retriesLeft",
                            Math.max(0, cfg.failureRetries - failures + 1), "waitMs", failures <= cfg.failureRetries ? backOffMillis(failures) : 0,
                            "ms", System.currentTimeMillis() - askedAt);
                    if (failures <= cfg.failureRetries) {
                        if (!backOff(failures)) {
                            return null; // interrupted: the game is being stopped
                        }
                        continue;
                    }
                    final AgentChoice resolved = askThePerson("The model failed " + failures + " times in a row (last error: "
                            + e.getMessage() + ").", headline, set, minPicks, maxPicks, validator);
                    if (resolved != RETRY) {
                        return resolved;
                    }
                    failures = 0;
                    continue;
                }
                sessionStarted = true;
                failures = 0;
                if (choice == null) {
                    problem = "No answer was given.";
                } else {
                    // checked before the answer is applied, and once: the second answer stands, whatever its reason says
                    final String contradiction = contradictionPutBack ? null : contradiction(kind, set, choice);
                    contradictionPutBack |= contradiction != null;
                    problem = contradiction != null ? contradiction : validator.apply(choice);
                    if (problem == null) {
                        log("answer", "ids", choice.actionIds(), "chosen", describeIds(set, choice.actionIds()),
                                "reasoning", choice.reasoning(), "ms", System.currentTimeMillis() - askedAt);
                        return choice;
                    }
                }
                log("refused", "ids", choice == null ? null : choice.actionIds(), "problem", problem,
                        "reasoning", choice == null ? null : choice.reasoning(), "ms", System.currentTimeMillis() - askedAt);
                invalid++;
                stats.invalidAnswers.incrementAndGet();
                Logger.info("LLM player {}: answer refused: {}", player.getName(), problem);
                if (invalid > cfg.maxRetries) {
                    final AgentChoice resolved = askThePerson("The model's answers kept breaking the rules (last: " + problem + ")",
                            headline, set, minPicks, maxPicks, validator);
                    if (resolved != RETRY) {
                        return resolved;
                    }
                    invalid = 0;
                }
                prompt = prompts.retry(problem, set);
            }
        } finally {
            if (!sessionStarted) {
                // The model never answered this session's prompt, so it holds none of it: the next decision must carry
                // the full context again. Done only here, once the decision is over: a try that goes through after a
                // failed one has delivered the prompt, and the session is then as the prompt left it.
                session.rollback();
            }
        }
    }

    /**
     * The problem to put back to the model if its reason says it passes and its id does something else; null if the
     * answer is consistent (or is not a priority decision, the only kind with a pass).
     */
    private static String contradiction(DecisionKind kind, ActionSet set, AgentChoice choice) {
        if (kind != DecisionKind.PRIORITY || choice.actionIds().size() != 1) {
            return null;
        }
        final GameAction chosen = set.byId(choice.actionIds().get(0));
        if (chosen == null || chosen instanceof PassAction || !Contradiction.saysPass(choice.reasoning())) {
            return null;
        }
        return "Your reason says that you pass, but the id you chose does this: [" + chosen.id() + "] " + chosen.describe()
                + ". Answer again with the id of what you mean to do; id 0 passes.";
    }

    /** Marks "try the model again" in {@link #askThePerson}; never returned from {@link #consult}. */
    private static final AgentChoice RETRY = new AgentChoice(List.of(), "retry");

    /**
     * Waits before try {@code failures + 1}: {@link LlmPlayerConfig#retryBaseDelayMs} doubled for each failure so far,
     * at most {@link LlmPlayerConfig#retryMaxDelayMs}. Returns false if the wait was interrupted.
     */
    private long backOffMillis(int failures) {
        return Math.min(cfg.retryMaxDelayMs, cfg.retryBaseDelayMs << Math.min(failures - 1, 30));
    }

    private static String describeIds(ActionSet set, List<Integer> ids) {
        final List<String> out = new ArrayList<>();
        for (int id : ids) {
            final GameAction a = set.byId(id);
            out.add(a == null ? "[" + id + "] ?" : "[" + id + "] " + a.describe());
        }
        return String.join("; ", out);
    }

    private boolean backOff(int failures) {
        final long wait = backOffMillis(failures);
        if (wait <= 0) {
            return true;
        }
        try {
            Thread.sleep(wait);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The model could not decide: the person running the game is asked whether to try the model again, decide this
     * one themselves, use the fixed default, or concede.
     *
     * @return {@link #RETRY}, the person's own (valid) choice, or null for the default (also after a concession)
     */
    private AgentChoice askThePerson(String problem, String question, ActionSet set, int minPicks, int maxPicks,
                                     Function<AgentChoice, String> validator) {
        final FailureResolver resolver = cfg.resolver();
        while (true) {
            final FailureResolver.Resolution r;
            log("ask-person", "problem", problem, "question", question);
            try {
                r = resolver.resolve(player.getName(), problem, question, set.actions(), minPicks, maxPicks);
                log("person-answered", "choice", r.choice().name(), "ids", r.picks(),
                        "chosen", r.choice() == FailureResolver.Choice.PICK ? describeIds(set, r.picks()) : null);
            } catch (RuntimeException e) {
                Logger.warn(e, "LLM player {}: could not ask what to do; using the default", player.getName());
                return null;
            }
            switch (r.choice()) {
                case RETRY -> {
                    return RETRY;
                }
                case PICK -> {
                    final AgentChoice own = new AgentChoice(r.picks(), "decided by the person running the game");
                    final String bad = validator.apply(own);
                    if (bad == null) {
                        stats.decidedByPerson.incrementAndGet();
                        return own;
                    }
                    problem = "That choice is not allowed: " + bad;
                }
                case CONCEDE -> {
                    stats.conceded.incrementAndGet();
                    if (!player.hasLost()) {
                        player.concede();
                    }
                    return null;
                }
                default -> {
                    return null;
                }
            }
        }
    }

    /**
     * Asks for the game plan at the first decision at which the seat holds cards (the choice of who plays first comes
     * before the opening hand is dealt: a plan made there would not see the hand) and for the turn plan at the first
     * decision of an own turn, whichever step that is: a seat that decides something in its upkeep (an instant, a
     * value for X) decides it with a plan. A plan made before the first main phase did not see the card drawn, so it
     * is asked for again at the first decision from the first main phase on.
     *
     * <p>In another player's turn the seat has only the plan of its own last turn, written before that player did
     * anything, and during that player's extra turns it never gets a turn of its own to plan in. So at its first
     * priority decision of such a turn with something other than a pass to choose, the strategist writes a plan for
     * the rest of that turn, with the decision and its options in view.</p>
     *
     * @return the notice of a plan made just now, to put in front of the next prompt of an open session (a full
     *         prompt carries the plans itself), or an empty string
     */
    private String makePlans(PhaseHandler ph, boolean ownTurn, DecisionKind kind, ActionSet set, String headline,
                             int minPicks, int maxPicks, SessionState session) {
        if (!cfg.plans) {
            return "";
        }
        final int turn = ph.getTurn();
        ctx.atTurn(turn);
        final PhaseType phase = ph.getPhase();
        final boolean afterDraw = phase != null && !phase.isBefore(PhaseType.MAIN1);
        final boolean turnPlanDue = ownTurn && phase != null && ctx.needsTurnPlan(turn, afterDraw);
        final boolean responsePlanDue = !ownTurn && phase != null && cfg.responsePlans && kind == DecisionKind.PRIORITY
                && set.actions().stream().anyMatch(a -> a.type() != GameAction.Type.PASS) && ctx.needsResponsePlan(turn);
        // the strategist answers the decision a plan is made at; of two plans made at one decision, the later one does
        final PlanRequest.Decision decision = cfg.planDecides
                ? new PlanRequest.Decision(set.actions(), minPicks, maxPicks, session.key(), session.isNew()) : null;
        if (ctx.needsGamePlan() && (turn > 0 || !player.getCardsIn(ZoneType.Hand).isEmpty())) {
            final boolean last = !turnPlanDue && !responsePlanDue;
            final String plan = ctx.makeGamePlan(turn, last ? prompts.planSnapshot(player, kind, set, memory(), headline)
                    : prompts.situation(player, memory()), last ? decision : null);
            if (!plan.isEmpty()) {
                stats.plans.incrementAndGet();
            }
        }
        if (turnPlanDue) {
            final String plan = ctx.makeTurnPlan(turn, prompts.planSnapshot(player, kind, set, memory(), headline), afterDraw, decision);
            if (!plan.isEmpty()) {
                stats.plans.incrementAndGet();
                return prompts.planNotice(plan);
            }
        }
        if (responsePlanDue) {
            final String plan = ctx.makeResponsePlan(turn, prompts.planSnapshot(player, kind, set, memory(), headline), decision);
            if (!plan.isEmpty()) {
                stats.plans.incrementAndGet();
                return prompts.responsePlanNotice(plan, PromptBuilder.teammatesTurn(player));
            }
        }
        return "";
    }

    private DecisionContext decisionContext(DecisionKind kind, ActionSet set, String headline, PhaseHandler ph, boolean ownTurn) {
        final Game game = getGame();
        final boolean opponentOnStack = !game.getStack().isEmpty()
                && player.isOpponentOf(game.getStack().peekAbility().getActivatingPlayer());
        final boolean main = ownTurn && ph.getPhase() != null && ph.getPhase().isMain();
        // what is decided before the first turn (a companion, who plays first, a mulligan, the cards to put back) is
        // decided once and shapes the whole game: it goes to the strategist
        final boolean beforeTheFirstTurn = game.getAge() == GameStage.BeforeMulligan || game.getAge() == GameStage.Mulligan;
        return new DecisionContext(0, ph.getTurn(), ownTurn, main, opponentOnStack, headline,
                () -> prompts.snapshot(player, kind, set, memory(), headline), strategistFirst || beforeTheFirstTurn);
    }

    @Override
    protected void shown(String what) {
        final PhaseHandler ph = getGame().getPhaseHandler();
        final String phase = ph.getPhase() == null ? "before the game" : ph.getPhase().nameForUi;
        ctx.sawSomething(ph.isPlayerTurn(player), "T" + ph.getTurn() + " " + phase + ": " + what);
        log("shown", "text", what);
    }

    private void record(boolean ownTurn, PhaseHandler ph, String what, String reasoning) {
        final boolean hasReason = reasoning != null && !reasoning.isBlank();
        if (what == null && !hasReason) {
            return; // an unexplained pass carries no information
        }
        final String phase = ph.getPhase() == null ? "before the game" : ph.getPhase().nameForUi;
        final StringBuilder line = new StringBuilder("T").append(ph.getTurn()).append(' ').append(phase)
                .append(": ").append(what == null ? "passed priority" : what);
        if (hasReason) {
            line.append("  (reason: ").append(reasoning.trim()).append(')');
        }
        ctx.record(ownTurn, line.toString());
    }
}
