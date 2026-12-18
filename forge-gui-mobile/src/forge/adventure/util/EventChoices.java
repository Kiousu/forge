package forge.adventure.util;

import java.util.Set;

/**
 * The rules for the events an inn holds: which sets one may use, and which seed a rolled one gets. The random
 * roll and the player's own choice both ask here, so the two cannot drift apart.
 */
public final class EventChoices {
    private EventChoices() { }

    /**
     * May an event be held with this edition? This is the random roll's rule without its roll for an era. A realm's
     * list of event sets, where it has one, decides alone. Otherwise the edition must not be barred from events,
     * and must be one of the realm's own editions where it lists them, or else not one it restricts. An edition the
     * player excluded is never allowed. A list that is null or empty is one the realm does not have.
     */
    public static boolean editionAllowed(final String code, final String[] allowedEvents, final String[] restrictedEvents,
            final String[] allowedEditions, final String[] restrictedEditions, final Set<String> playerExcluded) {
        if (playerExcluded != null && playerExcluded.contains(code))
            return false;
        if (given(allowedEvents))
            return holds(allowedEvents, code);
        if (holds(restrictedEvents, code))
            return false;
        if (given(allowedEditions))
            return holds(allowedEditions, code);
        return !holds(restrictedEditions, code);
    }

    /**
     * May a Jumpstart event be held with this block? A realm's own Jumpstart list, where it has one, decides alone.
     * Otherwise the block must be a Jumpstart one by its name, and one of the realm's editions where it lists them,
     * or else not one it restricts (these two lists are compared with the block's name, as the roll always did).
     */
    public static boolean jumpstartAllowed(final String blockName, final String[] allowedJumpstart,
            final String[] allowedEditions, final String[] restrictedEditions) {
        if (allowedJumpstart != null)
            return holds(allowedJumpstart, blockName);
        if (!blockName.toUpperCase().contains("JUMPSTART"))
            return false;
        if (allowedEditions != null)
            return holds(allowedEditions, blockName);
        return !holds(restrictedEditions, blockName);
    }

    /**
     * Can the random roll land on an edition? Before it picks a set it rolls for an era, Standard, Pioneer, Modern
     * or Vintage (Vintage alone where the realm says so), and picks within it. An edition that is legal in none
     * of them, such as a digital-only set, is never rolled.
     */
    public static boolean inARolledEra(final boolean vintageOnly, final boolean standard, final boolean pioneer,
            final boolean modern, final boolean vintage) {
        return vintageOnly ? vintage : standard || pioneer || modern || vintage;
    }

    /**
     * The seed of the event an inn rolls. An inn's roll depends on the day and the town alone, so a second event
     * there on the same day would be the first one again, down to its packs and opponents. The number of events
     * the player has finished is mixed in: it is kept in the save, so a restart does not bring the old event back.
     */
    public static long rollSeed(final long datedSeed, final int eventsFinished) {
        return datedSeed + 0x9E3779B97F4A7C15L * eventsFinished;
    }

    private static boolean given(final String[] list) {
        return list != null && list.length > 0;
    }

    private static boolean holds(final String[] list, final String entry) {
        if (list == null)
            return false;
        for (final String each : list) {
            if (entry.equals(each))
                return true;
        }
        return false;
    }
}
