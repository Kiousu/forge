package forge.adventure.util;

import org.testng.annotations.Test;

import java.util.Set;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

public class EventChoicesTest {
    private static final String[] BARRED = {"LEA", "CNS"};

    @Test
    public void allowASetThatNothingBars() {
        assertTrue(EventChoices.editionAllowed("BRO", null, BARRED, null, new String[]{"XYZ"}, Set.of()));
    }

    @Test
    public void refuseASetBarredFromEvents() {
        assertFalse(EventChoices.editionAllowed("LEA", null, BARRED, null, null, null));
    }

    @Test
    public void refuseASetTheRealmRestricts() {
        assertFalse(EventChoices.editionAllowed("BRO", null, BARRED, null, new String[]{"BRO"}, null));
    }

    @Test
    public void allowOnlyTheRealmsOwnSetsWhereItListsThem() {
        assertTrue(EventChoices.editionAllowed("ISD", null, BARRED, new String[]{"ISD"}, new String[]{"ISD"}, null));
        assertFalse(EventChoices.editionAllowed("BRO", null, BARRED, new String[]{"ISD"}, null, null));
    }

    @Test
    public void letTheEventWhitelistBeatTheOtherLists() {
        assertTrue(EventChoices.editionAllowed("LEA", new String[]{"LEA"}, BARRED, new String[]{"ISD"}, new String[]{"LEA"}, null));
        assertFalse(EventChoices.editionAllowed("BRO", new String[]{"LEA"}, null, null, null, null));
    }

    @Test
    public void refuseASetThePlayerExcludedEvenOnTheWhitelist() {
        assertFalse(EventChoices.editionAllowed("BRO", null, null, null, null, Set.of("BRO")));
        assertFalse(EventChoices.editionAllowed("LEA", new String[]{"LEA"}, null, null, null, Set.of("LEA")));
    }

    @Test
    public void treatEmptyWhitelistsAsNotGiven() {
        assertTrue(EventChoices.editionAllowed("BRO", new String[0], BARRED, new String[0], null, null));
    }

    @Test
    public void tolerateAnEmptyEntryInAList() {
        assertTrue(EventChoices.editionAllowed("BRO", null, new String[]{null, "LEA"}, null, new String[]{null}, null));
        assertFalse(EventChoices.editionAllowed("LEA", null, new String[]{null, "LEA"}, null, null, null));
    }

    @Test
    public void refuseASetThatNoEraOfTheRollHolds() {
        assertFalse(EventChoices.inARolledEra(false, false, false, false, false));
    }

    @Test
    public void allowASetOfAnyEraTheRollCanLandOn() {
        assertTrue(EventChoices.inARolledEra(false, true, false, false, false));
        assertTrue(EventChoices.inARolledEra(false, false, true, false, false));
        assertTrue(EventChoices.inARolledEra(false, false, false, true, false));
        assertTrue(EventChoices.inARolledEra(false, false, false, false, true));
    }

    @Test
    public void allowOnlyVintageSetsWhereTheRealmRollsVintageAlone() {
        assertTrue(EventChoices.inARolledEra(true, false, false, false, true));
        assertFalse(EventChoices.inARolledEra(true, true, true, true, false));
    }

    @Test
    public void offerJumpstartBlocksByName() {
        assertTrue(EventChoices.jumpstartAllowed("Jumpstart 2022", null, null, null));
        assertFalse(EventChoices.jumpstartAllowed("Ravnica", null, null, null));
        assertFalse(EventChoices.jumpstartAllowed("Jumpstart 2022", null, null, new String[]{"Jumpstart 2022"}));
    }

    @Test
    public void offerOnlyTheRealmsJumpstartListWhereItHasOne() {
        assertTrue(EventChoices.jumpstartAllowed("Innistrad Packs", new String[]{"Innistrad Packs"}, null, null));
        assertFalse(EventChoices.jumpstartAllowed("Jumpstart 2022", new String[]{"Innistrad Packs"}, null, null));
    }

    @Test
    public void keepTheDatedSeedUntilAnEventIsFinished() {
        assertEquals(EventChoices.rollSeed(20441L, 0), 20441L);
    }

    @Test
    public void rollADifferentEventAfterEachFinishedOne() {
        assertNotEquals(EventChoices.rollSeed(20441L, 1), 20441L);
        assertNotEquals(EventChoices.rollSeed(20441L, 2), EventChoices.rollSeed(20441L, 1));
        assertNotEquals(EventChoices.rollSeed(Long.MAX_VALUE, 3), EventChoices.rollSeed(Long.MAX_VALUE, 2));
    }
}
