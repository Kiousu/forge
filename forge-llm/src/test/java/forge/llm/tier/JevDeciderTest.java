package forge.llm.tier;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.time.Duration;
import java.util.List;

import org.testng.annotations.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.llm.action.ActionSet;
import forge.llm.action.ChoiceOption;
import forge.llm.action.GameAction;
import forge.llm.action.PassAction;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionContext;
import forge.llm.agent.DecisionKind;

public class JevDeciderTest {

    static List<GameAction> options(int n, boolean withPass) {
        final List<GameAction> list = new java.util.ArrayList<>();
        if (withPass) {
            list.add(new PassAction("Pass priority"));
        }
        for (int i = 1; i <= n; i++) {
            list.add(new ChoiceOption<>(i, "Option " + i, "opt" + i, GameAction.TargetKind.NONE));
        }
        return new ActionSet(list, List.of()).actions();
    }

    static DecisionContext context(String headline) {
        return new DecisionContext(0, 3, true, true, false, headline, () -> "STATE");
    }

    @Test
    public void aPriorityDecisionIsOneChoiceOverEveryOption() throws Exception {
        try (FakeServer jev = new FakeServer(r -> FakeServer.Response.ok(
                "{\"answers\":{\"q\":{\"type\":\"choice\",\"choice\":\"o2\",\"confidence\":0.83}},\"usage\":{\"input_tokens\":1200}}"))) {
            final JevDecider decider = new JevDecider(new JevClient(jev.url(), "/v1/systemone", "key", "jev-latest"));
            final AgentRequest req = new AgentRequest("s", true, DecisionKind.PRIORITY, "prompt", options(3, true), 1, 1,
                    context("You have priority."));
            final JevDecider.Decision d = decider.decide(req, "STATE", Duration.ofSeconds(5));
            assertEquals(d.choice().actionIds(), List.of(2));
            assertEquals(d.confidence(), 0.83, 1e-9);
            assertEquals(d.inputTokens(), 1200);

            final FakeServer.Received sent = jev.received.get(0);
            assertEquals(sent.path(), "/v1/systemone");
            assertEquals(sent.header("Authorization"), "Bearer key");
            final JsonObject body = JsonParser.parseString(sent.body()).getAsJsonObject();
            assertEquals(body.get("model").getAsString(), "jev-latest");
            assertEquals(body.get("state").getAsString(), "STATE");
            final JsonObject q = body.getAsJsonObject("questions").getAsJsonObject("q");
            assertEquals(q.get("type").getAsString(), "choice");
            assertTrue(q.get("instructions").getAsString().contains("You have priority."));
            assertEquals(q.getAsJsonObject("criteria").keySet(), java.util.Set.of("o0", "o1", "o2", "o3"));
        }
    }

    @Test
    public void aChoiceOfSeveralTakesTheYesesWithinTheCount() throws Exception {
        try (FakeServer jev = new FakeServer(r -> FakeServer.Response.ok("{\"answers\":{"
                + "\"o1\":{\"type\":\"noul\",\"noul\":0.9},"
                + "\"o2\":{\"type\":\"noul\",\"noul\":0.2},"
                + "\"o3\":{\"type\":\"noul\",\"noul\":0.8},"
                + "\"o4\":{\"type\":\"noul\",\"noul\":0.7}}}"))) {
            final JevDecider decider = new JevDecider(new JevClient(jev.url(), "/v1/systemone", "key", "jev-latest"));
            final AgentRequest upToTwo = new AgentRequest("s", true, DecisionKind.CHOICE, "p", options(4, false), 1, 2,
                    context("Choose up to two targets."));
            final JevDecider.Decision d = decider.decide(upToTwo, "STATE", null);
            assertEquals(d.choice().actionIds(), List.of(1, 3)); // the three yeses, cut to the two likeliest
            assertEquals(d.confidence(), 0.7, 1e-9);             // the least sure answer

            final AgentRequest exactlyFour = new AgentRequest("s", false, DecisionKind.CHOICE, "p", options(4, false), 4, 4,
                    context("Choose four."));
            assertEquals(decider.decide(exactlyFour, "STATE", null).choice().actionIds(), List.of(1, 3, 4, 2));
        }
    }

    @Test
    public void aChoiceOfAtMostOneMayChooseNothing() throws Exception {
        try (FakeServer jev = new FakeServer(r -> FakeServer.Response.ok(
                "{\"answers\":{\"q\":{\"type\":\"choice\",\"choice\":\"none\",\"confidence\":0.95}}}"))) {
            final JevDecider decider = new JevDecider(new JevClient(jev.url(), "/v1/systemone", "key", "jev-latest"));
            final AgentRequest req = new AgentRequest("s", true, DecisionKind.CHOICE, "p", options(2, false), 0, 1, context("Pick one or none."));
            assertEquals(decider.decide(req, "STATE", null).choice().actionIds(), List.of());
            assertTrue(jev.received.get(0).body().contains("\"none\""));
        }
    }

    @Test
    public void anUnknownChoiceIsAnError() throws Exception {
        try (FakeServer jev = new FakeServer(r -> FakeServer.Response.ok(
                "{\"answers\":{\"q\":{\"type\":\"choice\",\"choice\":\"o99\",\"confidence\":0.95}}}"))) {
            final JevDecider decider = new JevDecider(new JevClient(jev.url(), "/v1/systemone", "key", "jev-latest"));
            final AgentRequest req = new AgentRequest("s", true, DecisionKind.PRIORITY, "p", options(2, true), 1, 1, context("x"));
            org.testng.Assert.assertThrows(JevClient.JevException.class, () -> decider.decide(req, "STATE", null));
        }
    }
}
