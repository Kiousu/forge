package forge.llm.control;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import org.testng.annotations.Test;

public class ContradictionTest {

    @Test
    public void aReasonThatEndsInPassingSaysPass() {
        assertTrue(Contradiction.saysPass("Treefolk 163 blocks the 4/3 Soulstone Sanctuary, and the Nursery indestructible ability "
                + "would keep the Treefolk alive for only 2 mana, but the Nursery is a valuable landfall engine, so I'll keep it and pass."));
        assertTrue(Contradiction.saysPass("Nothing here threatens my board, so I pass."));
        assertTrue(Contradiction.saysPass("The trigger is harmless; pass priority and let it resolve."));
        assertTrue(Contradiction.saysPass("No good response, so I will just pass"));
    }

    @Test
    public void aReasonForAnActionDoesNotSayPass() {
        assertFalse(Contradiction.saysPass("Playing Elven Passage first so landfall doubles Mossborn Hydra and I can crack it for a Forest."));
        assertFalse(Contradiction.saysPass("Cast Icetill Explorer as planned, then pass the turn with a blocker back."));
        assertFalse(Contradiction.saysPass("Passing would waste the mana, so I cast the Hydra now."));
        assertFalse(Contradiction.saysPass("Beholding the Cultivator untaps the fetched Forest."));
        assertFalse(Contradiction.saysPass(""));
        assertFalse(Contradiction.saysPass(null));
    }
}
