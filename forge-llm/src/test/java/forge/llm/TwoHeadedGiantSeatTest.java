package forge.llm;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.event.GameEventTurnBegan;
import forge.game.event.GameEventTurnEnded;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.llm.action.ActionSet;
import forge.llm.action.GameAction;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.PlanRequest;
import forge.llm.agent.stub.HeuristicStubAgent;
import forge.llm.context.Memory;
import forge.llm.control.LlmPlayerConfig;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.control.PlayerControllerLlm;
import forge.llm.prompt.PromptBuilder;
import forge.llm.run.GameLauncher;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.util.MyRandom;

/**
 * The model seat in Two-Headed Giant (CR 805, 810): two teammates take one turn together, attack and block as one
 * team, share a life total and see each other's hands. Seats a1 and a2 are team A, b1 and b2 team B.
 */
public class TwoHeadedGiantSeatTest {
    private static final String PRECONS = "../forge-gui/res/quest/precons/";

    @BeforeClass
    public void initializeForge() {
        ForgeForTests.initialize();
    }

    /** Answers from a script: passes priority, attacks and blocks with the options that match, and takes the first choices offered. */
    private static final class Scripted implements DecisionAgent {
        final List<AgentRequest> requests = Collections.synchronizedList(new ArrayList<>());
        final List<PlanRequest> planRequests = Collections.synchronizedList(new ArrayList<>());
        Predicate<String> attacks = option -> false;
        Predicate<String> blocks = option -> false;
        String plan = "";

        @Override
        public AgentChoice decide(AgentRequest request) {
            requests.add(request);
            final Predicate<String> wanted = request.kind() == DecisionKind.ATTACK ? attacks
                    : request.kind() == DecisionKind.BLOCK ? blocks : null;
            if (wanted != null) {
                final List<Integer> ids = new ArrayList<>();
                final List<String> used = new ArrayList<>();
                for (GameAction option : request.options()) {
                    // one option per creature: its name and id open the description
                    final String creature = option.describe().substring(0, option.describe().indexOf(')') + 1);
                    if (wanted.test(option.describe()) && !used.contains(creature)) {
                        used.add(creature);
                        ids.add(option.id());
                    }
                }
                return AgentChoice.of(ids, "scripted");
            }
            if (request.kind() == DecisionKind.PRIORITY) {
                return AgentChoice.pass("scripted");
            }
            final List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < request.minPicks(); i++) {
                ids.add(request.options().get(i).id());
            }
            return AgentChoice.of(ids, "scripted");
        }

        @Override
        public String plan(PlanRequest request) {
            planRequests.add(request);
            return plan;
        }

        List<AgentRequest> asked(DecisionKind kind) {
            final List<AgentRequest> out = new ArrayList<>();
            synchronized (requests) {
                for (AgentRequest r : requests) {
                    if (r.kind() == kind) {
                        out.add(r);
                    }
                }
            }
            return out;
        }
    }

    private static LlmPlayerConfig config() {
        final LlmPlayerConfig cfg = LlmGameIntegrationTest.testConfig();
        cfg.plans = false;
        return cfg;
    }

    private record Table(Game game, Map<String, LobbyPlayerLlm> seats) {
        Player player(String name) {
            return game.getPlayers().stream().filter(p -> p.getName().equals(name)).findFirst().orElseThrow();
        }
    }

    /** A Two-Headed Giant game in team A's first main phase; the named seats are model seats, the others Forge's AI. */
    private static Table twoHeadedGiant(Map<String, DecisionAgent> agents, LlmPlayerConfig cfg) {
        final String[] names = {"a1", "a2", "b1", "b2"};
        final List<RegisteredPlayer> players = new ArrayList<>();
        final Map<String, LobbyPlayerLlm> seats = new HashMap<>();
        for (int i = 0; i < names.length; i++) {
            final RegisteredPlayer rp = new RegisteredPlayer(new Deck());
            if (agents.containsKey(names[i])) {
                final LobbyPlayerLlm llm = new LobbyPlayerLlm(names[i], agents.get(names[i]), cfg);
                seats.put(names[i], llm);
                rp.setPlayer(llm);
            } else {
                rp.setPlayer(GamePlayerUtil.createAiPlayer(names[i], i));
            }
            rp.setTeamNumber(i / 2);
            rp.setStartingLife(30);
            players.add(rp);
        }
        final GameRules rules = new GameRules(GameType.Constructed);
        rules.addAppliedVariant(GameType.TwoHeadedGiant);
        final Game game = new Game(players, rules, new Match(rules, players, "Test"));
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, game.getPlayers().get(0));
        game.getPhaseHandler().onStackResolved();
        for (Player p : game.getPlayers()) {
            for (int i = 0; i < 10; i++) {
                put(p, ZoneType.Library, "Runeclaw Bear");
            }
            p.updateOpponentsForView();
        }
        return new Table(game, seats);
    }

    private static Card put(Player owner, ZoneType zone, String name) {
        final Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), owner);
        card.setGameTimestamp(owner.getGame().getNextTimestamp());
        owner.getZone(zone).add(card);
        card.setSickness(false);
        return card;
    }

    private static void playUntil(Game game, PhaseType phase) {
        int steps = 0;
        do {
            game.getPhaseHandler().mainLoopStep();
        } while (!game.isGameOver() && !game.getPhaseHandler().is(phase) && ++steps < 500);
        assertTrue(game.getPhaseHandler().is(phase), "the game did not reach " + phase);
    }

    private static long count(Player p, String subtype) {
        return p.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getType().hasSubtype(subtype)).count();
    }

    private static String snapshot(Player me) {
        return new PromptBuilder(0).snapshot(me, DecisionKind.PRIORITY, ActionSet.empty(), Memory.NONE, "What now?");
    }

    /**
     * A team puts its triggers on the stack in one order, chosen by its first player (CR 805.7), but each trigger stays
     * its controller's: the choices in it are that player's, and so is what it makes.
     */
    @Test
    public void aTeammatesTriggerStaysItsControllersAndSoDoItsTokens() {
        final Scripted first = new Scripted();
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", second), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        put(a2, ZoneType.Battlefield, "Hero of Bladehold");
        second.attacks = option -> option.contains("Hero of Bladehold") && option.contains("b1");

        playUntil(t.game(), PhaseType.COMBAT_DECLARE_BLOCKERS);

        assertEquals(count(a2, "Soldier"), 2, "the tokens of a2's Hero of Bladehold are a2's");
        assertEquals(count(a1, "Soldier"), 0, "the teammate who ordered the triggers got the tokens");
        final String whom = "Choose which defender to attack";
        assertTrue(second.asked(DecisionKind.CHOICE).stream().anyMatch(r -> r.prompt().contains(whom)),
                "a2 chooses whom its own tokens attack");
        assertFalse(first.asked(DecisionKind.CHOICE).stream().anyMatch(r -> r.prompt().contains(whom)),
                "a1 was asked a choice of a2's trigger");
        // the team's first player orders the team's triggers (CR 805.7), and is told whose each one is
        final AgentRequest order = first.asked(DecisionKind.CHOICE).stream()
                .filter(r -> r.prompt().contains("Several abilities of your team go on the stack at once")).findFirst().orElseThrow();
        assertTrue(order.options().stream().allMatch(o -> o.describe().contains("(your teammate a2's)")), order.options().toString());
    }

    /** Each teammate adds their own creatures to the team's one attack (CR 805.10b): neither declaration removes the other's. */
    @Test
    public void bothTeammatesAttackersAreInTheTeamsAttack() {
        final Scripted first = new Scripted();
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", second), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        final Card bear1 = put(a1, ZoneType.Battlefield, "Grizzly Bears");
        final Card bear2 = put(a2, ZoneType.Battlefield, "Grizzly Bears");
        first.attacks = option -> option.contains("b1");
        second.attacks = option -> option.contains("b1");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, a1);
        final Combat combat = new Combat(a1);

        a1.getController().declareAttackers(a1, combat);
        a2.getController().declareAttackers(a2, combat);

        assertTrue(combat.isAttacking(bear2), "a2's own attacker");
        assertTrue(combat.isAttacking(bear1), "a1's attacker was removed by a2's declaration");
    }

    /** A teammate that declares no attack leaves the other's attackers in. */
    @Test
    public void aTeammateWhoStaysHomeLeavesTheOthersAttackersIn() {
        final Scripted first = new Scripted();
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", second), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        final Card bear1 = put(a1, ZoneType.Battlefield, "Grizzly Bears");
        put(a2, ZoneType.Battlefield, "Grizzly Bears");
        first.attacks = option -> option.contains("b1");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, a1);
        final Combat combat = new Combat(a1);

        a1.getController().declareAttackers(a1, combat);
        a2.getController().declareAttackers(a2, combat);

        assertTrue(combat.isAttacking(bear1), "a1's attacker was removed when a2 declared no attack");
        assertEquals(combat.getAttackers().size(), 1);
    }

    /**
     * A creature of the teammate's that must attack is the teammate's to declare: the first to declare is not refused
     * for leaving it out.
     */
    @Test
    public void aTeammatesCreatureThatMustAttackDoesNotRefuseTheFirstDeclaration() {
        final Scripted first = new Scripted();
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", second), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        final Card bear = put(a1, ZoneType.Battlefield, "Grizzly Bears");
        final Card juggernaut = put(a2, ZoneType.Battlefield, "Juggernaut");
        t.game().getAction().checkStaticAbilities();
        first.attacks = option -> option.contains("b1");
        second.attacks = option -> option.contains("b1");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, a1);
        final Combat combat = new Combat(a1);

        a1.getController().declareAttackers(a1, combat);
        a2.getController().declareAttackers(a2, combat);

        assertEquals(first.asked(DecisionKind.ATTACK).size(), 1, "a1's legal declaration was refused and asked again");
        assertEquals(t.seats().get("a1").stats().defaults.get(), 0);
        assertTrue(combat.isAttacking(bear));
        assertTrue(combat.isAttacking(juggernaut));
    }

    /** A player can block a creature that attacks their teammate (CR 805.10d): the model is offered those blocks. */
    @Test
    public void aTeammateIsOfferedBlocksAgainstAttackersOfTheOtherHead() {
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("b1", new Scripted(), "b2", second), config());
        final Player a1 = t.player("a1");
        final Player b1 = t.player("b1");
        final Player b2 = t.player("b2");
        final Card attacker = put(a1, ZoneType.Battlefield, "Grizzly Bears");
        final Card spider = put(b2, ZoneType.Battlefield, "Giant Spider");
        second.blocks = option -> option.contains("Giant Spider");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, a1);
        final Combat combat = new Combat(a1);
        combat.addAttacker(attacker, b1);

        b2.getController().declareBlockers(b2, combat);

        final List<AgentRequest> asked = second.asked(DecisionKind.BLOCK);
        assertEquals(asked.size(), 1, "b2 was not asked to block for the team");
        assertTrue(combat.isBlocking(spider), "the block was not declared");
        assertTrue(asked.get(0).prompt().contains("the attackers deal 2 combat damage to your team: its life goes from 30 to 28"),
                asked.get(0).prompt());
    }

    /** When the team's block is declared again (CR 805.10d), a seat's new answer replaces its earlier one. */
    @Test
    public void aBlockDeclaredAgainReplacesTheFirstOne() {
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("b1", new Scripted(), "b2", second), config());
        final Player a1 = t.player("a1");
        final Player b1 = t.player("b1");
        final Player b2 = t.player("b2");
        final Card attacker = put(a1, ZoneType.Battlefield, "Grizzly Bears");
        final Card spider = put(b2, ZoneType.Battlefield, "Giant Spider");
        second.blocks = option -> option.contains("Giant Spider");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, a1);
        final Combat combat = new Combat(a1);
        combat.addAttacker(attacker, b1);

        b2.getController().declareBlockers(b2, combat);
        b2.getController().declareBlockers(b2, combat);

        assertEquals(second.asked(DecisionKind.BLOCK).size(), 2, "one question for each declaration, and no refusal");
        assertEquals(t.seats().get("b2").stats().invalidAnswers.get(), 0);
        assertEquals(t.seats().get("b2").stats().defaults.get(), 0);
        assertEquals(combat.getBlockers(attacker).size(), 1);
        assertTrue(combat.isBlocking(spider));
    }

    /**
     * The game refuses a team's block that is illegal as a whole and has the team declare again (CR 805.10d): one
     * creature on an attacker with menace, when the teammate adds no second one. The seat is told why, and after three
     * declarations it withdraws its own blocks, so the combat goes on.
     */
    @Test(timeOut = 120_000)
    public void aTeamBlockTheRulesKeepRefusingIsGivenUpAfterThreeDeclarations() {
        final Scripted attacking = new Scripted();
        final Scripted blocking = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", attacking, "a2", new Scripted(), "b1", blocking, "b2", new Scripted()), config());
        final Player a1 = t.player("a1");
        final Player b1 = t.player("b1");
        final Card brute = put(a1, ZoneType.Battlefield, "Boggart Brute");
        put(b1, ZoneType.Battlefield, "Grizzly Bears");
        attacking.attacks = option -> option.contains("Boggart Brute") && option.contains("b1");
        // the same half of a block every time; the limit of ten only ends the test where the seat never gives up
        blocking.blocks = option -> option.contains("Grizzly Bears") && blocking.asked(DecisionKind.BLOCK).size() <= 10;

        playUntil(t.game(), PhaseType.COMBAT_END);

        final List<AgentRequest> asked = blocking.asked(DecisionKind.BLOCK);
        assertEquals(asked.size(), 3, "declarations of a block the rules refuse");
        assertTrue(asked.get(1).prompt().contains("cannot be blocked with 1 creatures"),
                "the seat was not told why the team's block was refused: " + asked.get(1).prompt());
        assertEquals(t.seats().get("b1").stats().defaults.get(), 1);
        assertTrue(brute.isTapped(), "the Brute did not attack");
        assertEquals(b1.getLife(), 27, "the unblocked Brute's 3 damage to the team");
    }

    /** The teammate is named as a teammate, here and on the board, and only the other team is called opponents. */
    @Test
    public void theTeammateIsCalledATeammateAndNotAnOpponent() {
        final Table t = twoHeadedGiant(Map.of("a1", new Scripted(), "a2", new Scripted()), config());
        final Player a1 = t.player("a1");
        final Card bear = put(t.player("a2"), ZoneType.Battlefield, "Grizzly Bears");
        bear.setSickness(true);

        final String prompt = snapshot(a1);

        assertTrue(prompt.contains("Opponents: b1, b2."), prompt);
        assertTrue(prompt.contains("Teammate: a2."), prompt);
        assertTrue(prompt.contains("### TEAMMATE: a2"), prompt);
        assertFalse(prompt.contains("### OPPONENT: a2"), prompt);
        assertEquals(prompt.split("### OPPONENT", -1).length - 1, 2, "the two players of the other team");
        assertTrue(prompt.contains("It is YOUR TEAM's turn"), prompt);
        final String line = prompt.lines().filter(l -> l.contains("(#" + bear.getId() + ")")).findFirst().orElseThrow();
        assertTrue(line.contains("summoning sick"), "a creature the teammate got this turn cannot attack either: " + line);
    }

    /** In the other team's turn the board says so, and does not call it the turn of an opponent only by its first player. */
    @Test
    public void theOtherTeamsTurnIsCalledTheOpponentsTurn() {
        final Table t = twoHeadedGiant(Map.of("b1", new Scripted()), config());

        final String prompt = snapshot(t.player("b1"));

        assertTrue(prompt.contains("It is the OPPONENTS' turn"), prompt);
    }

    /** Teammates may look at each other's hands (CR 810.5): the teammate's hand is on the board, an opponent's is not. */
    @Test
    public void theTeammatesHandIsShownAndAnOpponentsIsNot() {
        final Table t = twoHeadedGiant(Map.of("a1", new Scripted(), "a2", new Scripted(), "b1", new Scripted()), config());
        final Card counterspell = put(t.player("a2"), ZoneType.Hand, "Counterspell");

        final String teammate = snapshot(t.player("a1"));
        final String opponent = snapshot(t.player("b1"));

        assertTrue(teammate.contains("Hand: Counterspell (#" + counterspell.getId() + ")"), teammate);
        assertTrue(teammate.contains("- Counterspell: "), "and its text is in the card reference: " + teammate);
        assertFalse(opponent.contains("Counterspell"), opponent);
    }

    /** Teammates may talk their play through: each seat reads the plans its teammate's strategist has written. */
    @Test
    public void theTeammatesPlansAreShownToTheSeatAndToItsStrategist() {
        final Scripted first = new Scripted();
        final Scripted second = new Scripted();
        first.plan = "PLAN-OF-A1";
        second.plan = "PLAN-OF-A2";
        final LlmPlayerConfig cfg = LlmGameIntegrationTest.testConfig();
        cfg.planDecides = false;
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", second), cfg);
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        put(a1, ZoneType.Battlefield, "Grizzly Bears");
        put(a2, ZoneType.Battlefield, "Grizzly Bears");
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, a1);
        final Combat combat = new Combat(a1);

        a1.getController().declareAttackers(a1, combat);
        a2.getController().declareAttackers(a2, combat);

        final String asked = second.asked(DecisionKind.ATTACK).get(0).prompt();
        assertTrue(asked.contains("## Your teammate a1's plans"), asked);
        assertTrue(asked.contains("PLAN-OF-A1"), asked);
        final PlanRequest turnPlan = second.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).findFirst().orElseThrow();
        assertTrue(turnPlan.situation().contains("PLAN-OF-A1"), "a2's strategist plans with a1's plan in view: " + turnPlan.situation());
        assertFalse(first.asked(DecisionKind.ATTACK).get(0).prompt().contains("PLAN-OF-A2"), "a2 had no plan yet when a1 was asked");
    }

    /** A teammate's spell on the stack is not an opponent's: the decision is not routed as a response to an opponent. */
    @Test
    public void aTeammatesSpellOnTheStackIsNotAnOpponents() {
        final Scripted first = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", first, "a2", new Scripted()), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        put(a1, ZoneType.Battlefield, "Mountain");
        put(a1, ZoneType.Hand, "Shock");
        final SpellAbility bolt = put(a2, ZoneType.Hand, "Lightning Bolt").getFirstSpellAbility();
        bolt.setActivatingPlayer(a2);
        bolt.getTargets().add(t.player("b1"));
        t.game().getStack().add(bolt);

        a1.getController().chooseSpellAbilityToPlay();

        final List<AgentRequest> asked = first.asked(DecisionKind.PRIORITY);
        assertEquals(asked.size(), 1, "a1 can respond with Shock and is asked");
        assertFalse(asked.get(0).context().opponentItemOnStack(), "a2's Lightning Bolt was taken for an opponent's spell");
    }

    /** The team's turn is the turn of both its players: the second one's notes of it become its memory too. */
    @Test
    public void theSecondTeammateKeepsItsNotesOfTheTeamsTurn() {
        final Scripted second = new Scripted();
        final Table t = twoHeadedGiant(Map.of("a1", new Scripted(), "a2", second), config());
        final Player a1 = t.player("a1");
        final Player a2 = t.player("a2");
        put(a2, ZoneType.Battlefield, "Grizzly Bears");
        second.attacks = option -> option.contains("b1");
        t.game().fireEvent(new GameEventTurnBegan(a1.getView(), 1));
        t.game().getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, a1);

        a2.getController().declareAttackers(a2, new Combat(a1));
        t.game().fireEvent(new GameEventTurnEnded());

        final String notes = ((PlayerControllerLlm) a2.getController()).context().memory().previousTurnNotes();
        assertTrue(notes.contains("Declared attackers: Attack with Grizzly Bears"), "a2's notes of the team's turn: '" + notes + "'");
    }

    /** A whole game: two model seats as one team against two of Forge's AI, played to the end without a default or a refused action. */
    @Test
    public void aTwoHeadedGiantGameWithAModelTeamRunsToItsEnd() {
        MyRandom.setRandom(new java.util.Random(63));
        final String[] decks = {"Aerodoom.dck", "Air Forces.dck", "Bait and Bludgeon.dck", "Spirit Gale.dck"};
        final String[] names = {"a1", "a2", "b1", "b2"};
        final List<RegisteredPlayer> players = new ArrayList<>();
        final List<LobbyPlayerLlm> seats = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            final RegisteredPlayer rp = new RegisteredPlayer(DeckSerializer.fromFile(new File(PRECONS + decks[i])));
            if (i < 2) {
                final LobbyPlayerLlm llm = new LobbyPlayerLlm(names[i], new HeuristicStubAgent(), LlmGameIntegrationTest.testConfig());
                seats.add(llm);
                rp.setPlayer(llm);
            } else {
                rp.setPlayer(GamePlayerUtil.createAiPlayer(names[i], i));
            }
            rp.setTeamNumber(i / 2);
            rp.setStartingLife(30);
            players.add(rp);
        }
        final GameRules rules = new GameRules(GameType.Constructed);
        rules.addAppliedVariant(GameType.TwoHeadedGiant);

        final GameLauncher.Result result = GameLauncher.play(new Match(rules, players, "LLM test"), 300);

        assertFalse(result.timedOut(), "the game hit the time limit - a seat probably wedged it");
        assertTrue(result.game().isGameOver());
        for (LobbyPlayerLlm llm : seats) {
            final String ctx = llm.getName() + " " + llm.stats();
            assertTrue(llm.stats().consultations.get() > 0, ctx);
            assertEquals(llm.stats().failedExecutions.get(), 0, "an offered action failed - " + ctx);
            assertEquals(llm.stats().invalidAnswers.get(), 0, ctx);
            assertEquals(llm.stats().defaults.get(), 0, ctx);
        }
    }
}
