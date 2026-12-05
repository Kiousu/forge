package forge.adventure.util;

/**
 * Lines for forge.log about loot: what is being looted, and for every reward that has a chance, that chance, the
 * number rolled and whether it dropped. A drop rate that looks wrong can then be read from the log.
 */
public final class LootLog {
    private LootLog() { }

    /** The game's rule for a reward: without a chance it is always given, otherwise the roll must not be above it. */
    public static boolean drops(final float chance, final float roll) {
        return chance == 0 || roll <= chance;
    }

    /** The line for one roll of a reward that has a chance. */
    public static String line(final String type, final String what, final float chance, final float roll) {
        return "[loot] " + type + (what == null || what.isEmpty() ? "" : " " + what)
                + ": chance " + chance + ", rolled " + roll + " -> " + (drops(chance, roll) ? "drop" : "no drop");
    }

    /** The line that names what the rolls after it are for. */
    public static String source(final String what) {
        return "[loot] from " + what;
    }
}
