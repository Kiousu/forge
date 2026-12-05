package forge.adventure.util;

import org.testng.Assert;
import org.testng.annotations.Test;

public class LootLogTest {

    @Test
    public void aLineTellsWhatWasRolledForItsChanceTheRollAndThatItDropped() {
        Assert.assertEquals(LootLog.line("item", "Crown of Growth", 0.1f, 0.0432f),
                "[loot] item Crown of Growth: chance 0.1, rolled 0.0432 -> drop");
    }

    @Test
    public void aLineTellsOfAMiss() {
        Assert.assertEquals(LootLog.line("cardPackShop", "BLB", 0.1f, 0.5731f),
                "[loot] cardPackShop BLB: chance 0.1, rolled 0.5731 -> no drop");
    }

    @Test
    public void aRewardWithoutANameIsLoggedByItsKindAlone() {
        Assert.assertEquals(LootLog.line("randomCard", "", 0.5f, 0.75f), "[loot] randomCard: chance 0.5, rolled 0.75 -> no drop");
        Assert.assertEquals(LootLog.line("randomCard", null, 0.5f, 0.25f), "[loot] randomCard: chance 0.5, rolled 0.25 -> drop");
    }

    // the rule the game has always used: the roll must not be above the chance
    @Test
    public void aRollUpToTheChanceDrops() {
        Assert.assertTrue(LootLog.drops(0.1f, 0.0f));
        Assert.assertTrue(LootLog.drops(0.1f, 0.1f));
        Assert.assertFalse(LootLog.drops(0.1f, 0.100001f));
        Assert.assertFalse(LootLog.drops(0.1f, 0.99f));
    }

    // a reward written without a chance is always given
    @Test
    public void aChanceOfZeroAlwaysDrops() {
        Assert.assertTrue(LootLog.drops(0f, 0.99f));
    }

    @Test
    public void theLineAndTheRuleAgree() {
        Assert.assertTrue(LootLog.line("item", "Boots", 0.1f, 0.1f).endsWith("-> drop"));
        Assert.assertTrue(LootLog.line("item", "Boots", 0.1f, 0.100001f).endsWith("-> no drop"));
    }

    @Test
    public void aSourceLineNamesWhatIsBeingLooted() {
        Assert.assertEquals(LootLog.source("Gorilla (map object 67)"), "[loot] from Gorilla (map object 67)");
    }
}
