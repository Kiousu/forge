package forge.llm.control;

import java.util.List;

import forge.llm.action.GameAction;

/**
 * Asks the person running the game what to do when the model could not make a decision: after its calls failed
 * {@link LlmPlayerConfig#failureRetries} times with growing waits between them, or after it kept giving answers that
 * break the rules.
 */
public interface FailureResolver {

    /** What the person chose. */
    enum Choice {
        /** Try the model again (another round of retries). */
        RETRY,
        /** The person makes this one decision: {@link Resolution#picks()} holds the ids of the options they picked. */
        PICK,
        /** Use the fixed rules-legal default for this decision (pass, no attack, the minimum, the first option). */
        DEFAULT,
        /** The LLM seat concedes the game. */
        CONCEDE
    }

    record Resolution(Choice choice, List<Integer> picks) {
        public static Resolution of(Choice choice) {
            return new Resolution(choice, List.of());
        }
    }

    /**
     * @param seat      the LLM seat's name
     * @param problem   what went wrong, in a sentence
     * @param question  the decision the model was asked
     * @param options   the options it had (ids are the options' own ids)
     * @param minPicks  fewest options a decision may pick
     * @param maxPicks  most options a decision may pick
     */
    Resolution resolve(String seat, String problem, String question, List<? extends GameAction> options, int minPicks, int maxPicks);

    /** No one to ask: always the default. Used by tests and by {@code --on-failure default}. */
    FailureResolver USE_DEFAULT = (seat, problem, question, options, min, max) -> Resolution.of(Choice.DEFAULT);

    /** No one to ask: the seat concedes. Used by {@code --on-failure concede}, and for "ask" when nobody can be asked. */
    FailureResolver CONCEDE = (seat, problem, question, options, min, max) -> Resolution.of(Choice.CONCEDE);
}
