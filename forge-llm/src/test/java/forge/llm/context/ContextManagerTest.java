package forge.llm.context;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.PlanRequest;

public class ContextManagerTest {

    /** Records what it was asked and returns predictable plans. */
    private static final class FakeAgent implements DecisionAgent {
        final List<String> endedSessions = new ArrayList<>();
        final List<PlanRequest> plans = new ArrayList<>();
        boolean failPlans;
        AgentChoice planChoice;
        String threats = "";
        String newGamePlan = "";

        @Override
        public forge.llm.agent.PlanAnswer planAndDecide(PlanRequest request) {
            return new forge.llm.agent.PlanAnswer(plan(request), request.decision() == null ? null : planChoice, threats, newGamePlan);
        }

        @Override
        public String plan(PlanRequest request) {
            plans.add(request);
            if (failPlans) {
                throw new IllegalStateException("strategist unavailable");
            }
            return " P(" + request.kind() + "@" + request.turn() + ") ";
        }

        @Override
        public AgentChoice decide(AgentRequest request) {
            return AgentChoice.pass("");
        }

        @Override
        public void endSession(String sessionKey) {
            endedSessions.add(sessionKey);
        }
    }

    private FakeAgent agent;
    private ContextManager ctx;

    @BeforeMethod
    public void setUp() {
        agent = new FakeAgent();
        ctx = new ContextManager("Alice", agent);
    }

    /** The notes of a turn go into the memory as they were written. */
    @Test
    public void theNotesOfATurnAreKeptWordForWord() {
        ctx.onOwnTurnBegan();
        ctx.record(true, "T1 Main: Play land  (reason: develop)");
        ctx.record(true, "T1 Main: Cast Bear  (reason: a blocker)");
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().previousTurnNotes(),
                "[In that turn]\nT1 Main: Play land  (reason: develop)\nT1 Main: Cast Bear  (reason: a blocker)");

        ctx.onOwnTurnBegan();
        ctx.record(true, "T3 Main: Attack");
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().previousTurnNotes(), "[In that turn]\nT3 Main: Attack", "the notes of the last turn only");
    }

    /** What was decided in the opponents' turns is shown word for word from the next own turn on, and stays with that turn's notes. */
    @Test
    public void theNotesOfTheOpponentsTurnsAreKeptWordForWord() {
        ctx.record(false, "T2 End step: Cast Counterspell  (reason: it wins them the game)");
        assertEquals(ctx.memory().instantNotes(), "", "shown from the next own turn on");

        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().instantNotes(), "T2 End step: Cast Counterspell  (reason: it wins them the game)");
        ctx.record(true, "T3 Main: Play land");
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().instantNotes(), "");
        assertEquals(ctx.memory().previousTurnNotes(), "[Before that turn]\n"
                + "T2 End step: Cast Counterspell  (reason: it wins them the game)\n\n[In that turn]\nT3 Main: Play land");
    }

    /** What only this player was shown stays in its memory for the whole game and is in the notes of its turn. */
    @Test
    public void whatThePlayerWasShownIsRememberedAndNoted() {
        ctx.sawSomething(true, "T3 Main: Revealed from Bob's hand: Lightning Bolt");
        ctx.sawSomething(false, "T4 Upkeep: Bob chose Goblin");
        assertEquals(ctx.memory().seen(), List.of("T3 Main: Revealed from Bob's hand: Lightning Bolt", "T4 Upkeep: Bob chose Goblin"));

        ctx.onOwnTurnEnded();
        assertTrue(ctx.memory().previousTurnNotes().contains("Lightning Bolt"), ctx.memory().previousTurnNotes());
        ctx.onOwnTurnBegan();
        assertTrue(ctx.memory().instantNotes().contains("Bob chose Goblin"), ctx.memory().instantNotes());
        assertEquals(ctx.memory().seen().size(), 2, "it stays for the prompts of later turns");
    }

    @Test
    public void sameKeyKeepsTheSessionOpenAndNewKeyClosesTheOld() {
        SessionState a = ctx.session("T1-own");
        assertSame(ctx.session("T1-own"), a);
        SessionState b = ctx.session("T2-resp");
        assertNotSame(a, b);
        assertEquals(agent.endedSessions, List.of("T1-own"));
    }

    @Test
    public void theSessionOfAnOwnTurnIsClosedWhenTheTurnEnds() {
        ctx.onOwnTurnBegan();
        ctx.session("T1-own");
        ctx.record(true, "T1 Main: Play land");
        ctx.onOwnTurnEnded();
        assertTrue(agent.endedSessions.contains("T1-own"));
    }

    @Test
    public void aTurnInWhichNothingWasNotedKeepsTheOldNotes() {
        ctx.onOwnTurnBegan();
        ctx.record(true, "T1 Main: Play land");
        ctx.onOwnTurnEnded();

        ctx.onOwnTurnBegan();
        ctx.onOwnTurnEnded(); // the player had nothing to do and was never asked anything
        assertEquals(ctx.memory().previousTurnNotes(), "[In that turn]\nT1 Main: Play land", "the notes of the last turn with decisions are kept");
    }

    @Test
    public void noInstantActivityMeansNoInstantNotes() {
        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().instantNotes(), "");
    }

    @Test
    public void theGamePlanIsAskedForOnceAndKeptAllGame() {
        assertTrue(ctx.needsGamePlan());
        assertEquals(ctx.makeGamePlan(1, "situation"), "P(GAME@1)");
        assertFalse(ctx.needsGamePlan());
        ctx.onOwnTurnBegan();
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().gamePlan(), "P(GAME@1)");
        assertEquals(agent.plans.size(), 1);
        assertEquals(ctx.plansMade(), 1);
    }

    /**
     * A plan made for a decision before the draw step (in the upkeep) is made again at the first decision after the
     * draw, with a note that the first one did not see the card drawn.
     */
    @Test
    public void aTurnPlanMadeBeforeTheDrawIsMadeAgainAfterIt() {
        ctx.makeGamePlan(1, "situation");
        ctx.onOwnTurnBegan();
        assertTrue(ctx.needsTurnPlan(3, false), "the first decision of the turn gets a plan, whatever its step");
        ctx.makeTurnPlan(3, "the board in the upkeep", false);
        assertFalse(ctx.needsTurnPlan(3, false), "one plan before the draw");
        assertTrue(ctx.needsTurnPlan(3, true), "and one more once the card is drawn");
        ctx.makeTurnPlan(3, "the board in the main phase", true);
        assertFalse(ctx.needsTurnPlan(3, true));
        assertFalse(ctx.needsTurnPlan(3, false));
        assertEquals(agent.plans.size(), 3);
        assertFalse(agent.plans.get(1).situation().contains("before your draw step"), agent.plans.get(1).situation());
        assertTrue(agent.plans.get(2).situation().startsWith("the board in the main phase"), agent.plans.get(2).situation());
        assertTrue(agent.plans.get(2).situation().contains("was made before your draw step"), agent.plans.get(2).situation());
        assertEquals(agent.plans.get(2).priorPlan(), "P(GAME@1)");
    }

    /**
     * In another player's turn the strategist writes one plan, at the first decision where the player can respond.
     * It is kept for that turn only.
     */
    @Test
    public void aResponsePlanIsMadeOncePerOpponentTurnAndKeptForThatTurnOnly() {
        ctx.makeGamePlan(1, "situation");
        assertTrue(ctx.needsResponsePlan(4));
        assertEquals(ctx.makeResponsePlan(4, "their spell is on the stack"), "P(RESPONSE@4)");
        assertFalse(ctx.needsResponsePlan(4), "one per turn");
        assertEquals(ctx.memory().responsePlan(), "P(RESPONSE@4)");
        assertEquals(agent.plans.get(1).kind(), PlanRequest.Kind.RESPONSE);
        assertEquals(agent.plans.get(1).priorPlan(), "P(GAME@1)", "made with the game plan in view");

        ctx.atTurn(4);
        assertEquals(ctx.memory().responsePlan(), "P(RESPONSE@4)", "still that turn");
        ctx.atTurn(5);
        assertEquals(ctx.memory().responsePlan(), "", "another turn: the plan is gone");
        assertTrue(ctx.needsResponsePlan(5), "an extra turn of the same opponent gets a plan of its own");
    }

    /** A plan made at a decision may come with the strategist's answer to that decision; it is handed out once. */
    @Test
    public void aPlanMadeAtADecisionKeepsTheStrategistsAnswerForThatDecisionOnly() {
        agent.planChoice = AgentChoice.of(2, "counter it");
        final PlanRequest.Decision decision = new PlanRequest.Decision(List.of(), 1, 1);
        ctx.makeResponsePlan(4, "their spell is on the stack", decision);
        assertEquals(agent.plans.get(0).decision(), decision, "the agent is given the decision");
        assertEquals(ctx.takePlannedChoice().actionIds(), List.of(2));
        assertNull(ctx.takePlannedChoice(), "it answers one decision");

        ctx.makeTurnPlan(5, "board", true);
        assertNull(ctx.takePlannedChoice(), "a plan made without a decision brings no answer");
    }

    /**
     * The strategist's threat note is not part of a turn's plan: it stays in the memory through the turns that follow,
     * with the turn it was written in, until the strategist writes the next one.
     */
    @Test
    public void theThreatNoteOfATurnPlanIsKeptUntilTheNextOneIsWritten() {
        assertEquals(ctx.memory().threats(), "");
        ctx.onOwnTurnBegan();
        agent.threats = " Bob: one more artifact makes two Constructs. ";
        ctx.makeTurnPlan(3, "board");
        assertEquals(ctx.memory().threats(), "Bob: one more artifact makes two Constructs.");
        assertEquals(ctx.memory().threatsTurn(), 3);
        ctx.onOwnTurnEnded();
        ctx.atTurn(4);
        ctx.onOtherTurnEnded();
        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().threats(), "Bob: one more artifact makes two Constructs.", "it outlives the turn it was written in");
        agent.threats = "Bob is out of cards; Carol's commander is two hits from lethal.";
        ctx.makeTurnPlan(5, "board");
        assertEquals(ctx.memory().threats(), "Bob is out of cards; Carol's commander is two hits from lethal.");
        assertEquals(ctx.memory().threatsTurn(), 5);
    }

    /** In another player's turn the strategist leaves the note empty to keep it, or writes it again. */
    @Test
    public void aResponsePlanWithAnEmptyThreatNoteKeepsTheOldOne() {
        ctx.onOwnTurnBegan();
        agent.threats = "Bob: one more artifact makes two Constructs.";
        ctx.makeTurnPlan(3, "board");
        ctx.onOwnTurnEnded();
        agent.threats = "";
        ctx.atTurn(4);
        ctx.makeResponsePlan(4, "their spell is on the stack");
        assertEquals(ctx.memory().threats(), "Bob: one more artifact makes two Constructs.", "an empty note changes nothing");
        assertEquals(ctx.memory().threatsTurn(), 3);
        agent.threats = "Bob just found a second Synthesizer.";
        ctx.atTurn(5);
        ctx.makeResponsePlan(5, "their spell is on the stack");
        assertEquals(ctx.memory().threats(), "Bob just found a second Synthesizer.");
        assertEquals(ctx.memory().threatsTurn(), 5);
    }

    /** A game plan the strategist writes with a turn plan takes the old one's place, for the memory and for later plans. */
    @Test
    public void aTurnPlanMayReplaceTheGamePlan() {
        ctx.makeGamePlan(1, "situation");
        assertEquals(ctx.memory().gamePlanTurn(), 0, "the first game plan is the one from the start of the game");
        ctx.onOwnTurnBegan();
        ctx.makeTurnPlan(3, "board");
        assertEquals(ctx.memory().gamePlan(), "P(GAME@1)", "an empty game plan in the answer keeps the one there is");
        ctx.onOwnTurnEnded();
        ctx.onOwnTurnBegan();
        agent.newGamePlan = " Race Bob; stop helping him. ";
        ctx.makeTurnPlan(5, "board");
        assertEquals(ctx.memory().gamePlan(), "Race Bob; stop helping him.");
        assertEquals(ctx.memory().gamePlanTurn(), 5);
        ctx.onOwnTurnEnded();
        ctx.onOwnTurnBegan();
        agent.newGamePlan = "";
        ctx.makeTurnPlan(7, "board");
        assertEquals(agent.plans.get(3).priorPlan(), "Race Bob; stop helping him.", "later plans are made with the new one in view");
        assertEquals(ctx.memory().gamePlanTurn(), 5);
    }

    /** Only a turn plan may replace the game plan: the first game plan and a plan for another player's turn do not. */
    @Test
    public void aGamePlanFromAResponsePlanIsIgnored() {
        agent.newGamePlan = "Something else entirely.";
        agent.threats = "A note written before anything was seen.";
        ctx.makeGamePlan(1, "situation");
        assertEquals(ctx.memory().gamePlan(), "P(GAME@1)");
        assertEquals(ctx.memory().threats(), "", "the game plan is made before there is anything to forecast");
        ctx.atTurn(2);
        ctx.makeResponsePlan(2, "their spell is on the stack");
        assertEquals(ctx.memory().gamePlan(), "P(GAME@1)");
        assertEquals(ctx.memory().gamePlanTurn(), 0);
    }

    @Test
    public void aTurnPlanCarriesTheGamePlanAndEndsWithItsTurn() {
        ctx.makeGamePlan(1, "situation");
        ctx.onOwnTurnBegan();
        assertTrue(ctx.needsTurnPlan(3));
        ctx.makeTurnPlan(3, "board");
        assertFalse(ctx.needsTurnPlan(3));
        assertEquals(ctx.memory().turnPlan(), "P(TURN@3)");
        assertEquals(agent.plans.get(1).priorPlan(), "P(GAME@1)", "the turn plan is made with the game plan in view");
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().turnPlan(), "", "a turn plan is dropped when its turn ends");
        assertTrue(ctx.needsTurnPlan(5));
    }

    /**
     * A turn plan also says what to do on the opponents' turns that follow (what to block with, what to keep). When
     * the turn ends it stays in memory as the plan of the last turn, until the player's next turn begins.
     */
    @Test
    public void aTurnPlanStaysAsTheLastTurnsPlanUntilThePlayersNextTurn() {
        ctx.makeTurnPlan(3, "board");
        assertEquals(ctx.memory().lastTurnPlan(), "", "during its own turn it is the plan for this turn only");

        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().turnPlan(), "");
        assertEquals(ctx.memory().lastTurnPlan(), "P(TURN@3)", "kept for the opponents' turns");
        ctx.onOtherTurnEnded();
        assertEquals(ctx.memory().lastTurnPlan(), "P(TURN@3)", "through every opponent's turn");

        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().lastTurnPlan(), "", "the next own turn gets a plan of its own");
    }

    @Test
    public void aFailedPlanIsNoPlanAndIsNotAskedForAgainThatTurn() {
        agent.failPlans = true;
        assertEquals(ctx.makeGamePlan(1, "situation"), "");
        assertFalse(ctx.needsGamePlan(), "a failed game plan is not retried at every decision");
        assertEquals(ctx.makeTurnPlan(1, "board"), "");
        assertFalse(ctx.needsTurnPlan(1));
        assertEquals(ctx.plansMade(), 0);
    }
}
