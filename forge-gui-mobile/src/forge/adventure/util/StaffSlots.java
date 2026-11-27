package forge.adventure.util;

import java.util.Set;

/**
 * Which equipment slots an item may go in. Every item goes in the slot it names,
 * except staves, which name the first staff slot and also fit the second one.
 */
public final class StaffSlots {
    /** The slot staves name in the item data. */
    public static final String FIRST = "Ability1";
    /** The second staff slot. No item names it; it holds a second staff. */
    public static final String SECOND = "Ability3";

    private StaffSlots() {
    }

    /** @return true if an item whose data names {@code itemSlot} may be equipped in {@code slot} */
    public static boolean fits(String itemSlot, String slot) {
        if (itemSlot == null || itemSlot.isEmpty() || slot == null)
            return false;
        return itemSlot.equals(slot) || FIRST.equals(itemSlot) && SECOND.equals(slot);
    }

    /**
     * @param itemSlot     the slot the item's data names
     * @param selectedSlot the slot picked in the inventory screen, or null
     * @param occupied     the slots that hold an item now
     * @return the slot to equip the item in
     */
    public static String choose(String itemSlot, String selectedSlot, Set<String> occupied) {
        if (!FIRST.equals(itemSlot))
            return itemSlot;
        if (fits(itemSlot, selectedSlot))
            return selectedSlot;
        return occupied.contains(FIRST) && !occupied.contains(SECOND) ? SECOND : FIRST;
    }
}
