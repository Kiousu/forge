package forge.llm.prompt;

import static org.testng.Assert.assertEquals;

import org.testng.annotations.Test;

public class PromptBuilderTest {

    @Test
    public void notesThatFitAreShownWhole() {
        assertEquals(PromptBuilder.lastPart("T1 Main: Play land\nT1 Main: Cast Bear", 100), "T1 Main: Play land\nT1 Main: Cast Bear");
        assertEquals(PromptBuilder.lastPart("", 100), "");
    }

    /** A turn of very many decisions is cut to its most recent notes, whole lines only, and the prompt says so. */
    @Test
    public void notesThatAreTooLongAreCutToTheirMostRecentLines() {
        final String notes = "T1 Main: one\nT1 Main: two\nT1 Main: three\nT1 Main: four";
        assertEquals(PromptBuilder.lastPart(notes, 30), "... (2 earlier lines left out)\nT1 Main: three\nT1 Main: four");
    }

    /** The last note is shown even when it alone is longer than the limit: it is never cut in the middle. */
    @Test
    public void theLastNoteIsAlwaysShownWhole() {
        assertEquals(PromptBuilder.lastPart("T1 Main: one\nT1 Main: a very long note", 5), "... (1 earlier lines left out)\nT1 Main: a very long note");
    }
    private static String plans(forge.llm.context.Memory memory) {
        final StringBuilder sb = new StringBuilder();
        PromptBuilder.appendPlans(sb, memory, false);
        return sb.toString();
    }

    private static forge.llm.context.Memory memory(String gamePlan, int gamePlanTurn, String threats, int threatsTurn) {
        return new forge.llm.context.Memory("", "", gamePlan, "the turn plan", "", "", java.util.List.of(), java.util.List.of(),
                threats, threatsTurn, gamePlanTurn);
    }

    /** The threat note is shown to every model that reads the memory, after the game plan, with the turn it is from. */
    @Test
    public void theThreatNoteIsShownAfterTheGamePlanWithItsTurn() {
        final String shown = plans(memory("the game plan", 0, "Bob: one more artifact makes two Constructs.", 7));
        final int game = shown.indexOf("## Game plan");
        final int threats = shown.indexOf("## Threats");
        final int turn = shown.indexOf("## Plan for this turn");
        org.testng.Assert.assertTrue(game >= 0 && game < threats && threats < turn, shown);
        org.testng.Assert.assertTrue(shown.contains("written in turn 7"), shown);
        org.testng.Assert.assertTrue(shown.contains("Bob: one more artifact makes two Constructs."), shown);
        org.testng.Assert.assertFalse(plans(memory("the game plan", 0, "", 0)).contains("## Threats"), "no note, no heading");
    }

    /**
     * The game plan is shown as what it is: a reading made at the start of the game, or in the turn it was rewritten
     * in, that what has happened since comes before. It is not shown as an order to follow.
     */
    @Test
    public void theGamePlanIsShownAsAnEarlierReadingNotAsAnOrder() {
        final String first = plans(memory("the game plan", 0, "", 0));
        org.testng.Assert.assertFalse(first.contains("follow it unless the board has changed"), first);
        org.testng.Assert.assertTrue(first.contains("written at the start of the game"), first);
        org.testng.Assert.assertTrue(first.contains("come before it"), first);
        final String rewritten = plans(memory("the new game plan", 9, "", 0));
        org.testng.Assert.assertTrue(rewritten.contains("rewritten in turn 9"), rewritten);
        org.testng.Assert.assertFalse(rewritten.contains("written at the start of the game"), rewritten);
    }
}
