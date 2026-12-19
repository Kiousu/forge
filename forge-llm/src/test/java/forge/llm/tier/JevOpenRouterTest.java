package forge.llm.tier;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.testng.annotations.Test;

/** Jev through OpenRouter's System One endpoint, against a local stand-in for it. */
public class JevOpenRouterTest {

    @Test
    public void theOpenRouterPresetPointsAtItsSystemOneEndpointWithJev114() {
        final TierSettings s = new TierSettings().useJevProvider(TierSettings.JevProvider.OPENROUTER);
        assertEquals(s.jevBaseUrl + s.jevPath, "https://openrouter.ai/api/v1/systemone");
        assertEquals(s.jevModel, "typesafe/jev-1.14");
        assertEquals(TierSettings.JevProvider.parse("openrouter"), TierSettings.JevProvider.OPENROUTER);
    }

    @Test
    public void yesNoQuestionsCarryBothAnswersAndTheReportedCostIsRead() throws Exception {
        try (FakeServer server = new FakeServer(r -> FakeServer.Response.ok("{\"id\":\"gen-dec-1\",\"model\":\"typesafe/jev-1.14\","
                + "\"provider\":\"TypeSafe\",\"answers\":{\"attack\":{\"type\":\"noul\",\"noul\":0.83},"
                + "\"pick\":{\"type\":\"choice\",\"choice\":\"b\",\"confidence\":0.75,\"probabilities\":{\"b\":0.84}}},"
                + "\"usage\":{\"input_tokens\":476,\"output_tokens\":70,\"cost\":0.000019992}}"))) {
            final JevClient client = new JevClient(server.url(), "/v1/systemone", "or-key", "typesafe/jev-1.14");
            final Map<String, JevClient.Question> qs = new LinkedHashMap<>();
            qs.put("attack", JevClient.Question.noul("Attack with the Bear?"));
            qs.put("pick", JevClient.Question.choice("Which?", Map.of("a", "first", "b", "second")));
            final JevClient.Result r = client.ask("state", qs, Duration.ofSeconds(5));

            final FakeServer.Received sent = server.received.get(0);
            assertEquals(sent.path(), "/v1/systemone");
            assertEquals(sent.header("Authorization"), "Bearer or-key");
            assertTrue(sent.body().contains("\"model\":\"typesafe/jev-1.14\""), sent.body());
            assertTrue(sent.body().contains("\"criteria\":{\"true\":\"Yes.\",\"false\":\"No.\"}"), sent.body());
            assertEquals(r.answers().get("attack").probability(), 0.83, 1e-9);
            assertEquals(r.answers().get("pick").choice(), "b");
            assertEquals(r.inputTokens(), 476);
            assertEquals(r.costUsd(), 0.000019992, 1e-12);
        }
    }

    @Test
    public void aReportedCostReplacesTheEstimateForTheDecider() {
        final TierSettings s = new TierSettings().useJevProvider(TierSettings.JevProvider.OPENROUTER);
        final TierStats stats = new TierStats();
        stats.inputTokens.get(Tier.DECIDER).set(1_000_000);
        assertEquals(stats.estimatedCostUsd(s), 0.042, 1e-9, "estimated from the price table");
        stats.reportedDeciderMicroUsd.set(20);
        assertEquals(stats.estimatedCostUsd(s), 0.00002, 1e-12, "as billed");
    }
}
