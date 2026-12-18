package forge.llm.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.tinylog.Logger;

import com.google.common.eventbus.Subscribe;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilCost;
import forge.ai.PlayerControllerAi;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.CostPartMana;
import forge.game.event.GameEventTurnBegan;
import forge.game.event.GameEventTurnEnded;
import forge.game.mana.ManaConversionMatrix;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.llm.action.ActionExecutor;
import forge.llm.action.ActionSet;
import forge.llm.action.AttackAction;
import forge.llm.action.BlockAction;
import forge.llm.action.ChoiceOption;
import forge.llm.action.CombatActionEnumerator;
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
import forge.llm.bridge.AiBridge;
import forge.llm.context.ContextManager;
import forge.llm.context.SessionState;
import forge.llm.prompt.PromptBuilder;
import forge.util.collect.FCollectionView;

/**
 * A player controller that hands what to do with priority, whom to attack with and how to block to a
 * {@link DecisionAgent}, and with them the engine's other questions on the game thread: mulligans, modes, X,
 * targets left invalid, numbers, colors, yes-or-no questions, cards for effects, sacrifices, discards, scry and
 * surveil, and which mana sources pay. Everything else, and every question the built-in AI's lookahead or
 * simulations raise, is answered by the built-in AI it extends.
 *
 * Any trouble (agent exception or timeout, repeated invalid answers, an action that cannot be executed)
 * degrades to the built-in AI's own decision, so a misbehaving model can slow a game down but never wedge it.
 */
public class PlayerControllerLlm extends PlayerControllerAi {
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
    private final ActionExecutor executor;

    /** Actions that failed to execute in the current window; not offered again until the window changes. */
    private final Set<String> failedKeys = new HashSet<>();
    /** How often each action failed this turn. */
    private final Map<String, Integer> failuresThisTurn = new HashMap<>();
    private String failureWindow = "";
    private PriorityAction lastChosen;

    private int consultationsThisTurn;
    private boolean myTurnActive;
    /** Set when the turn's end event has been handled; the end event can fire twice if cleanup repeats. */
    private boolean turnClosed;
    private int reportedSummaries;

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
        this.executor = new ActionExecutor(p, getAi());
        game.subscribeToEvents(new TurnLifecycle());
    }

    public ContextManager context() {
        return ctx;
    }

    // ---- turn lifecycle (memory compression) -----------------------------------------------------------

    /** Reacts to turn boundaries to run the context-compression lifecycle. */
    public final class TurnLifecycle {
        @Subscribe
        public void onTurnBegan(GameEventTurnBegan event) {
            consultationsThisTurn = 0;
            turnClosed = false;
            failuresThisTurn.clear();
            myTurnActive = event.turnOwner().getId() == player.getId();
            if (myTurnActive) {
                guarded("compress instant-speed context", ctx::onOwnTurnBegan);
                countSummaries();
            }
        }

        @Subscribe
        public void onTurnEnded(GameEventTurnEnded event) {
            if (turnClosed) {
                return; // cleanup repeated (CR 514.3a) and the event fired again
            }
            turnClosed = true;
            if (myTurnActive) {
                guarded("compress turn", ctx::onOwnTurnEnded);
                countSummaries();
                myTurnActive = false;
            } else {
                guarded("close response session", ctx::onOtherTurnEnded);
            }
        }
    }

    private void countSummaries() {
        stats.summaries.addAndGet(ctx.summariesMade() - reportedSummaries);
        reportedSummaries = ctx.summariesMade();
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
        try {
            return choosePriorityAction(0);
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: priority decision failed, using the built-in AI", player.getName());
            stats.fallbacksToAi.incrementAndGet();
            return super.chooseSpellAbilityToPlay();
        }
    }

    private List<SpellAbility> choosePriorityAction(int replans) {
        final Game game = getGame();
        final PhaseHandler ph = game.getPhaseHandler();
        lastChosen = null;
        if (turnClosed) {
            return cfg.shadow ? super.chooseSpellAbilityToPlay() : null; // a repeated cleanup step: the turn is written up
        }
        final boolean ownTurn = ph.isPlayerTurn(player);
        refreshFailureWindow(game);
        AiBridge.beginDecision(getAi(), player);

        // Hard logic first: if the engine says there is nothing legal to do, nobody needs to be asked.
        final ActionSet set = priorityEnum.enumerate(player, excludedKeys());
        if (set.isEmpty()) {
            stats.autoPassedNoActions.incrementAndGet();
            return cfg.shadow ? super.chooseSpellAbilityToPlay() : null;
        }

        final boolean stackEmpty = game.getStack().isEmpty();
        final boolean topMine = !stackEmpty && player.equals(game.getStack().peekAbility().getActivatingPlayer());
        final PriorityGate.Verdict verdict = PriorityGate.evaluate(
                new PriorityGate.Situation(ownTurn, ph.getPhase(), stackEmpty, topMine, consultationsThisTurn), cfg);
        if (!verdict.consult()) {
            stats.autoPassedByGate.incrementAndGet();
            return cfg.shadow ? super.chooseSpellAbilityToPlay() : null;
        }

        final String headline = ownTurn
                ? "You have priority. Choose ONE action (id 0 passes)."
                : "An opponent's turn: you have priority and could respond. Choose ONE action (id 0 passes).";
        final AgentChoice choice = consult(DecisionKind.PRIORITY, set, headline, c -> validateSingle(set, c));
        if (choice == null) {
            stats.fallbacksToAi.incrementAndGet();
            return super.chooseSpellAbilityToPlay();
        }

        final GameAction action = set.byId(choice.actionIds().get(0));
        if (cfg.shadow) {
            return shadowPriority(action, ownTurn, ph, choice.reasoning());
        }
        if (action instanceof PassAction) {
            record(ownTurn, ph, null, choice.reasoning());
            return null;
        }

        final PriorityAction chosen = (PriorityAction) action;
        List<SpellAbility> prepared = executor.prepare(chosen, this::pickTargets);
        if (prepared != null && !chooseX(chosen.spellAbility())) {
            prepared = null;
        }
        if (prepared == null) {
            Logger.warn("LLM player {}: could not set up '{}' (targets or X could not be resolved)", player.getName(), chosen.describe());
            markFailed(chosen);
            return replans < MAX_REPLANS ? choosePriorityAction(replans + 1) : null;
        }
        record(ownTurn, ph, chosen.describe(), choice.reasoning());
        lastChosen = chosen;
        return prepared;
    }

    /** Shadow mode: the built-in AI decides; the agent's pick is compared with it and recorded beside it. */
    private List<SpellAbility> shadowPriority(GameAction agentPick, boolean ownTurn, PhaseHandler ph, String reasoning) {
        final List<SpellAbility> ai = super.chooseSpellAbilityToPlay();
        final SpellAbility aiFirst = ai == null || ai.isEmpty() ? null : ai.get(0);
        final SpellAbility mine = agentPick instanceof PriorityAction pa ? pa.spellAbility() : null;
        final boolean agreed = aiFirst == null ? mine == null : mine != null && sameAbility(aiFirst, mine);
        stats.shadowPriority.incrementAndGet();
        if (agreed) {
            stats.shadowPriorityAgreed.incrementAndGet();
        }
        final String played = aiFirst == null ? "passed" : "played " + aiFirst.getHostCard().getName() + " (#" + aiFirst.getHostCard().getId() + ")";
        final String suggested = mine == null ? "passing" : agentPick.describe();
        record(ownTurn, ph, "the built-in AI " + played + (agreed ? "" : "; you suggested " + suggested), reasoning);
        return ai;
    }

    private static boolean sameAbility(SpellAbility a, SpellAbility b) {
        if (a == b) {
            return true;
        }
        final Card ha = a.getHostCard();
        final Card hb = b.getHostCard();
        return ha != null && hb != null && ha.getId() == hb.getId() && a.isLandAbility() == b.isLandAbility()
                && a.isSpell() == b.isSpell() && java.util.Objects.equals(a.getDescription(), b.getDescription());
    }

    /**
     * The built-in AI's {@code playChosenSpellAbility} always reports success, even when paying the costs
     * failed and the ability was put back, so success is judged by whether anything actually happened.
     */
    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        final PriorityAction chosen = lastChosen;
        lastChosen = null;
        if (chosen == null) {
            return super.playChosenSpellAbility(sa); // not one of ours (built-in AI fallback)
        }
        final long before = signature(chosen.host());
        final int stackBefore = getGame().getStack().size();
        final int landsBefore = player.getLandsPlayedThisTurn();
        if (sa.isLandAbility()) {
            super.playChosenSpellAbility(sa);
        } else {
            playing = sa;
            try {
                playWithRollback(sa, this::completeTargets);
            } finally {
                playing = null;
            }
        }
        if (wasPlayed(sa, chosen, before, stackBefore, landsBefore)) {
            return true;
        }
        Logger.warn("LLM player {}: the engine did not play '{}'", player.getName(), chosen.describe());
        sa.setSkip(false);
        markFailed(chosen);
        return false;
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
        if (!attacker.equals(player)) {
            super.declareAttackers(attacker, combat);
            return;
        }
        try {
            if (declareAttackersWithAgent(combat)) {
                return;
            }
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: attack declaration failed, using the built-in AI", player.getName());
        }
        combat.clearAttackers();
        stats.fallbacksToAi.incrementAndGet();
        super.declareAttackers(attacker, combat);
    }

    private boolean declareAttackersWithAgent(Combat combat) {
        final ActionSet set = combatEnum.attacks(player, combat);
        if (set.isEmpty()) {
            return true; // nothing is able to attack: nothing to ask
        }
        if (consultationsThisTurn >= cfg.maxConsultationsPerTurn) {
            return false;
        }
        final AgentChoice choice = consult(DecisionKind.ATTACK, set,
                "Declare attackers. Choose any number of the 'Attack' options below (at most one per creature), "
                        + "or NONE to not attack. Creatures you leave out stay home as potential blockers.",
                c -> applyAttacks(set, c, combat));
        if (choice == null) {
            return false;
        }
        if (cfg.shadow) {
            shadowAttacks(set, choice, combat);
            return true;
        }
        record(true, getGame().getPhaseHandler(), "Declared attackers: " + describeAll(set, choice), choice.reasoning());
        return true;
    }

    /** Shadow mode: the agent's (already applied) attack is replaced by the built-in AI's, and the two are compared. */
    private void shadowAttacks(ActionSet set, AgentChoice choice, Combat combat) {
        final Map<Card, GameEntity> mine = new HashMap<>();
        for (Card c : combat.getAttackers()) {
            mine.put(c, combat.getDefenderByAttacker(c));
        }
        combat.clearAttackers();
        super.declareAttackers(player, combat);
        final Map<Card, GameEntity> ai = new HashMap<>();
        for (Card c : combat.getAttackers()) {
            ai.put(c, combat.getDefenderByAttacker(c));
        }
        stats.shadowAttacks.incrementAndGet();
        final boolean agreed = mine.equals(ai);
        if (agreed) {
            stats.shadowAttacksAgreed.incrementAndGet();
        }
        record(true, getGame().getPhaseHandler(), "the built-in AI attacked with " + names(ai.keySet())
                + (agreed ? "" : "; you suggested: " + describeAll(set, choice)), choice.reasoning());
    }

    private static String names(java.util.Collection<Card> cards) {
        if (cards.isEmpty()) {
            return "nothing";
        }
        final List<String> out = new ArrayList<>();
        for (Card c : cards) {
            out.add(c.getName() + " (#" + c.getId() + ")");
        }
        return String.join(", ", out);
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
        combat.clearAttackers();
        for (AttackAction a : attacks) {
            combat.addAttacker(a.attacker(), a.defender());
        }
        if (!CombatUtil.validateAttackers(combat)) {
            combat.clearAttackers();
            return "That attack declaration breaks a rule (for example a creature that must attack was left out).";
        }
        return null;
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        noteGameThread();
        if (!defender.equals(player)) {
            super.declareBlockers(defender, combat);
            return;
        }
        try {
            if (declareBlockersWithAgent(combat)) {
                return;
            }
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: block declaration failed, using the built-in AI", player.getName());
            undoAllBlocks(combat);
        }
        stats.fallbacksToAi.incrementAndGet();
        super.declareBlockers(defender, combat);
    }

    private boolean declareBlockersWithAgent(Combat combat) {
        final ActionSet set = combatEnum.blocks(player, combat);
        if (set.isEmpty()) {
            return true; // nothing is able to block: nothing to ask
        }
        if (consultationsThisTurn >= cfg.maxConsultationsPerTurn) {
            return false;
        }
        final AgentChoice choice = consult(DecisionKind.BLOCK, set,
                "Declare blockers. Choose any number of the 'Block' options below (each of your creatures blocks "
                        + "at most one attacker; several creatures may gang-block one attacker), or NONE to not block.",
                c -> applyBlocks(set, c, combat));
        if (choice == null) {
            return false;
        }
        if (cfg.shadow) {
            shadowBlocks(set, choice, combat);
            return true;
        }
        record(false, getGame().getPhaseHandler(), "Declared blockers: " + describeAll(set, choice), choice.reasoning());
        return true;
    }

    /** Shadow mode: the agent's (already applied) blocks are replaced by the built-in AI's, and the two are compared. */
    private void shadowBlocks(ActionSet set, AgentChoice choice, Combat combat) {
        final Map<Card, Card> mine = blocksOf(combat);
        undoAllBlocks(combat);
        super.declareBlockers(player, combat);
        final Map<Card, Card> ai = blocksOf(combat);
        stats.shadowBlocks.incrementAndGet();
        final boolean agreed = mine.equals(ai);
        if (agreed) {
            stats.shadowBlocksAgreed.incrementAndGet();
        }
        record(false, getGame().getPhaseHandler(), "the built-in AI blocked with " + names(ai.keySet())
                + (agreed ? "" : "; you suggested: " + describeAll(set, choice)), choice.reasoning());
    }

    /** Each of this player's blockers and the attacker it blocks. */
    private Map<Card, Card> blocksOf(Combat combat) {
        final Map<Card, Card> out = new HashMap<>();
        for (Card attacker : combat.getAttackers()) {
            for (Card blocker : combat.getBlockers(attacker)) {
                if (blocker.getController().equals(player)) {
                    out.put(blocker, attacker);
                }
            }
        }
        return out;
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

    // ---- choices ----------------------------------------------------------------------------------------

    /**
     * Asks the agent for the targets of one part of an ability, used when the built-in AI's setup left that
     * part without valid targets (the AI would not have played it this way, but the agent chose to).
     *
     * @return whether the part now holds a valid set of targets
     */
    private boolean pickTargets(SpellAbility part) {
        final List<GameObject> candidates = AiBridge.targetCandidates(part);
        final int min = Math.max(part.getMinTargets(), 1);
        final int max = Math.min(part.getMaxTargets(), candidates.size());
        if (candidates.isEmpty() || min > max) {
            return false;
        }
        final List<ChoiceOption<GameObject>> options = new ArrayList<>();
        for (GameObject target : candidates) {
            options.add(new ChoiceOption<>(target, PriorityActionEnumerator.targetLabel(player, target),
                    PriorityActionEnumerator.targetKey(target), PriorityActionEnumerator.targetKind(player, target)));
        }
        final ActionSet set = new ActionSet(options, List.of());
        final String count = min == max ? String.valueOf(min) : min + " to " + max;
        final String headline = "Choose the targets for " + PriorityActionEnumerator.subject(part.getRootAbility())
                + (part == part.getRootAbility() ? "" : " (the part: " + part.getDescription() + ")")
                + ". Pick " + count + " (ACTION id, or ACTIONS id, id).";
        final AgentChoice choice = consult(DecisionKind.CHOICE, set, headline, min, max,
                c -> applyTargets(part, set, c, min, max));
        if (choice == null) {
            part.resetTargets();
            return false;
        }
        return true;
    }

    private static String applyTargets(SpellAbility part, ActionSet set, AgentChoice choice, int min, int max) {
        final String problem = validatePicks(set, choice, min, max);
        if (problem != null) {
            return problem;
        }
        part.resetTargets();
        for (int id : choice.actionIds()) {
            final GameObject target = ((ChoiceOption<?>) set.byId(id)).payload() instanceof GameObject g ? g : null;
            if (target == null || !AiBridge.canTarget(part, target)) {
                part.resetTargets();
                return "[" + id + "] cannot be targeted together with the others you picked.";
            }
            part.getTargets().add(target);
        }
        if (!part.isTargetNumberValid()) {
            part.resetTargets();
            return "That set of targets is not valid for this ability.";
        }
        return null;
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

    private static final Set<String> AI_THREADS = Set.of("Game AI Eval", "LLM player AI setup");
    /** Numbers are offered one option each, up to this many; wider ranges go to the built-in AI. */
    private static final int MAX_NUMBER_OPTIONS = 21;

    private void noteGameThread() {
        if (gameThread == null) {
            gameThread = Thread.currentThread();
        }
    }

    /**
     * Whether a question may go to the agent: only real decisions of this game, made on the game's own thread. The
     * built-in AI asks the controller questions of its own while it evaluates plays on helper threads and in
     * simulated copies of the game; those get the AI's own answers.
     */
    private boolean onGameThread() {
        final Game game = getGame();
        if (game == null || game.isSimulationCopy() || game.isGameOver()) {
            return false;
        }
        final Thread t = Thread.currentThread();
        return gameThread != null ? t == gameThread : !AI_THREADS.contains(t.getName());
    }

    private boolean mayAsk() {
        return cfg.choices && !cfg.shadow && onGameThread();
    }

    /** Puts the question to the agent if it may be asked, and answers with the built-in AI if not or if it fails. */
    private <R> R askOr(String what, Supplier<R> agentAnswer, Supplier<R> aiAnswer) {
        if (!mayAsk()) {
            return aiAnswer.get();
        }
        try {
            final R answer = agentAnswer.get();
            if (answer != null) {
                return answer;
            }
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: {} failed, using the built-in AI", player.getName(), what);
            stats.fallbacksToAi.incrementAndGet();
        }
        return aiAnswer.get();
    }

    /**
     * Asks the agent to pick between {@code min} and {@code max} of the options.
     *
     * @param subject a few words naming the decision, for the turn's record
     * @return the picked payloads in the agent's order, or null if the agent gave no acceptable answer
     */
    @SuppressWarnings("unchecked")
    private <T> List<T> pick(String subject, String question, List<ChoiceOption<T>> options, int min, int max) {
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
        final AgentChoice choice = consult(DecisionKind.CHOICE, set, headline, lo, hi, c -> validatePicks(set, c, lo, hi));
        if (choice == null) {
            stats.fallbacksToAi.incrementAndGet();
            return null;
        }
        stats.choices.incrementAndGet();
        final List<T> out = new ArrayList<>();
        for (int id : choice.actionIds()) {
            out.add(((ChoiceOption<T>) set.byId(id)).payload());
        }
        final PhaseHandler ph = getGame().getPhaseHandler();
        record(ph.isPlayerTurn(player), ph, subject + ": " + describeAll(set, choice), choice.reasoning());
        return out;
    }

    private Boolean yesNo(String subject, String question, String yes, String no) {
        final List<Boolean> answer = pick(subject, question,
                List.of(ChoiceLabels.plain(Boolean.TRUE, yes, "yes"), ChoiceLabels.plain(Boolean.FALSE, no, "no")), 1, 1);
        return answer == null ? null : answer.get(0);
    }

    private List<ChoiceOption<Card>> cardOptions(Iterable<Card> cards, boolean seen) {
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

    private static String about(SpellAbility sa) {
        return sa == null || sa.getHostCard() == null ? "" : " (" + PriorityActionEnumerator.subject(sa.getRootAbility()) + ")";
    }

    private static String plural(int n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    // mulligans

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        noteGameThread();
        return askOr("the mulligan decision", () -> {
            final String who = firstPlayer == null ? "" : player.equals(firstPlayer) ? " You play first." : " " + firstPlayer.getName() + " plays first.";
            final String keep = cardsToReturn > 0
                    ? "Keep this hand, then put " + plural(cardsToReturn, "card") + " from it on the bottom of your library"
                    : "Keep this hand";
            return yesNo("Opening hand", "Your opening hand is the hand shown under YOU." + who
                    + " Keep it, or mulligan (shuffle it away and draw a new hand of seven)?", keep, "Mulligan");
        }, () -> super.mulliganKeepHand(firstPlayer, cardsToReturn));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        return askOr("the mulligan bottom", () -> {
            final List<Card> bottom = pick("Put on the bottom after the mulligan",
                    "You kept the hand. Choose " + plural(cardsToReturn, "card") + " to put on the bottom of your library.",
                    cardOptions(hand, true), cardsToReturn, cardsToReturn);
            return bottom == null ? null : new CardCollection(bottom);
        }, () -> super.tuckCardsViaMulligan(hand, cardsToReturn));
    }

    // modes and X

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        final boolean ours = playing != null && sa != null && sa.getRootAbility() == playing.getRootAbility();
        if (!ours || allowRepeat || possible == null || possible.size() <= 1 || min >= possible.size()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        return askOr("the choice of modes", () -> {
            final List<ChoiceOption<AbilitySub>> options = new ArrayList<>();
            for (int i = 0; i < possible.size(); i++) {
                options.add(ChoiceLabels.plain(possible.get(i), ChoiceLabels.mode(possible.get(i)), "m" + i));
            }
            final List<AbilitySub> modes = pick("Modes of " + PriorityActionEnumerator.subject(sa),
                    "Choose the modes of " + PriorityActionEnumerator.subject(sa) + ".", options, Math.max(min, 1), num);
            if (modes == null) {
                return null;
            }
            // Targets come with the modes the built-in AI set up; a mode it did not pick may hold stale ones, so its
            // targets are cleared and chosen once the modes are on the spell (completeTargets).
            final List<AbilitySub> aiModes = sa.getChosenList();
            for (AbilitySub mode : modes) {
                if (aiModes == null || !aiModes.contains(mode)) {
                    mode.resetTargets();
                }
            }
            return new ArrayList<>(modes);
        }, () -> super.chooseModeForAbility(sa, possible, min, num, allowRepeat));
    }

    /**
     * Lets the agent choose X for the ability it is about to cast, once the built-in AI has set the ability up with
     * its own X. Targets are chosen again where the new X leaves a part without a valid set.
     *
     * @return false if the ability could not be set up with the agent's X
     */
    private boolean chooseX(SpellAbility sa) {
        final SpellAbility root = sa.getRootAbility();
        if (!mayAsk() || !root.costHasManaX() || root.getXManaCostPaid() == null) {
            return true;
        }
        for (SpellAbility part = root; part != null; part = part.getSubAbility()) {
            if (part.isDividedAsYouChoose()) {
                return true; // the AI's division of damage or counters goes with its X
            }
        }
        final int aiX = root.getXManaCostPaid();
        final int max;
        try {
            max = Math.max(aiX, AiBridge.maxX(root, player));
        } catch (RuntimeException e) {
            Logger.warn(e, "LLM player {}: could not work out the largest X", player.getName());
            return true;
        }
        if (max <= 0) {
            return true;
        }
        final int hi = Math.max(aiX, Math.min(max, MAX_NUMBER_OPTIONS - 1));
        final List<ChoiceOption<Integer>> options = new ArrayList<>();
        for (int x = 0; x <= hi; x++) {
            options.add(ChoiceLabels.plain(x, "X = " + x, "x" + x));
        }
        final Integer x = askOr("the choice of X", () -> {
            final List<Integer> picked = pick("X for " + PriorityActionEnumerator.subject(root),
                    "Choose X for " + PriorityActionEnumerator.subject(root) + ". You can pay for X up to " + max + ".",
                    options, 1, 1);
            return picked == null ? null : picked.get(0);
        }, () -> aiX);
        if (x == aiX) {
            return true;
        }
        root.setXManaCostPaid(x);
        for (SpellAbility part = root; part != null; part = part.getSubAbility()) {
            if (part.usesTargeting() && !part.isTargetNumberValid()) {
                part.resetTargets();
                if (!pickTargets(part) || !part.isTargetNumberValid()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Run once the modes are on the spell and before its costs are paid: a part left without valid targets (a mode the
     * built-in AI did not set up) gets them from the agent, and a part whose targets another player chooses is handed
     * to that player, as the built-in AI does. A part that still has no valid targets makes the engine refuse the
     * spell, which the caller takes back.
     */
    private void completeTargets(SpellAbility root) {
        for (SpellAbility part = root; part != null; part = part.getSubAbility()) {
            if (part.hasParam("TargetingPlayer") && part.getTargetingPlayer() != null) {
                part.clearTargets();
                part.getTargetingPlayer().getController().chooseTargetsFor(part);
                if (!ComputerUtilCost.canPayCost(root, player, false)) {
                    part.resetTargets();
                    root.setSkip(true);
                    return;
                }
            } else if (part.usesTargeting() && !part.isTargetNumberValid()) {
                part.resetTargets();
                pickTargets(part);
            }
        }
    }

    // numbers, colors, yes or no

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (max - min + 1 > MAX_NUMBER_OPTIONS || max <= min) {
            return super.chooseNumber(sa, title, min, max);
        }
        final List<Integer> numbers = new ArrayList<>();
        for (int n = min; n <= max; n++) {
            numbers.add(n);
        }
        return askOr("a number", () -> pickNumber(sa, title, numbers), () -> super.chooseNumber(sa, title, min, max));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> options, Player relatedPlayer) {
        if (options == null || options.size() <= 1 || options.size() > MAX_NUMBER_OPTIONS) {
            return super.chooseNumber(sa, title, options, relatedPlayer);
        }
        return askOr("a number", () -> pickNumber(sa, title, options), () -> super.chooseNumber(sa, title, options, relatedPlayer));
    }

    private Integer pickNumber(SpellAbility sa, String title, List<Integer> numbers) {
        final List<ChoiceOption<Integer>> options = new ArrayList<>();
        for (int n : numbers) {
            options.add(ChoiceLabels.plain(n, String.valueOf(n), "n" + n));
        }
        final List<Integer> picked = pick("Number" + about(sa), "Choose a number" + about(sa) + ": " + title, options, 1, 1);
        return picked == null ? null : picked.get(0);
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (colors == null || colors.countColors() < 2) {
            return super.chooseColor(message, sa, colors);
        }
        return askOr("a color", () -> {
            final List<ChoiceOption<Byte>> options = new ArrayList<>();
            for (MagicColor.Color color : colors) {
                options.add(ChoiceLabels.plain(color.getColorMask(), color.getName(), "k" + color.getShortName()));
            }
            final List<Byte> picked = pick("Color" + about(sa), "Choose a color" + about(sa) + ": " + message, options, 1, 1);
            return picked == null ? null : picked.get(0);
        }, () -> super.chooseColor(message, sa, colors));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
                                 Card cardToShow, Map<String, Object> params) {
        return askOr("a yes-or-no question", () -> {
            final String yes = options != null && options.size() == 2 ? options.get(0) : "Yes";
            final String no = options != null && options.size() == 2 ? options.get(1) : "No";
            return yesNo("Question" + about(sa), (message == null || message.isBlank() ? "Do you want to do this?" : message.trim()) + about(sa), yes, no);
        }, () -> super.confirmAction(sa, mode, message, options, cardToShow, params));
    }

    /**
     * Optional ("you may") triggers whose ability has no targets are the agent's to accept or decline. Those with
     * targets stay with the built-in AI, which sets the targets up together with the decision.
     */
    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (wrapper.isMandatory()) {
            return true;
        }
        final SpellAbility sa = wrapper.getWrappedAbility();
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            if (part.usesTargeting()) {
                return super.confirmTrigger(wrapper);
            }
        }
        return askOr("an optional trigger", () -> yesNo("Optional trigger" + about(sa),
                "A triggered ability of " + PriorityActionEnumerator.cardLabel(sa.getHostCard()) + " is optional: "
                        + ChoiceLabels.mode(sa) + " Use it?", "Yes, use it", "No"),
                () -> super.confirmTrigger(wrapper));
    }

    // cards, players and other objects

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
                                                   int max, boolean isOptional, Map<String, Object> params) {
        final int lo = isOptional ? 0 : min;
        if (sourceList == null || sourceList.isEmpty() || (lo >= sourceList.size() && max >= sourceList.size())) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        return askOr("a choice of cards", () -> {
            final List<Card> picked = pick("Cards" + about(sa), choiceQuestion(title, sa), cardOptions(sourceList, false), lo, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
                                                                SpellAbility sa, String title, boolean isOptional,
                                                                Player targetedPlayer, Map<String, Object> params) {
        if (optionList == null || optionList.isEmpty() || (optionList.size() == 1 && !isOptional)) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        final boolean seen = delayedReveal != null;
        final List<T> picked = askOr("a choice", () -> {
            final List<ChoiceOption<T>> options = new ArrayList<>();
            for (T e : optionList) {
                options.add(ChoiceLabels.entity(player, e, seen || e instanceof Card c && shownForChoice(c)));
            }
            return pick("Choice" + about(sa), choiceQuestion(title, sa), options, isOptional ? 0 : 1, 1);
        }, () -> null);
        if (picked == null) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        if (delayedReveal != null) {
            reveal(delayedReveal);
        }
        return picked.isEmpty() ? null : picked.get(0);
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
                                                                  DelayedReveal delayedReveal, SpellAbility sa, String title,
                                                                  Player targetedPlayer, Map<String, Object> params) {
        if (optionList == null || optionList.isEmpty() || (min >= optionList.size() && max >= optionList.size())) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        final boolean seen = delayedReveal != null;
        final List<T> picked = askOr("a choice", () -> {
            final List<ChoiceOption<T>> options = new ArrayList<>();
            for (T e : optionList) {
                options.add(ChoiceLabels.entity(player, e, seen || e instanceof Card c && shownForChoice(c)));
            }
            return pick("Choice" + about(sa), choiceQuestion(title, sa), options, min, max);
        }, () -> null);
        if (picked == null) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        if (delayedReveal != null) {
            reveal(delayedReveal);
        }
        return picked;
    }

    private static String choiceQuestion(String title, SpellAbility sa) {
        return (title == null || title.isBlank() ? "Choose" : title.trim()) + about(sa) + ".";
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
                                                          String message) {
        if (validTargets == null || validTargets.isEmpty() || (min >= validTargets.size() && max >= validTargets.size())) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        return askOr("a sacrifice", () -> {
            final List<Card> picked = pick("Sacrifice" + about(sa),
                    "Choose what to sacrifice" + about(sa) + (message == null || message.isBlank() ? "." : ": " + message.trim()),
                    cardOptions(validTargets, false), min, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> super.choosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max,
                                                   DelayedReveal delayedReveal) {
        if (validCards == null || validCards.isEmpty() || (min >= validCards.size() && max >= validCards.size())) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        }
        return askOr("a discard", () -> {
            final String whose = player.equals(p) ? "from your hand" : "from " + p.getName() + "'s hand";
            final List<Card> picked = pick("Discard" + about(sa), "Choose the cards to discard " + whose + about(sa) + ".",
                    cardOptions(validCards, true), min, max);
            return picked == null ? null : new CardCollection(picked);
        }, () -> super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        final CardCollectionView hand = player.getCardsIn(ZoneType.Hand);
        if (numDiscard <= 0 || numDiscard >= hand.size()) {
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        return askOr("the cleanup discard", () -> {
            final List<Card> picked = pick("Discard to hand size",
                    "Your hand is over its maximum size. Choose " + plural(numDiscard, "card") + " to discard.",
                    cardOptions(hand, true), numDiscard, numDiscard);
            return picked == null ? null : new CardCollection(picked);
        }, () -> super.chooseCardsToDiscardToMaximumHandSize(numDiscard));
    }

    // the top of the library

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        return arrange(topN, "Scry", "on the bottom of your library", () -> super.arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        return arrange(topN, "Surveil", "into your graveyard", () -> super.arrangeForSurveil(topN));
    }

    private ImmutablePair<CardCollection, CardCollection> arrange(CardCollection topN, String what, String away,
                                                                  Supplier<ImmutablePair<CardCollection, CardCollection>> ai) {
        if (topN == null || topN.isEmpty()) {
            return ai.get();
        }
        return askOr(what.toLowerCase(), () -> {
            final List<Card> moved = pick(what, what + " " + topN.size() + ": choose the cards to put " + away
                    + "; the rest stay on top in the order listed.", cardOptions(topN, true), 0, topN.size());
            if (moved == null) {
                return null;
            }
            final CardCollection top = new CardCollection(topN);
            top.removeAll(moved);
            return ImmutablePair.of(top, new CardCollection(moved));
        }, ai);
    }

    // mana

    /**
     * The agent chooses which of the available mana sources pay the cost; the built-in AI then taps them (picking the
     * mana abilities and colors) with every other source held back. Where the AI would tap every source anyway, or
     * the mana pool pays, there is nothing to choose and nobody is asked.
     */
    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt,
                               ManaConversionMatrix matrix, boolean effect) {
        if (!cfg.manaPayment || cfg.shadow || !onGameThread() || toPay == null || toPay.isNoCost() || toPay.isZero()) {
            return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
        }
        List<Card> use = null;
        try {
            use = chooseManaSources(toPay, sa, effect);
        } catch (RuntimeException | StackOverflowError e) {
            Logger.warn(e, "LLM player {}: choosing mana sources failed, the built-in AI pays", player.getName());
            stats.fallbacksToAi.incrementAndGet();
        }
        if (use == null) {
            return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
        }
        stats.manaPayments.incrementAndGet();
        return AiBridge.withOnlySources(getAi(), player, use,
                () -> super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect));
    }

    private List<Card> chooseManaSources(ManaCost toPay, SpellAbility sa, boolean effect) {
        final CardCollection available = AiBridge.manaSources(player);
        final CardCollection aiPlan = AiBridge.aiManaPlan(toPay, sa, player, effect);
        if (available.isEmpty() || aiPlan == null || aiPlan.isEmpty() || new HashSet<>(aiPlan).size() >= available.size()) {
            return null;
        }
        final Set<Card> aiTaps = new HashSet<>(aiPlan);
        final List<ChoiceOption<Card>> options = new ArrayList<>();
        for (Card c : available) {
            final String makes = AiBridge.manaText(c);
            options.add(new ChoiceOption<>(c, ChoiceLabels.cardText(player, c, true) + (makes.isEmpty() ? "" : " | makes: " + makes),
                    "c" + c.getId(), PriorityActionEnumerator.targetKind(player, c), aiTaps.contains(c) ? 1 : 0));
        }
        final ActionSet set = new ActionSet(options, List.of());
        final StringBuilder suggestion = new StringBuilder();
        for (GameAction a : set.actions()) {
            if (a.weight() > 0) {
                suggestion.append(suggestion.length() == 0 ? "" : ", ").append(a.id());
            }
        }
        final String question = "Pay " + toPay + about(sa) + ": choose the mana sources to tap; the others stay untapped."
                + " One way that pays: " + suggestion + ". Pick 1 to " + options.size() + " (ACTIONS id, id).";
        final AgentChoice choice = consult(DecisionKind.CHOICE, set, question, 1, options.size(), c -> {
            final String problem = validatePicks(set, c, 1, options.size());
            if (problem != null) {
                return problem;
            }
            final List<Card> use = sources(set, c);
            return AiBridge.canPayWith(getAi(), player, use, toPay, sa, effect) ? null
                    : "Those sources cannot pay " + toPay + ". Pick sources that make enough mana of the right colors.";
        });
        if (choice == null) {
            stats.fallbacksToAi.incrementAndGet();
            return null;
        }
        return sources(set, choice);
    }

    private static List<Card> sources(ActionSet set, AgentChoice choice) {
        final List<Card> out = new ArrayList<>();
        for (int id : choice.actionIds()) {
            out.add((Card) ((ChoiceOption<?>) set.byId(id)).payload());
        }
        return out;
    }

    // ---- consulting the agent ---------------------------------------------------------------------------

    /**
     * Builds the prompt for this decision, asks the agent and validates the answer, re-asking up to
     * {@code maxRetries} times with the problem spelled out.
     *
     * If the agent reports that its context window overflowed, the conversation is thrown away and the decision
     * is put to a fresh session with a compact full prompt (once; if even that does not fit, the AI decides).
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
        final PhaseHandler ph = getGame().getPhaseHandler();
        final boolean ownTurn = ph.isPlayerTurn(player);
        final String sessionKey = player.getName() + "-T" + ph.getTurn() + (ownTurn ? "-own" : "-resp");
        SessionState session = ctx.session(sessionKey);
        final String newTurnPlan = makePlans(ph, ownTurn);

        boolean compact = false;
        boolean fresh = session.isNew();
        session.checkpoint();
        String prompt = fresh
                ? prompts.full(player, kind, set, ctx.memory(), session, headline, false)
                : (newTurnPlan.isEmpty() ? "" : prompts.planNotice(newTurnPlan)) + prompts.delta(player, kind, set, session, headline);

        consultationsThisTurn++;
        stats.consultations.incrementAndGet();
        final DecisionContext context = decisionContext(kind, set, headline, ph, ownTurn);

        int invalid = 0;
        boolean sessionStarted = false;
        while (invalid <= cfg.maxRetries) {
            final AgentChoice choice;
            try {
                choice = agent.decide(new AgentRequest(session.key(), !sessionStarted && fresh, kind, prompt, set.actions(),
                        minPicks, maxPicks, context.retry(invalid)));
            } catch (ContextOverflowException e) {
                if (compact) {
                    Logger.warn("LLM player {}: even a compact prompt does not fit the model's context ({})", player.getName(), e.getMessage());
                    return null;
                }
                Logger.info("LLM player {}: context window overflow ({}); restarting the session with a compact prompt", player.getName(), e.getMessage());
                stats.contextRestarts.incrementAndGet();
                compact = true;
                session = ctx.restartSession(sessionKey);
                fresh = true;
                session.checkpoint();
                sessionStarted = false;
                invalid = 0;
                prompt = prompts.full(player, kind, set, ctx.memory(), session, headline, true);
                continue;
            } catch (RuntimeException | StackOverflowError e) {
                Logger.warn(e, "LLM player {}: agent failed on a {} decision", player.getName(), kind);
                if (!sessionStarted) {
                    session.rollback(); // the model never saw this prompt: the next one must carry the full context again
                }
                return null;
            }
            sessionStarted = true;
            if (choice == null) {
                invalid++;
                prompt = prompts.retry("No answer was given.", set);
                stats.invalidAnswers.incrementAndGet();
                continue;
            }
            final String problem = validator.apply(choice);
            if (problem == null) {
                return choice;
            }
            invalid++;
            stats.invalidAnswers.incrementAndGet();
            prompt = prompts.retry(problem, set);
        }
        return null;
    }

    /**
     * Asks for the game plan at the first decision of the game and for the turn plan at the first decision of an own
     * turn from the first main phase on (so the plan sees the card drawn). A plan made in the middle of an open
     * session is returned, so the next prompt of that session can carry it; otherwise the full prompt does.
     */
    private String makePlans(PhaseHandler ph, boolean ownTurn) {
        if (!cfg.plans) {
            return "";
        }
        if (ctx.needsGamePlan()) {
            final String plan = ctx.makeGamePlan(ph.getTurn(), prompts.situation(player, ctx.memory()));
            if (!plan.isEmpty()) {
                stats.plans.incrementAndGet();
            }
        }
        final PhaseType phase = ph.getPhase();
        if (ownTurn && phase != null && !phase.isBefore(PhaseType.MAIN1) && ctx.needsTurnPlan(ph.getTurn())) {
            final String plan = ctx.makeTurnPlan(ph.getTurn(), prompts.situation(player, ctx.memory()));
            if (!plan.isEmpty()) {
                stats.plans.incrementAndGet();
                return plan;
            }
        }
        return "";
    }

    private DecisionContext decisionContext(DecisionKind kind, ActionSet set, String headline, PhaseHandler ph, boolean ownTurn) {
        final Game game = getGame();
        final boolean opponentOnStack = !game.getStack().isEmpty()
                && !player.equals(game.getStack().peekAbility().getActivatingPlayer());
        final boolean main = ownTurn && ph.getPhase() != null && ph.getPhase().isMain();
        return new DecisionContext(0, ph.getTurn(), ownTurn, main, opponentOnStack, headline,
                () -> prompts.snapshot(player, kind, set, ctx.memory(), headline));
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
