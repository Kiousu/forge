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
import forge.llm.agent.SummaryRequest;

public class ContextManagerTest {

    /** Records what it was asked and returns predictable summaries. */
    private static final class FakeAgent implements DecisionAgent {
        final List<SummaryRequest> summaries = new ArrayList<>();
        final List<String> endedSessions = new ArrayList<>();
        boolean failSummaries;
        final List<PlanRequest> plans = new ArrayList<>();
        boolean failPlans;
        AgentChoice planChoice;

        @Override
        public forge.llm.agent.PlanAnswer planAndDecide(PlanRequest request) {
            return new forge.llm.agent.PlanAnswer(plan(request), request.decision() == null ? null : planChoice);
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
        public String summarize(SummaryRequest request) {
            summaries.add(request);
            if (failSummaries) {
                throw new IllegalStateException("model unavailable");
            }
            return "S(" + request.kind() + "#" + summaries.size() + ")";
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

    /**
     * The summary names the cards the player holds, and the notes only say what was done: the hand as it is goes to
     * the summarizer with them. In a real game a summary listed a card as held that had been revealed and left behind.
     */
    @Test
    public void theSummarizerIsGivenTheHandAsItIs() {
        ctx.record(true, "T7 Main: revealed Wasteland, Polluted Delta; took Polluted Delta");
        ctx.onOwnTurnEnded("Force of Will (#96); Polluted Delta (#112)");
        final String turn = agent.summaries.get(0).transcript();
        assertTrue(turn.contains("[Your hand at the end of this turn: these cards and no others]\nForce of Will (#96); Polluted Delta (#112)"), turn);
        assertTrue(turn.indexOf("[This turn]") < turn.indexOf("[Your hand at the end"), "after the notes: " + turn);

        ctx.record(false, "T8 Upkeep: passed");
        ctx.onOwnTurnBegan("Force of Will (#96)");
        final String instant = agent.summaries.get(1).transcript();
        assertTrue(instant.contains("[Your hand now: these cards and no others]\nForce of Will (#96)"), instant);
    }

    /** What only this player was shown stays in its memory for the whole game and reaches the turn summary. */
    @Test
    public void whatThePlayerWasShownIsRememberedAndSummarized() {
        ctx.sawSomething(true, "T3 Main: Revealed from Bob's hand: Lightning Bolt");
        ctx.sawSomething(false, "T4 Upkeep: Bob chose Goblin");
        assertEquals(ctx.memory().seen(), List.of("T3 Main: Revealed from Bob's hand: Lightning Bolt", "T4 Upkeep: Bob chose Goblin"));

        ctx.onOwnTurnEnded();
        assertTrue(agent.summaries.get(0).transcript().contains("Lightning Bolt"), agent.summaries.get(0).transcript());
        ctx.onOwnTurnBegan();
        assertTrue(agent.summaries.get(1).transcript().contains("Bob chose Goblin"), agent.summaries.get(1).transcript());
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
    public void ownTurnIsCompressedAtTurnEndAndCarriedForward() {
        ctx.onOwnTurnBegan();
        ctx.session("T1-own");
        ctx.record(true, "T1 Main: Play land");
        ctx.onOwnTurnEnded();

        assertEquals(ctx.memory().previousTurnSummary(), "S(TURN#1)");
        assertEquals(agent.summaries.get(0).kind(), SummaryRequest.Kind.TURN);
        assertTrue(agent.summaries.get(0).transcript().contains("T1 Main: Play land"));
        assertEquals(agent.summaries.get(0).priorSummary(), "");
        assertTrue(agent.endedSessions.contains("T1-own"));

        ctx.onOwnTurnBegan();
        ctx.record(true, "T3 Main: Cast Bear");
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().previousTurnSummary(), "S(TURN#2)");
        assertEquals(agent.summaries.get(1).priorSummary(), "S(TURN#1)", "the older summary is handed on so memory carries forward");
        assertTrue(!agent.summaries.get(1).transcript().contains("Play land"), "only the new turn is in the transcript");
    }

    @Test
    public void instantActionsAreCompressedWhenTheNextOwnTurnBegins() {
        ctx.record(false, "T2 End step: Cast Counterspell");
        assertEquals(ctx.memory().instantSummary(), "", "nothing is compressed before the turn begins");

        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().instantSummary(), "S(INSTANT_ACTIONS#1)");
        assertTrue(agent.summaries.get(0).transcript().contains("Cast Counterspell"));

        // folded into the turn summary when that turn ends
        ctx.onOwnTurnEnded();
        assertEquals(ctx.memory().instantSummary(), "");
        assertTrue(agent.summaries.get(1).transcript().contains("S(INSTANT_ACTIONS#1)"));
    }

    @Test
    public void aTurnInWhichNothingWasRecordedCostsNoModelCallAndKeepsTheOldMemory() {
        ctx.onOwnTurnBegan();
        ctx.record(true, "T1 Main: Play land");
        ctx.onOwnTurnEnded();
        assertEquals(agent.summaries.size(), 1);

        ctx.onOwnTurnBegan();
        ctx.onOwnTurnEnded(); // the player had nothing to do and was never asked anything
        assertEquals(agent.summaries.size(), 1, "an empty transcript is not worth a model call");
        assertEquals(ctx.memory().previousTurnSummary(), "S(TURN#1)", "the last real summary is kept");
    }

    @Test
    public void noInstantActivityMeansNoInstantSummaryAndNoModelCall() {
        ctx.onOwnTurnBegan();
        assertEquals(ctx.memory().instantSummary(), "");
        assertTrue(agent.summaries.isEmpty());
    }

    @Test
    public void failingSummarizerFallsBackToTheRawTail() {
        agent.failSummaries = true;
        ctx.onOwnTurnBegan();
        ctx.record(true, "T1 Main: Play land");
        ctx.onOwnTurnEnded();
        assertTrue(ctx.memory().previousTurnSummary().contains("Play land"));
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
