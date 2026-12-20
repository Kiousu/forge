package forge.llm.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.Test;

import forge.llm.action.ActionSet;
import forge.llm.action.ChoiceOption;
import forge.llm.action.GameAction;
import forge.llm.action.PassAction;

public class ReplayAgentTest {

    /** Counts what reaches the live agent and answers with the last option. */
    private static final class Live implements DecisionAgent {
        private final List<String> calls = new ArrayList<>();

        @Override
        public AgentChoice decide(AgentRequest request) {
            calls.add("decide " + request.sessionKey());
            return AgentChoice.of(request.options().get(request.options().size() - 1).id(), "live");
        }

        @Override
        public String summarize(SummaryRequest request) {
            calls.add("summarize");
            return "a live summary";
        }

        @Override
        public String plan(PlanRequest request) {
            calls.add("plan");
            return "a live plan";
        }
    }

    private static List<GameAction> options(String... descriptions) {
        final List<GameAction> actions = new ArrayList<>();
        actions.add(new PassAction("Pass priority"));
        for (String d : descriptions) {
            actions.add(new ChoiceOption<>(d, d, d, GameAction.TargetKind.NONE));
        }
        return new ActionSet(actions, List.of()).actions();
    }

    private static String logged(List<GameAction> options) {
        final StringBuilder sb = new StringBuilder();
        for (GameAction a : options) {
            sb.append(sb.length() == 0 ? "" : "\\n").append('[').append(a.id()).append("] ").append(a.describe());
        }
        return sb.toString();
    }

    private static AgentRequest request(String session, List<GameAction> options) {
        return new AgentRequest(session, false, DecisionKind.PRIORITY, "the prompt", options);
    }

    private static List<String> aLog(List<GameAction> options) {
        return List.of(
                "{\"seq\":1,\"kind\":\"game-start\"}",
                "{\"seq\":2,\"kind\":\"model-call\",\"seat\":\"A\",\"purpose\":\"game plan\",\"plan\":\"win with fliers\"}",
                "{\"seq\":3,\"kind\":\"request\",\"seat\":\"A\",\"session\":\"A-T1-own\",\"options\":\"" + logged(options) + "\"}",
                "{\"seq\":4,\"kind\":\"model-call\",\"seat\":\"A\",\"tier\":\"The fast model\",\"ids\":[0]}",
                "{\"seq\":5,\"kind\":\"refused\",\"seat\":\"A\",\"ids\":[7],\"reasoning\":\"a wrong id\"}",
                "{\"seq\":6,\"kind\":\"request\",\"seat\":\"A\",\"session\":\"A-T1-own\",\"options\":\"" + logged(options) + "\"}",
                "{\"seq\":7,\"kind\":\"answer\",\"seat\":\"A\",\"ids\":[1],\"reasoning\":\"the logged reason\"}",
                "{\"seq\":8,\"kind\":\"model-call\",\"seat\":\"A\",\"purpose\":\"summary of the turn\",\"summary\":\"I cast a flier\"}",
                "{\"seq\":9,\"kind\":\"request\",\"seat\":\"B\",\"session\":\"B-T1-resp\",\"options\":\"" + logged(options) + "\"}",
                "{\"seq\":10,\"kind\":\"answer\",\"seat\":\"B\",\"ids\":[0],\"reasoning\":\"\"}");
    }

    @Test
    public void theLoggedCallsAreAnsweredFromTheLogAndTheLiveAgentPlaysFromThePointOn() {
        final List<GameAction> options = options("Cast a flier");
        final Live live = new Live();
        final List<String> problems = new ArrayList<>();
        final ReplayAgent agent = new ReplayAgent(aLog(options), 9, live, problems::add);

        assertEquals(agent.plan(new PlanRequest(PlanRequest.Kind.GAME, "A", 1, "the situation", "")), "win with fliers");
        assertEquals(agent.decide(request("A-T1-own", options)).actionIds(), List.of(7), "a refused answer is given again");
        final AgentChoice second = agent.decide(request("A-T1-own", options));
        assertEquals(second.actionIds(), List.of(1));
        assertEquals(second.reasoning(), "the logged reason");
        assertEquals(agent.summarize(new SummaryRequest(SummaryRequest.Kind.TURN, "A", "notes", "")), "I cast a flier");
        assertTrue(live.calls.isEmpty(), "nothing reached the live agent yet: " + live.calls);
        assertFalse(agent.handedOver());

        assertEquals(agent.decide(request("B-T1-resp", options)).reasoning(), "live", "seq 9 is the point: the live agent answers");
        assertTrue(agent.handedOver());
        assertEquals(agent.replayed(), 4);
        assertEquals(agent.plan(new PlanRequest(PlanRequest.Kind.TURN, "B", 2, "the situation", "")), "a live plan");
        assertTrue(problems.isEmpty(), problems.toString());
    }

    @Test
    public void aLoggedResponsePlanIsReplayedForAResponsePlanRequest() {
        final Live live = new Live();
        final List<String> problems = new ArrayList<>();
        final ReplayAgent agent = new ReplayAgent(List.of(
                "{\"seq\":1,\"kind\":\"model-call\",\"seat\":\"A\",\"purpose\":\"response plan\",\"plan\":\"counter the Vault\"}"),
                5, live, problems::add);
        assertEquals(agent.plan(new PlanRequest(PlanRequest.Kind.RESPONSE, "A", 4, "the situation", "")), "counter the Vault");
        assertTrue(problems.isEmpty(), problems.toString());
        assertTrue(live.calls.isEmpty(), live.calls.toString());
    }

    @Test
    public void aCallThatIsNotTheNextOneInTheLogIsReportedAndTheLiveAgentTakesOver() {
        final List<GameAction> options = options("Cast a flier");
        final Live live = new Live();
        final List<String> problems = new ArrayList<>();
        final ReplayAgent agent = new ReplayAgent(aLog(options), 9, live, problems::add);
        agent.plan(new PlanRequest(PlanRequest.Kind.GAME, "A", 1, "the situation", ""));

        final AgentChoice choice = agent.decide(request("A-T1-own", options("Cast something else")));

        assertEquals(problems.size(), 1, problems.toString());
        assertTrue(problems.get(0).contains("seq 3"), problems.get(0));
        assertTrue(problems.get(0).contains("Cast something else"), problems.get(0));
        assertEquals(choice.reasoning(), "live");
        assertTrue(agent.handedOver());
    }

    @Test
    public void aLogCutOffInTheMiddleOfALineIsReadUpToThere() {
        final List<GameAction> options = options("Cast a flier");
        final List<String> lines = new ArrayList<>(aLog(options));
        lines.add("{\"seq\":11,\"kind\":\"request\",\"seat\":\"A\",\"sess");
        final Live live = new Live();
        final ReplayAgent agent = new ReplayAgent(lines, 100, live, p -> { });

        agent.plan(new PlanRequest(PlanRequest.Kind.GAME, "A", 1, "the situation", ""));
        agent.decide(request("A-T1-own", options));
        agent.decide(request("A-T1-own", options));
        agent.summarize(new SummaryRequest(SummaryRequest.Kind.TURN, "A", "notes", ""));
        assertEquals(agent.decide(request("B-T1-resp", options)).actionIds(), List.of(0));
        assertFalse(agent.handedOver());
        assertEquals(agent.decide(request("A-T2-own", options)).reasoning(), "live", "the log has nothing more");
        assertTrue(agent.handedOver());
    }
}
