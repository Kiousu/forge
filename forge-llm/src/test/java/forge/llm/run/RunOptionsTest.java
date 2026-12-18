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
        assertEquals(parse().playerConfig().decisionTimeoutSeconds, 180);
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
        assertEquals(s.strategistModel, "claude-opus-5-5");
        assertEquals(parse("--wait-for-model").playerConfig().decisionTimeoutSeconds, 0);
        assertFalse(parse("--jev", "off").tierSettings().jevEnabled);
    }

    @Test
    public void choicesAndManaPaymentAreOnUnlessTurnedOff() {
        forge.llm.control.LlmPlayerConfig on = parse().playerConfig();
        assertTrue(on.choices);
        assertTrue(on.manaPayment);
        forge.llm.control.LlmPlayerConfig off = parse("--choices", "off", "--mana", "false").playerConfig();
        assertFalse(off.choices);
        assertFalse(off.manaPayment);
        assertTrue(parse("--mana", "on").playerConfig().manaPayment);
    }
}
