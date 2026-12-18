package forge.llm.run;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.util.List;

import org.testng.annotations.Test;

public class RunOptionsTest {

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
}
