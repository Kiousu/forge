package forge.llm.control;

import java.util.regex.Pattern;

/**
 * Catches one kind of slip a model makes: the reason it gives says it passes, and the id it sent does something
 * else. Only that one case is caught, from the wording of the reason; it is asked again once.
 */
final class Contradiction {
    private Contradiction() {
    }

    /**
     * The reason ends in a clause that says "pass": "... so I'll keep it and pass.", "...; pass priority and let it
     * resolve." A reason that passes something else on ("then pass the turn") or only mentions passing earlier
     * ("passing would waste the mana, so I cast ...") does not match.
     */
    private static final Pattern ENDS_IN_PASS = Pattern.compile(
            "(?:\\b(?:so|and|then|thus|therefore)\\b|[,;:])\\s*(?:i(?:'ll| will| should| can)?\\s+)?(?:just\\s+|simply\\s+)?"
                    + "pass(?:\\s+priority)?(?:\\s+(?:and|to)\\s+[^.;]*)?[.!]?\\s*$",
            Pattern.CASE_INSENSITIVE);

    /** True if the reason ends by saying that the player passes. */
    static boolean saysPass(String reasoning) {
        return reasoning != null && ENDS_IN_PASS.matcher(reasoning.trim()).find();
    }
}
