package forge.llm.run;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.util.List;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.util.Localizer;

public class RunOptionsTest {

    /** A Jev key given in the settings file says where Jev is asked, as one from the environment does. */
    @Test
    public void anOpenRouterKeyInTheOptionsSendsJevThroughOpenRouterUnlessAProviderIsNamed() {
        assertEquals(RunOptions.of(java.util.Map.of("jev-api-key", "sk-or-v1-0123")).tierSettings().jevBaseUrl,
                "https://openrouter.ai/api");
        assertEquals(RunOptions.of(java.util.Map.of("jev-api-key", "sk-or-v1-0123", "jev-provider", "aiml")).tierSettings().jevBaseUrl,
                "https://api.aimlapi.com");
        assertEquals(RunOptions.of(java.util.Map.of("jev-api-key", "ts-0123")).tierSettings().jevBaseUrl,
                "https://api.typesafe.ai");
    }

    /**
     * A game in which every decision waits for a model takes far longer than one played by a stub: a limit set for
     * the stubs would stop it halfway and score it as a draw.
     */
    @Test
    public void aGameAgainstRealModelsHasNoTimeLimitUnlessOneIsGiven() {
        assertEquals(RunOptions.of(java.util.Map.of("agent", "tiered")).gameTimeoutSeconds(600), 0, "0 is no limit");
        assertEquals(RunOptions.of(java.util.Map.of("agent", "tiered", "timeout", "1200")).gameTimeoutSeconds(600), 1200);
        assertEquals(RunOptions.of(java.util.Map.of("agent", "heuristic")).gameTimeoutSeconds(600), 600);
        assertEquals(RunOptions.of(java.util.Map.of()).gameTimeoutSeconds(900), 900, "the stub agent is the default");
        assertEquals(RunOptions.of(java.util.Map.of("timeout", "30")).gameTimeoutSeconds(900), 30);
    }

    // PhaseType carries localized display names, so the Localizer must be loaded before the player config is made
    @BeforeClass
    public void loadLocalizer() {
        Localizer.getInstance().initialize("en-US", "../forge-gui/res/languages/");
    }

    private static RunOptions parse(String... args) {
        return RunOptions.parse(args);
    }

    @Test
    public void optionsWithAndWithoutValuesAreParsed() {
        RunOptions o = parse("--format", "commander", "--log", "--seed", "42");
        assertEquals(o.get("seed"), "42");
        assertTrue(o.has("log"));
        assertFalse(o.has("games"));
        assertEquals(o.getInt("games", 3), 3);
        assertEquals(o.getInt("seed", 0), 42);
    }

    @Test
    public void aBareWordIsAMistakeNotSilentlyIgnored() {
        assertThrows(IllegalArgumentException.class, () -> parse("commander"));
    }

    @Test
    public void formatDefaultsToConstructedAndRejectsUnknownNames() {
        assertEquals(parse().format(), Format.CONSTRUCTED);
        assertEquals(parse("--format", "Commander").format(), Format.COMMANDER);
        assertThrows(IllegalArgumentException.class, () -> parse("--format", "pauper").format());
    }

    @Test
    public void seatsComeFromTheOptionOrTheCallersDefault() {
        assertEquals(parse().seatKinds("human,llm,ai"), List.of(Seat.Kind.HUMAN, Seat.Kind.LLM, Seat.Kind.AI));
        assertEquals(parse("--seats", "LLM, ai ,ai").seatKinds("human,llm"), List.of(Seat.Kind.LLM, Seat.Kind.AI, Seat.Kind.AI));
        assertThrows(IllegalArgumentException.class, () -> parse("--seats", "llm").seatKinds("llm,ai"));
        assertThrows(IllegalArgumentException.class, () -> parse("--seats", "llm,robot").seatKinds("llm,ai"));
    }

    @Test
    public void deckSpecsAreNumberedFromOneAndOptional() {
        RunOptions o = parse("--deck1", "mine.dck", "--deck3", "random");
        assertEquals(o.deckSpec(1), "mine.dck");
        assertNull(o.deckSpec(2));
        assertEquals(o.deckSpec(3), "random");
    }

    @Test
    public void defaultsApplyOnlyWhenNothingWasGiven() {
        assertEquals(parse().withDefault("agent", "pass").agentKind(), "pass");
        assertEquals(parse("--agent", "heuristic").withDefault("agent", "pass").agentKind(), "heuristic");
    }

    @Test
    public void theDefaultTimeoutAndRetryOptionsReachThePlayerConfig() {
        assertEquals(parse().playerConfig().decisionTimeoutSeconds, 360);
        assertEquals(parse("--decision-timeout", "60").playerConfig().decisionTimeoutSeconds, 60);
        assertEquals(parse("--max-retries", "3").playerConfig().maxRetries, 3);
    }

    @Test
    public void anUnknownAgentIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> parse("--agent", "nonsense").createAgent());
    }

    @Test
    public void theTieredAgentsSettingsComeFromTheOptions() {
        final forge.llm.tier.TierSettings s = parse("--jev-provider", "aiml", "--jev-threshold", "0.55", "--wait-for-model",
                "--first-tier", "attack=reviewer,block=strategist", "--stack-tier", "reviewer",
                "--reviewer-effort", "medium").tierSettings();
        assertEquals(s.jevBaseUrl, "https://api.aimlapi.com");
        assertEquals(s.jevModel, "typesafe/jev-1.14");
        assertEquals(s.jevConfidenceThreshold, 0.55, 1e-9);
        assertTrue(s.waitForModel);
        assertEquals(s.timeout(forge.llm.tier.Tier.STRATEGIST), null);
        assertEquals(s.firstTier.get(forge.llm.agent.DecisionKind.ATTACK), forge.llm.tier.Tier.REVIEWER);
        assertEquals(s.firstTier.get(forge.llm.agent.DecisionKind.BLOCK), forge.llm.tier.Tier.STRATEGIST);
        assertEquals(s.firstTier.get(forge.llm.agent.DecisionKind.PRIORITY), forge.llm.tier.Tier.DECIDER);
        assertEquals(s.opponentStackTier, forge.llm.tier.Tier.REVIEWER);
        assertEquals(s.reviewerEffort, "medium");
        assertEquals(s.strategistModel, "claude-sonnet-5-5", "Sonnet plans unless another strategist is named");
        assertEquals(parse("--strategist-model", "claude-opus-5-5").tierSettings().strategistModel, "claude-opus-5-5");
        assertTrue(s.planContinues, "the strategist stands in the reviewer's place unless asked otherwise");
        assertEquals(s.strategistContinueEffort, "low");
        assertFalse(parse("--plan-continues", "off").tierSettings().planContinues);
        assertEquals(parse("--plan-continues", "on", "--continue-effort", "medium").tierSettings().strategistContinueEffort, "medium");
        assertEquals(parse("--wait-for-model").playerConfig().decisionTimeoutSeconds, 0);
        assertFalse(parse("--jev", "off").tierSettings().jevEnabled);
    }
}
