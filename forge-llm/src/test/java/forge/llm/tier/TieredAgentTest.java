package forge.llm.tier;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.PermanentModelException;
import forge.llm.agent.DecisionContext;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.PlanRequest;
import forge.llm.log.EventLog;

public class TieredAgentTest {
    private static final String HAIKU = "claude-haiku-5-5";
    private static final String OPUS = "claude-opus-5-5";

    private final Queue<FakeServer.Response> jevAnswers = new ConcurrentLinkedQueue<>();
    private final Queue<String> haikuAnswers = new ConcurrentLinkedQueue<>();
    private final Queue<String> opusAnswers = new ConcurrentLinkedQueue<>();
    private FakeServer jev;
    private FakeServer anthropic;
    private AnthropicClient client;
    private TierSettings settings;

    @BeforeMethod
    public void start() throws Exception {
        // an answer a test queued and no model was asked for must not reach the next test
        jevAnswers.clear();
        haikuAnswers.clear();
        opusAnswers.clear();
        jev = new FakeServer(r -> jevAnswers.isEmpty() ? new FakeServer.Response(500, "{}", 0) : jevAnswers.poll());
        anthropic = new FakeServer(r -> {
            final String model = JsonParser.parseString(r.body()).getAsJsonObject().get("model").getAsString();
            final String text = (HAIKU.equals(model) ? haikuAnswers : opusAnswers).poll();
            return text == null ? new FakeServer.Response(500, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"none\"}}", 0)
                    : FakeServer.Response.ok(message(model, text, "end_turn"));
        });
        client = AnthropicOkHttpClient.builder().apiKey("test").baseUrl(anthropic.url()).maxRetries(0).build();
        settings = new TierSettings();
        settings.strategistModel = OPUS; // these tests tell the two Claude tiers apart by model name
        settings.planContinues = false; // the three-tier route is tested as it is with the switch off; the tests of the switch turn it on
        settings.jevApiKey = "jev-key";
        settings.jevBaseUrl = jev.url();
    }

    @AfterMethod
    public void stop() {
        client.close();
        jev.close();
        anthropic.close();
    }

    private TieredAgent agent(boolean withJev) {
        final JevDecider decider = withJev
                ? new JevDecider(new JevClient(settings.jevBaseUrl, settings.jevPath, settings.jevApiKey, settings.jevModel))
                : null;
        return new TieredAgent(settings, decider, client);
    }

    static String message(String model, String text, String stopReason) {
        final JsonObject m = new JsonObject();
        m.addProperty("id", "msg_" + System.nanoTime());
        m.addProperty("type", "message");
        m.addProperty("role", "assistant");
        m.addProperty("model", model);
        final JsonArray content = new JsonArray();
        final JsonObject thinking = new JsonObject();
        thinking.addProperty("type", "thinking");
        thinking.addProperty("thinking", "");
        thinking.addProperty("signature", "sig");
        content.add(thinking);
        final JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        content.add(block);
        m.add("content", content);
        m.addProperty("stop_reason", stopReason);
        m.add("stop_sequence", null);
        final JsonObject usage = new JsonObject();
        usage.addProperty("input_tokens", 100);
        usage.addProperty("output_tokens", 20);
        usage.addProperty("cache_read_input_tokens", 50);
        usage.addProperty("cache_creation_input_tokens", 0);
        m.add("usage", usage);
        return m.toString();
    }

    static String jevChoice(String choice, double confidence) {
        return "{\"answers\":{\"q\":{\"type\":\"choice\",\"choice\":\"" + choice + "\",\"confidence\":" + confidence + "}}}";
    }

    static AgentRequest priority(String session, boolean newSession, String prompt, int attempt, boolean opponentOnStack) {
        return new AgentRequest(session, newSession, DecisionKind.PRIORITY, prompt, JevDeciderTest.options(3, true), 1, 1,
                new DecisionContext(attempt, 4, !opponentOnStack, !opponentOnStack, opponentOnStack, "You have priority.", () -> "STATE"));
    }

    private List<JsonObject> anthropicBodies(String model) {
        final List<JsonObject> out = new ArrayList<>();
        for (FakeServer.Received r : anthropic.received) {
            final JsonObject o = JsonParser.parseString(r.body()).getAsJsonObject();
            if (model.equals(o.get("model").getAsString())) {
                out.add(o);
            }
        }
        return out;
    }

    private static String lastUserText(JsonObject body) {
        final JsonArray messages = body.getAsJsonArray("messages");
        final JsonObject last = messages.get(messages.size() - 1).getAsJsonObject();
        assertEquals(last.get("role").getAsString(), "user");
        return last.get("content").isJsonPrimitive() ? last.get("content").getAsString()
                : last.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    @Test
    public void aConfidentDeciderAnswerStandsWithoutAnyClaudeCall() {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.9)));
        final TieredAgent agent = agent(true);
        final AgentChoice c = agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        assertEquals(c.actionIds(), List.of(2));
        assertEquals(anthropic.received.size(), 0);
        assertEquals(agent.stats().answered.get(Tier.DECIDER).get(), 1);
    }

    @Test
    public void everyModelCallIsLoggedWithItsTierTokensConfidenceAndWhatItWasShown() throws Exception {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.4)));
        haikuAnswers.add("{\"ids\":[1],\"escalate\":false,\"reason\":\"tempo\"}");
        final TieredAgent agent = agent(true);
        final EventLog log = EventLog.to(Files.createTempDirectory("tier-log"));
        log.beginStandalone("calls");
        agent.log(log);
        agent.decide(priority("Alice-T3-own", true, "FULL PROMPT", 0, false));
        log.close();
        final List<JsonObject> calls = new ArrayList<>();
        for (String line : Files.readAllLines(log.folder().resolve("calls.jsonl"), StandardCharsets.UTF_8)) {
            calls.add(JsonParser.parseString(line).getAsJsonObject());
        }
        final JsonObject decider = calls.get(0);
        assertEquals(decider.get("kind").getAsString(), "model-call");
        assertEquals(decider.get("seat").getAsString(), "Alice");
        assertEquals(decider.get("confidence").getAsDouble(), 0.4, 1e-9);
        assertTrue(decider.get("outcome").getAsString().startsWith("unsure"));
        assertTrue(decider.get("shown").getAsString().contains("FULL PROMPT") || decider.get("shown").getAsString().contains("Option 2"),
                decider.get("shown").getAsString());
        final JsonObject reviewer = calls.get(1);
        assertEquals(reviewer.get("model").getAsString(), HAIKU);
        assertEquals(reviewer.get("tokensIn").getAsInt(), 100);
        assertEquals(reviewer.get("cacheRead").getAsInt(), 50);
        assertTrue(reviewer.get("shown").getAsString().contains("leaned towards"), reviewer.toString());
        assertTrue(Files.size(log.folder().resolve("calls.log")) > 0);
    }

    @Test
    public void anUnsureDeciderHandsTheDecisionToTheReviewerWithItsLean() {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.4)));
        haikuAnswers.add("{\"ids\":[1],\"escalate\":false,\"reason\":\"tempo\"}");
        final TieredAgent agent = agent(true);
        final AgentChoice c = agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        assertEquals(c.actionIds(), List.of(1));
        assertEquals(c.reasoning(), "tempo");
        final JsonObject body = anthropicBodies(HAIKU).get(0);
        final String text = lastUserText(body);
        assertTrue(text.startsWith("FULL PROMPT"));
        assertTrue(text.contains("leaned towards [2] Option 2"), text);
        assertTrue(text.contains("confidence 0.40"), text);
        // the reviewer runs at low effort with a JSON answer, and without the fallback beta
        final JsonObject output = body.getAsJsonObject("output_config");
        assertEquals(output.get("effort").getAsString(), "low");
        assertEquals(output.getAsJsonObject("format").get("type").getAsString(), "json_schema");
        assertTrue(output.getAsJsonObject("format").getAsJsonObject("schema").getAsJsonObject("properties").has("escalate"));
        assertFalse(body.has("fallbacks"));
        assertFalse(body.has("thinking"));
        assertEquals(agent.stats().lowConfidence.get(), 1);
    }

    @Test
    public void theReviewerCanPassADecisionToTheStrategist() {
        settings.jevEnabled = false;
        haikuAnswers.add("{\"ids\":[],\"escalate\":true,\"reason\":\"lethal is on the table\"}");
        opusAnswers.add("{\"ids\":[3],\"reason\":\"swing for lethal\"}");
        final TieredAgent agent = agent(false);
        final AgentChoice c = agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        assertEquals(c.actionIds(), List.of(3));
        final JsonObject opus = anthropicBodies(OPUS).get(0);
        assertTrue(lastUserText(opus).contains("The reviewer passed this decision to you: lethal is on the table"));
        assertEquals(opus.get("fallbacks").getAsString(), "default");
        assertEquals(opus.getAsJsonObject("output_config").get("effort").getAsString(), "xhigh");
        assertFalse(opus.getAsJsonObject("output_config").getAsJsonObject("format").getAsJsonObject("schema")
                .getAsJsonObject("properties").has("escalate"));
        final FakeServer.Received opusRequest = anthropic.received.get(anthropic.received.size() - 1);
        assertTrue(opusRequest.header("anthropic-beta").contains("server-side-fallback-2026-07-01"));
        assertEquals(agent.stats().escalations.get(), 1);
    }

    /**
     * The decider answers alone only when it is quite sure. In real games it sacrificed a creature for one damage at
     * confidence 0.73 and 0.76, a play the reviewer refused every time it was shown it: such answers now go to review.
     */
    @Test
    public void aDeciderAnswerBelowPointEightGoesToTheReviewer() {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o1", 0.76)));
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"not worth a creature\"}");
        final TieredAgent agent = agent(true);
        assertEquals(agent.decide(priority("s", true, "P", 0, false)).actionIds(), List.of(0));
        assertEquals(anthropicBodies(HAIKU).size(), 1, "0.76 is not sure enough to stand alone");

        jevAnswers.add(FakeServer.Response.ok(jevChoice("o1", 0.80)));
        assertEquals(agent.decide(priority("s", false, "P2", 0, false)).actionIds(), List.of(1));
        assertEquals(anthropicBodies(HAIKU).size(), 1, "0.80 stands");
    }

    @Test
    public void anOpponentsSpellOnTheStackSkipsTheDeciderAndGoesToTheReviewer() {
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"nothing to answer it with\"}");
        final TieredAgent agent = agent(true);
        assertEquals(agent.decide(priority("r", true, "RESPONSE PROMPT", 0, true)).actionIds(), List.of(0));
        assertEquals(jev.received.size(), 0);
        assertEquals(anthropicBodies(HAIKU).size(), 1);
        assertEquals(anthropicBodies(OPUS).size(), 0, "the strategist is not asked for a plain pass");
        assertEquals(agent.stats().stackResponses.get(), 1);
    }

    @Test
    public void anOpponentsSpellOnTheStackCanBeSentStraightToTheStrategist() {
        settings.opponentStackTier = Tier.STRATEGIST;
        opusAnswers.add("{\"ids\":[1],\"reason\":\"counter it\"}");
        final TieredAgent agent = agent(true);
        assertEquals(agent.decide(priority("r", true, "RESPONSE PROMPT", 0, true)).actionIds(), List.of(1));
        assertEquals(jev.received.size(), 0);
        assertEquals(anthropicBodies(HAIKU).size(), 0);
        assertEquals(agent.stats().stackResponses.get(), 1);
    }

    @Test
    public void aSlowDeciderMissesItsDeadlineAndTheReviewerDecides() {
        settings.jevTimeout = Duration.ofMillis(200);
        jevAnswers.add(new FakeServer.Response(200, jevChoice("o2", 0.99), 1500));
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"hold up mana\"}");
        final TieredAgent agent = agent(true);
        assertEquals(agent.decide(priority("s", true, "FULL PROMPT", 0, false)).actionIds(), List.of(0));
        assertEquals(agent.stats().failures.get(Tier.DECIDER).get(), 1);
    }

    @Test
    public void promptsAnsweredByOthersAreReplayedAndHistoryOnlyGrows() {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o1", 0.95)));
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o1", 0.3)));
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o1", 0.3)));
        haikuAnswers.add("{\"ids\":[2],\"escalate\":false,\"reason\":\"a\"}");
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"b\"}");
        final TieredAgent agent = agent(true);
        agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        agent.decide(priority("s", false, "DELTA TWO", 0, false));
        agent.decide(priority("s", false, "DELTA THREE", 0, false));

        final List<JsonObject> haiku = anthropicBodies(HAIKU);
        assertEquals(haiku.size(), 2);
        final JsonArray first = haiku.get(0).getAsJsonArray("messages");
        assertEquals(first.size(), 1);
        final String firstText = lastUserText(haiku.get(0));
        assertTrue(firstText.contains("FULL PROMPT"));
        assertTrue(firstText.contains("The fast model chose [1] Option 1."));
        assertTrue(firstText.indexOf("FULL PROMPT") < firstText.indexOf("DELTA TWO"));

        final JsonArray second = haiku.get(1).getAsJsonArray("messages");
        assertEquals(second.size(), 3);
        assertEquals(second.get(0), first.get(0)); // the earlier turn is sent again unchanged
        assertEquals(second.get(1).getAsJsonObject().get("role").getAsString(), "assistant");
        assertTrue(second.get(1).toString().contains("thinking")); // the whole reply, thinking included
        assertTrue(lastUserText(haiku.get(1)).startsWith("DELTA THREE"));
    }

    @Test
    public void theStrategistLearnsWhatTheReviewerDecided() {
        settings.jevEnabled = false;
        settings.opponentStackTier = Tier.STRATEGIST;
        haikuAnswers.add("{\"ids\":[2],\"escalate\":false,\"reason\":\"a\"}");
        opusAnswers.add("{\"ids\":[1],\"reason\":\"respond\"}");
        final TieredAgent agent = agent(false);
        agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        agent.decide(priority("s", false, "OPPONENT CAST", 0, true));
        final String text = lastUserText(anthropicBodies(OPUS).get(0));
        assertTrue(text.contains("FULL PROMPT"));
        assertTrue(text.contains("The reviewer chose [2] Option 2."));
        assertTrue(text.endsWith("OPPONENT CAST"), text);
    }

    @Test
    public void aRejectedAnswerIsReaskedOneTierHigher() {
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o3", 0.9)));
        opusAnswers.add("{\"ids\":[1],\"reason\":\"fixed\"}");
        final TieredAgent agent = agent(true);
        agent.decide(priority("s", true, "FULL PROMPT", 0, false));
        // the decider's answer was rejected: the re-ask skips the decider; the reviewer fails, so the strategist answers
        assertEquals(agent.decide(priority("s", false, "REJECTED, TRY AGAIN", 1, false)).actionIds(), List.of(1));
        assertEquals(jev.received.size(), 1);
        assertEquals(agent.stats().retries.get(), 1);
        assertEquals(agent.stats().failures.get(Tier.REVIEWER).get(), 1);
    }

    private static AgentRequest forTheStrategist(String session) {
        return new AgentRequest(session, true, DecisionKind.CHOICE, "CHOOSE X", JevDeciderTest.options(3, false), 1, 1,
                new DecisionContext(0, 4, true, false, false, "Choose X.", () -> "STATE").forTheStrategist());
    }

    /** A decision the controller marks for the strategist (a large X) is answered by it alone. */
    @Test
    public void aDecisionMarkedForTheStrategistGoesStraightToIt() {
        opusAnswers.add("{\"reason\":\"draw thirty\",\"ids\":[2]}");
        final TieredAgent agent = agent(true);
        final AgentChoice c = agent.decide(forTheStrategist("x"));
        assertEquals(c.actionIds(), List.of(2));
        assertEquals(c.reasoning(), "draw thirty");
        assertEquals(jev.received.size(), 0, "the decider is not asked");
        assertEquals(anthropicBodies(HAIKU).size(), 0, "nor the reviewer");
        assertEquals(agent.stats().answered.get(Tier.STRATEGIST).get(), 1);
    }

    /**
     * If the strategist cannot be reached for such a decision, that try of the decision has failed: no weaker model
     * decides in its place. The controller tries the decision again.
     */
    @Test
    public void aDecisionMarkedForTheStrategistIsNotGivenToTheReviewerWhenTheStrategistFails() {
        haikuAnswers.add("{\"reason\":\"a modest draw\",\"ids\":[1]}");
        final TieredAgent agent = agent(true);
        assertThrows(RuntimeException.class, () -> agent.decide(forTheStrategist("x")));
        assertEquals(agent.stats().failures.get(Tier.STRATEGIST).get(), 1);
        assertEquals(jev.received.size(), 0, "the decider is not asked");
        assertEquals(anthropicBodies(HAIKU).size(), 0, "nor the reviewer");
    }

    /**
     * A plan made at a decision comes with the strategist's answer to that decision, in one call: the reply is a JSON
     * object with the plan, the reason and the ids, in that order.
     */
    @Test
    public void aPlanMadeAtADecisionComesWithTheStrategistsAnswer() {
        opusAnswers.add("{\"threats\":\" Bob untaps with Time Vault and a Key. \",\"game_plan\":\"\","
                + "\"plan\":\"Counter Time Vault with Force of Will.\",\"reason\":\"the Vault wins the game\",\"ids\":[2]}");
        final TieredAgent agent = agent(true);
        final forge.llm.agent.PlanAnswer answer = agent.planAndDecide(new PlanRequest(PlanRequest.Kind.RESPONSE, "Alice", 5,
                "THE SITUATION", "THE GAME PLAN", new PlanRequest.Decision(JevDeciderTest.options(3, true), 1, 1)));
        assertEquals(answer.plan(), "Counter Time Vault with Force of Will.");
        assertEquals(answer.threats(), "Bob untaps with Time Vault and a Key.", "the threat note comes with the plan");
        assertEquals(answer.gamePlan(), "", "an empty game plan means: keep the one there is");
        assertEquals(answer.choice().actionIds(), List.of(2));
        assertEquals(answer.choice().reasoning(), "the Vault wins the game");
        assertEquals(jev.received.size(), 0);
        assertEquals(anthropicBodies(HAIKU).size(), 0);
        final JsonObject body = anthropicBodies(OPUS).get(0);
        final JsonObject props = body.getAsJsonObject("output_config").getAsJsonObject("format").getAsJsonObject("schema")
                .getAsJsonObject("properties");
        assertEquals(new ArrayList<>(props.keySet()), List.of("threats", "game_plan", "plan", "reason", "ids"),
                "the opponents first, then the strategy, the turn and the reason, and the choice last");
        assertTrue(body.toString().contains("Your choice is played"), "the instructions say the answer is binding");
        assertTrue(lastUserText(body).contains("Then answer the decision"), lastUserText(body));
    }

    /**
     * A plan made in the strategist's conversation brings the threat note and, if the strategist wrote one, a new game
     * plan; both are logged with the plan.
     */
    @Test
    public void aPlanInTheConversationBringsTheThreatNoteAndANewGamePlan() throws Exception {
        settings.planContinues = true;
        opusAnswers.add("{\"threats\":\"Bob: one more artifact makes two Constructs.\",\"game_plan\":\"Race Bob; stop helping him.\","
                + "\"plan\":\"Land, then hold Force of Will.\",\"reason\":\"land first\",\"ids\":[1]}");
        final java.nio.file.Path dir = Files.createTempDirectory("llm-threat-note");
        final EventLog log = EventLog.to(dir);
        log.beginStandalone("plans");
        final TieredAgent agent = agent(true);
        agent.log(log);
        final forge.llm.agent.PlanAnswer answer = agent.planAndDecide(planAt(TURN, true));
        log.close();
        assertEquals(answer.plan(), "Land, then hold Force of Will.");
        assertEquals(answer.threats(), "Bob: one more artifact makes two Constructs.");
        assertEquals(answer.gamePlan(), "Race Bob; stop helping him.");
        assertEquals(answer.choice().actionIds(), List.of(1));
        final String written = String.join("\n", Files.readAllLines(Files.list(log.folder()).filter(f -> f.toString().endsWith(".jsonl"))
                .findFirst().orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(written.contains("\"threats\":\"Bob: one more artifact makes two Constructs.\""), written);
        assertTrue(written.contains("\"gamePlan\":\"Race Bob; stop helping him.\""), written);
    }

    /** An answer in the older format, with no threat note and no game plan, is read as one with both empty. */
    @Test
    public void aPlanAnswerWithoutTheNewFieldsStillParses() {
        final ClaudeTier.Reply reply = ClaudeTier.parse("{\"plan\":\"Hold.\",\"reason\":\"as planned\",\"ids\":[0]}");
        assertEquals(reply.plan(), "Hold.");
        assertEquals(reply.threats(), "");
        assertEquals(reply.gamePlan(), "");
    }

    /** A plan asked for without a decision is plain text, as before, and brings no answer. */
    @Test
    public void aPlanAskedForWithoutADecisionBringsNoAnswer() {
        opusAnswers.add("Hold the counterspell.");
        final forge.llm.agent.PlanAnswer answer = agent(false).planAndDecide(
                new PlanRequest(PlanRequest.Kind.TURN, "Alice", 3, "THE SITUATION", "THE GAME PLAN"));
        assertEquals(answer.plan(), "Hold the counterspell.");
        assertNull(answer.choice());
        assertNull(anthropicBodies(OPUS).get(0).getAsJsonObject("output_config").get("format"));
    }

    /**
     * A decision answered with the plan is put to no model, and the two Claude tiers are told of it: the prompt and
     * what was chosen go ahead of their next prompt in that session.
     */
    @Test
    public void aDecisionAnsweredWithThePlanIsToldToTheTiersWithoutAModelCall() {
        settings.jevEnabled = false;
        final TieredAgent agent = agent(false);
        agent.noteDecided(priority("s", true, "THE FIRST PROMPT", 0, true), AgentChoice.of(2, "the Vault wins the game"));
        assertEquals(anthropic.received.size(), 0, "no model is asked");
        haikuAnswers.add("{\"reason\":\"nothing to add\",\"ids\":[0],\"escalate\":false}");
        agent.decide(priority("s", false, "THE SECOND PROMPT", 0, true));
        final String shown = lastUserText(anthropicBodies(HAIKU).get(0));
        assertTrue(shown.contains("THE FIRST PROMPT"), shown);
        assertTrue(shown.contains("The strategist chose") && shown.contains("when it made the plan"), shown);
        assertTrue(shown.indexOf("THE FIRST PROMPT") < shown.indexOf("THE SECOND PROMPT"), shown);
    }

    private static final String TURN = "Alice-T5-own";

    private static PlanRequest planAt(String session, boolean newSession) {
        return new PlanRequest(PlanRequest.Kind.TURN, "Alice", 5, "THE SITUATION", "THE GAME PLAN",
                new PlanRequest.Decision(JevDeciderTest.options(3, true), 1, 1, session, newSession));
    }

    /** A turn whose plan the strategist has made and answered its first decision with, plan-continues on. */
    private TieredAgent agentInAPlannedTurn() {
        settings.planContinues = true;
        opusAnswers.add("{\"plan\":\"Land, then hold Force of Will.\",\"reason\":\"land first\",\"ids\":[1]}");
        final TieredAgent agent = agent(true);
        final forge.llm.agent.PlanAnswer answer = agent.planAndDecide(planAt(TURN, true));
        agent.noteDecided(priority(TURN, true, "THE FIRST PROMPT", 0, false), answer.choice());
        return agent;
    }

    private static JsonObject message(JsonObject body, int fromTheEnd) {
        final JsonArray messages = body.getAsJsonArray("messages");
        return messages.get(messages.size() - 1 - fromTheEnd).getAsJsonObject();
    }

    /**
     * With plan-continues on, the plan is the first turn of the strategist's conversation for that session, and a later
     * decision the fast model is unsure of goes to that conversation instead of the reviewer: same system prompt and
     * answer format, the plan's request and reply in front, and a lower effort set by a message of its own, so that
     * the strategist answers from the plan it already reasoned out.
     */
    @Test
    public void aDecisionAfterThePlanContinuesTheStrategistsConversation() {
        final TieredAgent agent = agentInAPlannedTurn();
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.3)));
        opusAnswers.add("{\"plan\":\"\",\"reason\":\"as planned\",\"ids\":[0]}");

        final AgentChoice c = agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, false));

        assertEquals(c.actionIds(), List.of(0));
        assertEquals(c.reasoning(), "as planned");
        assertEquals(anthropicBodies(HAIKU).size(), 0, "the reviewer is not asked in a planned turn");
        final List<JsonObject> bodies = anthropicBodies(OPUS);
        assertEquals(bodies.size(), 2);
        final JsonObject plan = bodies.get(0);
        final JsonObject next = bodies.get(1);
        assertEquals(next.get("system"), plan.get("system"), "one system prompt for the whole conversation");
        assertEquals(next.getAsJsonObject("output_config").get("format"), plan.getAsJsonObject("output_config").get("format"),
                "and one answer format");
        assertEquals(next.getAsJsonObject("output_config").get("effort").getAsString(), "xhigh", "the top-level effort stays");
        final JsonArray messages = next.getAsJsonArray("messages");
        assertEquals(messages.size(), 4, "the plan's request, its reply, the effort change, the new decision: " + messages);
        assertEquals(messages.get(0), plan.getAsJsonArray("messages").get(0), "the plan's request is unchanged");
        assertTrue(messages.get(0).toString().contains("THE SITUATION") && messages.get(0).toString().contains("Write the plan for turn 5"),
                messages.get(0).toString());
        assertEquals(messages.get(1).getAsJsonObject().get("role").getAsString(), "assistant");
        assertTrue(messages.get(1).toString().contains("\"thinking\""), "the reply goes back with its thinking: " + messages.get(1));
        final JsonObject effort = messages.get(2).getAsJsonObject();
        assertEquals(effort.get("role").getAsString(), "system");
        assertEquals(effort.getAsJsonObject("output_config").get("effort").getAsString(), "low");
        final String shown = lastUserText(next);
        assertTrue(shown.contains("THE SECOND PROMPT") && shown.contains("A fast model leaned towards"), shown);
        assertFalse(shown.contains("THE FIRST PROMPT"), "the strategist answered the first decision in the plan's own turn: " + shown);
        assertTrue(String.valueOf(anthropic.received.get(1).header("anthropic-beta")).contains("mid-conversation-output-config-2026-07-01"),
                "the effort change needs its beta header: " + anthropic.received.get(1).header("anthropic-beta"));
        assertEquals(agent.stats().answered.get(Tier.STRATEGIST).get(), 2);
        assertEquals(agent.stats().continued.get(), 1);
    }

    /** The fast model still answers what it is sure of; the strategist is then told of it ahead of its next decision. */
    @Test
    public void aConfidentDeciderStillAnswersInAPlannedTurn() {
        final TieredAgent agent = agentInAPlannedTurn();
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.95)));
        assertEquals(agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, false)).actionIds(), List.of(2));
        assertEquals(anthropic.received.size(), 1, "no model but the fast one is asked");

        opusAnswers.add("{\"plan\":\"\",\"reason\":\"keep the counter\",\"ids\":[0]}");
        agent.decide(priority(TURN, false, "THE THIRD PROMPT", 0, true)); // an opponent's spell: no fast model
        final String shown = lastUserText(anthropicBodies(OPUS).get(1));
        assertTrue(shown.contains("THE SECOND PROMPT") && shown.contains("The fast model chose"), shown);
        assertTrue(shown.indexOf("THE SECOND PROMPT") < shown.indexOf("THE THIRD PROMPT"), shown);
        assertEquals(anthropicBodies(HAIKU).size(), 0);
    }

    /**
     * If the strategist cannot be reached for a decision of its planned turn, that try has failed and the reviewer is
     * not asked. The conversation is as it was, so the next try of the decision continues it.
     */
    @Test
    public void whenTheStrategistCannotContinueTheTryFailsAndTheReviewerIsNotAsked() {
        final TieredAgent agent = agentInAPlannedTurn();
        haikuAnswers.add("{\"reason\":\"pass\",\"ids\":[0],\"escalate\":false}");
        assertThrows(RuntimeException.class, () -> agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, true)));
        assertEquals(anthropicBodies(HAIKU).size(), 0, "the reviewer does not decide in the strategist's place");

        opusAnswers.add("{\"plan\":\"\",\"reason\":\"as planned\",\"ids\":[0]}");
        assertEquals(agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, true)).actionIds(), List.of(0));
        final List<JsonObject> bodies = anthropicBodies(OPUS);
        final JsonObject again = bodies.get(bodies.size() - 1);
        assertTrue(again.getAsJsonArray("messages").get(0).toString().contains("Write the plan for turn 5"), "the plan is still in front");
        assertEquals(anthropicBodies(HAIKU).size(), 0);
    }

    /**
     * With plan-continues on the strategist stands in the reviewer's place everywhere: a decision the fast model is
     * unsure of in a session with no plan (a block before anything could be responded to, a turn whose plan failed)
     * goes to the strategist too, at its own effort, and opens the session's conversation.
     */
    @Test
    public void withPlanContinuesOnASessionWithoutAPlanGoesToTheStrategistAndNotTheReviewer() {
        settings.planContinues = true;
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.3)));
        haikuAnswers.add("{\"reason\":\"fine\",\"ids\":[2],\"escalate\":false}");
        opusAnswers.add("{\"plan\":\"\",\"reason\":\"block with the Frog\",\"ids\":[1]}");
        final TieredAgent agent = agent(true);

        final AgentChoice c = agent.decide(priority("Alice-T6-resp", true, "A PROMPT", 0, false));

        assertEquals(c.actionIds(), List.of(1));
        assertEquals(c.reasoning(), "block with the Frog");
        assertEquals(anthropicBodies(HAIKU).size(), 0, "the reviewer is not asked");
        final JsonObject body = anthropicBodies(OPUS).get(0);
        assertEquals(body.getAsJsonObject("output_config").get("effort").getAsString(), "xhigh");
        assertEquals(body.getAsJsonArray("messages").size(), 1, "no plan in front and no change of effort: " + body.getAsJsonArray("messages"));
        assertTrue(lastUserText(body).contains("A PROMPT") && lastUserText(body).contains("A fast model leaned towards"), lastUserText(body));
        assertEquals(agent.stats().continued.get(), 0, "it continues no plan");
        assertTrue(body.get("system").toString().contains("A conversation that holds no plan"), "its rules cover such a session");
    }

    /** A second plan in the same session (the turn plan made again after the draw) is thought through at full effort. */
    @Test
    public void aSecondPlanInTheSameSessionIsMadeAtFullEffortAgain() {
        final TieredAgent agent = agentInAPlannedTurn();
        opusAnswers.add("{\"plan\":\"\",\"reason\":\"as planned\",\"ids\":[0]}");
        agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, true));
        opusAnswers.add("{\"plan\":\"Cast the card just drawn.\",\"reason\":\"it wins\",\"ids\":[2]}");

        final forge.llm.agent.PlanAnswer again = agent.planAndDecide(planAt(TURN, false));

        assertEquals(again.plan(), "Cast the card just drawn.");
        assertEquals(again.choice().actionIds(), List.of(2));
        final JsonObject body = anthropicBodies(OPUS).get(2);
        assertEquals(body.getAsJsonArray("messages").size(), 7, "the whole conversation, two effort changes: " + body.getAsJsonArray("messages"));
        assertEquals(message(body, 1).get("role").getAsString(), "system");
        assertEquals(message(body, 1).getAsJsonObject("output_config").get("effort").getAsString(), "xhigh");
        assertTrue(lastUserText(body).contains("Write the plan for turn 5"), lastUserText(body));
    }

    /** With plan-continues off, a plan made at a decision is a call of its own, as before. */
    @Test
    public void withPlanContinuesOffThePlanKeepsNoConversation() {
        opusAnswers.add("{\"plan\":\"Land, then hold Force of Will.\",\"reason\":\"land first\",\"ids\":[1]}");
        final TieredAgent agent = agent(true);
        final forge.llm.agent.PlanAnswer answer = agent.planAndDecide(planAt(TURN, true));
        agent.noteDecided(priority(TURN, true, "THE FIRST PROMPT", 0, false), answer.choice());
        jevAnswers.add(FakeServer.Response.ok(jevChoice("o2", 0.3)));
        haikuAnswers.add("{\"reason\":\"fine\",\"ids\":[2],\"escalate\":false}");
        assertEquals(agent.decide(priority(TURN, false, "THE SECOND PROMPT", 0, false)).actionIds(), List.of(2));
        assertEquals(anthropicBodies(OPUS).size(), 1, "the strategist is not asked again");
        assertEquals(anthropicBodies(HAIKU).size(), 1);
    }

    /** The plan for another player's turn comes from the strategist, with instructions of its own, and is logged as such. */
    @Test
    public void aResponsePlanIsWrittenByTheStrategistWithItsOwnInstructions() throws Exception {
        opusAnswers.add("Counter Time Vault with Force of Will.");
        final java.nio.file.Path dir = Files.createTempDirectory("llm-response-plan");
        final EventLog log = EventLog.to(dir);
        log.beginStandalone("plans");
        final TieredAgent agent = agent(false);
        agent.log(log);
        final String plan = agent.plan(new PlanRequest(PlanRequest.Kind.RESPONSE, "Alice", 5, "THE SITUATION", "THE GAME PLAN"));
        log.close();
        assertEquals(plan, "Counter Time Vault with Force of Will.");
        final JsonObject body = anthropicBodies(OPUS).get(0);
        assertTrue(body.toString().contains("another player's turn"), "the response-plan instructions are the system prompt");
        final String user = lastUserText(body);
        assertTrue(user.contains("THE GAME PLAN") && user.contains("THE SITUATION"), user);
        assertTrue(user.contains("rest of this turn"), user);
        final String written = String.join("\n", Files.readAllLines(Files.list(log.folder()).filter(f -> f.toString().endsWith(".jsonl"))
                .findFirst().orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(written.contains("\"purpose\":\"response plan\""), written);
    }

    /**
     * Before it plans its own turn the strategist is asked to play the opponents' next turn from their side: what
     * untaps, the abilities on the table, what one more card would add, known apart from guessed.
     */
    @Test
    public void theTurnPlanInstructionsAskForTheOpponentsBestNextTurnFirst() {
        final String text = TieredAgent.TURN_PLAN_INSTRUCTIONS.replaceAll("\\s+", " ");
        final int forecast = text.indexOf("from each opponent's side");
        final int sequencing = text.indexOf("work the turn through one event at a time");
        assertTrue(forecast >= 0 && forecast < sequencing, text);
        assertTrue(text.contains("activated abilities") && text.contains("one more plausible card"), text);
        assertTrue(text.contains("apart from what you guess"), text);
        assertTrue(text.contains("win first") && text.contains("survive it"), text);
    }

    /** Each kind of plan is told what the two extra fields of its answer hold. */
    @Test
    public void aPlanMadeAtADecisionIsToldWhatTheThreatNoteAndTheGamePlanFieldHold() {
        final String turn = TieredAgent.planFields(PlanRequest.Kind.TURN).replaceAll("\\s+", " ");
        assertTrue(turn.contains("\"threats\" holds the threat note") && turn.contains("At most 100 words"), turn);
        assertTrue(turn.contains("shown to every model"), turn);
        assertTrue(turn.contains("\"game_plan\" is an empty string if the game plan") && turn.contains("at most 150 words"), turn);
        final String response = TieredAgent.planFields(PlanRequest.Kind.RESPONSE).replaceAll("\\s+", " ");
        assertTrue(response.contains("\"threats\" is an empty string to keep the threat note"), response);
        assertTrue(response.contains("\"game_plan\" is an empty string."), response);
        final String game = TieredAgent.planFields(PlanRequest.Kind.GAME).replaceAll("\\s+", " ");
        assertTrue(game.contains("\"threats\" and \"game_plan\" are empty strings"), game);

        settings.planContinues = true;
        opusAnswers.add("{\"threats\":\"\",\"game_plan\":\"\",\"plan\":\"Land.\",\"reason\":\"land first\",\"ids\":[1]}");
        agent(true).planAndDecide(planAt(TURN, true));
        final String shown = lastUserText(anthropicBodies(OPUS).get(0)).replaceAll("\\s+", " ");
        assertTrue(shown.contains("\"threats\" holds the threat note"), shown);
    }

    /**
     * The rules every Claude tier answers by: the game plan is an earlier reading, an answer that leaves the turn's
     * plan says what is new, and the fast model's lean is weighed after the model's own reading.
     */
    @Test
    public void theAnswerRulesCoverAStaleGamePlanALeftPlanAndTheLean() {
        final String rules = TieredAgent.ANSWER_RULES.replaceAll("\\s+", " ");
        assertTrue(rules.contains("a threat note"), rules);
        assertTrue(rules.contains("come before its preferences"), rules);
        assertTrue(rules.contains("names what is new or what the plan overlooked"), rules);
        assertTrue(rules.contains("leaned towards") && rules.contains("Work out your own answer"), rules);
        final String continues = TieredAgent.CONTINUES_RULES.replaceAll("\\s+", " ");
        assertTrue(continues.contains("\"threats\" and \"game_plan\""), continues);
    }

    /** The game plan is written as a first reading whose preferences name what they rest on. */
    @Test
    public void theGamePlanInstructionsAskForAFirstReadingWithItsConditions() {
        final String text = TieredAgent.GAME_PLAN_INSTRUCTIONS.replaceAll("\\s+", " ");
        assertTrue(text.contains("first reading"), text);
        assertTrue(text.contains("the condition it rests on"), text);
    }

    /**
     * A turn plan is asked for at the first decision of the turn, which may be in the upkeep: its instructions must
     * not tell the strategist that it is the main phase.
     */
    @Test
    public void theTurnPlanInstructionsDoNotClaimTheMainPhase() {
        assertFalse(TieredAgent.TURN_PLAN_INSTRUCTIONS.contains("at the start of the player's main phase"));
        assertTrue(TieredAgent.TURN_PLAN_INSTRUCTIONS.contains("at the player's first decision of the turn"));
        assertTrue(TieredAgent.TURN_PLAN_INSTRUCTIONS.contains("which step it is"));
    }

    @Test
    public void aStrategistFailureReachesTheController() {
        final TieredAgent agent = agent(true);
        assertThrows(RuntimeException.class, () -> agent.decide(priority("s", true, "FULL PROMPT", 0, true)));
        assertEquals(agent.stats().failures.get(Tier.STRATEGIST).get(), 1);
    }

    /**
     * The controller tries a failed decision again itself, and the time limit around a decision is set for one call
     * to each model: a second try inside the client would run past that limit.
     */
    @Test
    public void anAgentMadeFromSettingsSendsEachModelCallOnce() {
        settings.jevEnabled = false;
        settings.anthropicApiKey = "test";
        settings.anthropicBaseUrl = anthropic.url();
        final TieredAgent agent = TieredAgent.create(settings);
        try {
            assertThrows(RuntimeException.class, () -> agent.decide(priority("s", true, "P", 0, false)));
            assertEquals(anthropic.received.size(), 2, "one call to the reviewer and one to the strategist");
        } finally {
            agent.close();
        }
    }

    private RuntimeException failureWhenTheServerSays(int status, String stopReason) {
        settings.jevEnabled = false;
        anthropic.close();
        try (FakeServer server = new FakeServer(r -> {
            final String model = JsonParser.parseString(r.body()).getAsJsonObject().get("model").getAsString();
            return status == 200 ? FakeServer.Response.ok(message(model, "{\"ids\":[2],\"reason\":\"x\",\"escalate\":false}", stopReason))
                    : new FakeServer.Response(status, "{\"type\":\"error\",\"error\":{\"type\":\"some_error\",\"message\":\"no\"}}", 0);
        })) {
            final AnthropicClient c = AnthropicOkHttpClient.builder().apiKey("t").baseUrl(server.url()).maxRetries(0).build();
            try {
                new TieredAgent(settings, null, c).decide(priority("s", true, "P", 0, false));
                throw new AssertionError("the decision should have failed");
            } catch (RuntimeException e) {
                return e;
            } finally {
                c.close();
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Trying again cannot help with a rejected key, a model that does not exist or a request the server refuses. */
    @Test
    public void aFailureThatTryingAgainCannotFixIsReportedAsPermanent() {
        for (int status : new int[] {400, 401, 403, 404}) {
            final RuntimeException e = failureWhenTheServerSays(status, null);
            assertTrue(e instanceof PermanentModelException, status + ": " + e);
            assertTrue(e.getMessage().contains(String.valueOf(status)), "the message carries the cause: " + e.getMessage());
        }
    }

    @Test
    public void aReplyCutOffAtTheTokenLimitIsReportedAsPermanent() {
        final RuntimeException e = failureWhenTheServerSays(200, "max_tokens");
        assertTrue(e instanceof PermanentModelException, String.valueOf(e));
        assertTrue(e.getMessage().contains("ran out of output tokens"), e.getMessage());
    }

    @Test
    public void aFailureThatMayPassIsNotPermanent() {
        for (int status : new int[] {429, 500, 529}) {
            final RuntimeException e = failureWhenTheServerSays(status, null);
            assertFalse(e instanceof PermanentModelException, status + ": " + e);
        }
    }

    @Test
    public void aRefusalIsAFailure() {
        settings.jevEnabled = false;
        anthropic.close();
        // a reviewer refusal sends the decision up; the strategist answers
        final Queue<String> stops = new ConcurrentLinkedQueue<>(List.of("refusal", "end_turn"));
        try (FakeServer refusing = new FakeServer(r -> {
            final String model = JsonParser.parseString(r.body()).getAsJsonObject().get("model").getAsString();
            return FakeServer.Response.ok(message(model, "{\"ids\":[2],\"reason\":\"x\",\"escalate\":false}", stops.poll()));
        })) {
            final AnthropicClient c = AnthropicOkHttpClient.builder().apiKey("t").baseUrl(refusing.url()).maxRetries(0).build();
            final TieredAgent agent = new TieredAgent(settings, null, c);
            assertEquals(agent.decide(priority("s", true, "P", 0, false)).actionIds(), List.of(2));
            assertEquals(agent.stats().failures.get(Tier.REVIEWER).get(), 1);
            assertEquals(agent.stats().answered.get(Tier.STRATEGIST).get(), 1);
            c.close();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void plansAreWrittenByTheStrategistAsPlainText() {
        opusAnswers.add("Ramp with Cultivate, hold the wrath for their third creature.");
        opusAnswers.add("Play the Forest, cast Cultivate, keep two up.");
        final TieredAgent agent = agent(true);
        final String game = agent.plan(new PlanRequest(PlanRequest.Kind.GAME, "Claude", 1, "# YOUR DECK\nForest", ""));
        assertEquals(game, "Ramp with Cultivate, hold the wrath for their third creature.");
        final String turn = agent.plan(new PlanRequest(PlanRequest.Kind.TURN, "Claude", 3, "# CURRENT STATE\nboard", game));
        assertEquals(turn, "Play the Forest, cast Cultivate, keep two up.");

        final JsonObject first = anthropicBodies(OPUS).get(0);
        assertNull(first.getAsJsonObject("output_config").get("format"), "a plan is plain text, not a JSON answer");
        assertEquals(first.getAsJsonObject("output_config").get("effort").getAsString(), "xhigh");
        assertEquals(first.get("max_tokens").getAsLong(), 64_000L, "room for the thinking, which counts toward the limit");
        assertTrue(lastUserText(first).contains("Write the game plan."));
        final String second = lastUserText(anthropicBodies(OPUS).get(1));
        assertTrue(second.startsWith("# GAME PLAN\nRamp with Cultivate"), "the turn plan is made with the game plan in view");
        assertTrue(second.contains("Write the plan for turn 3."));
        assertEquals(anthropicBodies(HAIKU).size(), 0, "plans never go to the reviewer");
        assertEquals(agent.stats().plans.get(), 2L);
    }

    @Test
    public void endingASessionForgetsItsConversations() {
        settings.jevEnabled = false;
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"a\"}");
        haikuAnswers.add("{\"ids\":[0],\"escalate\":false,\"reason\":\"b\"}");
        final TieredAgent agent = agent(false);
        agent.decide(priority("s", true, "ONE", 0, false));
        agent.endSession("s");
        agent.decide(priority("s", true, "TWO", 0, false));
        assertEquals(anthropicBodies(HAIKU).get(1).getAsJsonArray("messages").size(), 1);
    }

    /** A plan for another player's turn is asked for in words that fit a teammate's turn as well as an opponent's. */
    @Test
    public void thePlanForAnotherPlayersTurnDoesNotTakeThatPlayerForAnOpponent() {
        final String instructions = TieredAgent.RESPONSE_PLAN_INSTRUCTIONS;
        assertFalse(instructions.contains("what the opponent is doing"), instructions);
        assertTrue(instructions.contains("teammate"), instructions);
    }
}
