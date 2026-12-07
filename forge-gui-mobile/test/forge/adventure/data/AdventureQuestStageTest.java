package forge.adventure.data;

import forge.adventure.pointofintrest.PointOfInterest;
import forge.adventure.util.AdventureQuestController;
import org.testng.annotations.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * A stage picks its place once, when its quest is issued. A stage that found none then (the place was added to the
 * game after the world was made) can never be finished, so such a stage is told apart to be given a second look.
 */
public class AdventureQuestStageTest {
    private static AdventureQuestStage stageSentTo(final String... tags) {
        final AdventureQuestStage stage = new AdventureQuestStage();
        stage.objective = AdventureQuestController.ObjectiveTypes.Travel;
        stage.POITags = List.of(tags);
        return stage;
    }

    private static void setStatus(final AdventureQuestStage stage, final AdventureQuestController.QuestStatus status) throws Exception {
        final Field field = AdventureQuestStage.class.getDeclaredField("status");
        field.setAccessible(true);
        field.set(stage, status);
    }

    @Test
    public void aStageSentToAPlaceThatFoundNoneLacksItsTarget() {
        assertTrue(stageSentTo("Arzakon").lacksTarget());
    }

    @Test
    public void aStageThatHasItsPlaceLacksNothing() {
        final AdventureQuestStage stage = stageSentTo("Arzakon");
        stage.setTargetPOI(new PointOfInterest());

        assertFalse(stage.lacksTarget());
    }

    @Test
    public void aStageThatAnyMatchingPlaceServesLacksNothing() {
        final AdventureQuestStage stage = stageSentTo("Arzakon");
        stage.anyPOI = true;

        assertFalse(stage.lacksTarget());
    }

    @Test
    public void aStageThatNeedsNoPlaceLacksNothing() {
        final AdventureQuestStage onTheWorldMap = stageSentTo("Arzakon");
        onTheWorldMap.worldMapOK = true;
        final AdventureQuestStage untagged = stageSentTo();

        assertFalse(onTheWorldMap.lacksTarget());
        assertFalse(untagged.lacksTarget());
    }

    @Test
    public void aStageWhosePlaceComesFromElsewhereLacksNothing() {
        final AdventureQuestStage whereItWasIssued = stageSentTo("Arzakon");
        whereItWasIssued.here = true;
        final AdventureQuestStage fromAnotherStage = stageSentTo("Arzakon");
        fromAnotherStage.POIToken = "$(poi_1)";

        assertFalse(whereItWasIssued.lacksTarget());
        assertFalse(fromAnotherStage.lacksTarget());
    }

    @Test
    public void aStageThatIsOverLacksNothing() throws Exception {
        final AdventureQuestStage complete = stageSentTo("Arzakon");
        setStatus(complete, AdventureQuestController.QuestStatus.COMPLETE);
        final AdventureQuestStage failed = stageSentTo("Arzakon");
        setStatus(failed, AdventureQuestController.QuestStatus.FAILED);

        assertFalse(complete.lacksTarget());
        assertFalse(failed.lacksTarget());
    }

    @Test
    public void aStageWaitingForAnEarlierOneStillLacksItsTarget() {
        // "Defeat Arzakon" is inactive while "Find Arzakon's Castle" is open, and needs the castle just the same
        final AdventureQuestStage stage = stageSentTo("Arzakon");
        stage.objective = AdventureQuestController.ObjectiveTypes.QuestFlag;

        assertTrue(stage.lacksTarget());
    }

    @Test
    public void aStageOfAKindThatNeverPicksAPlaceLacksNothing() {
        final AdventureQuestStage hunt = stageSentTo("Arzakon");
        hunt.objective = AdventureQuestController.ObjectiveTypes.Hunt;
        final AdventureQuestStage none = stageSentTo("Arzakon");
        none.objective = null;

        assertFalse(hunt.lacksTarget());
        assertFalse(none.lacksTarget());
    }
}
