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
}
