package forge.adventure.util;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class StaffSlotsTest {
    private static Set<String> occupied(String... slots) {
        return new HashSet<>(Arrays.asList(slots));
    }

    @Test
    public void otherItemsFitOnlyTheirOwnSlot() {
        Assert.assertTrue(StaffSlots.fits("Neck", "Neck"));
        Assert.assertFalse(StaffSlots.fits("Neck", "Body"));
        Assert.assertFalse(StaffSlots.fits("Neck", StaffSlots.SECOND));
        // runes stay out of the staff slots, and staves out of the rune slot
        Assert.assertFalse(StaffSlots.fits("Ability2", StaffSlots.FIRST));
        Assert.assertFalse(StaffSlots.fits("Ability2", StaffSlots.SECOND));
        Assert.assertFalse(StaffSlots.fits(StaffSlots.FIRST, "Ability2"));
    }

    @Test
    public void stavesFitBothStaffSlots() {
        Assert.assertTrue(StaffSlots.fits("Ability1", "Ability1"));
        Assert.assertTrue(StaffSlots.fits("Ability1", "Ability3"));
    }

    @Test
    public void missingSlotFitsNothing() {
        Assert.assertFalse(StaffSlots.fits(null, "Neck"));
        Assert.assertFalse(StaffSlots.fits("", "Neck"));
        Assert.assertFalse(StaffSlots.fits("Neck", null));
        Assert.assertFalse(StaffSlots.fits(null, null));
    }

    @Test
    public void otherItemsAlwaysGoToTheirOwnSlot() {
        Assert.assertEquals(StaffSlots.choose("Neck", null, Collections.emptySet()), "Neck");
        Assert.assertEquals(StaffSlots.choose("Neck", "Body", occupied("Neck")), "Neck");
        Assert.assertEquals(StaffSlots.choose("Ability2", StaffSlots.SECOND, Collections.emptySet()), "Ability2");
    }

    @Test
    public void staffGoesToTheSelectedStaffSlot() {
        Assert.assertEquals(StaffSlots.choose("Ability1", "Ability3", Collections.emptySet()), "Ability3");
        Assert.assertEquals(StaffSlots.choose("Ability1", "Ability3", occupied("Ability1", "Ability3")), "Ability3");
        Assert.assertEquals(StaffSlots.choose("Ability1", "Ability1", occupied("Ability1")), "Ability1");
    }

    @Test
    public void staffWithNoStaffSlotSelectedTakesTheFirstEmptyOne() {
        Assert.assertEquals(StaffSlots.choose("Ability1", null, Collections.emptySet()), "Ability1");
        Assert.assertEquals(StaffSlots.choose("Ability1", null, occupied("Ability1")), "Ability3");
        Assert.assertEquals(StaffSlots.choose("Ability1", null, occupied("Ability3")), "Ability1");
        Assert.assertEquals(StaffSlots.choose("Ability1", null, occupied("Ability1", "Ability3")), "Ability1");
        // a selected slot the staff does not fit is the same as none selected
        Assert.assertEquals(StaffSlots.choose("Ability1", "Neck", occupied("Ability1")), "Ability3");
    }
}
