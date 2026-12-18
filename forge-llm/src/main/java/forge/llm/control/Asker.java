package forge.llm.control;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.llm.action.ChoiceOption;

/**
 * What code answering the engine's questions needs from the LLM controller: a way to put a question to the
 * model. Every decision of an LLM seat goes through here; none goes to Forge's built-in AI.
 *
 * <p>Pattern for one engine question:
 * <pre>
 *   return asker.ask("the sacrifice", () -> { ...build options, call pick(...), map the answer... },
 *                    () -> ...the rules-legal default...);
 * </pre>
 * {@code ask} runs the first supplier when a real decision of this game is being made and the model gave an answer;
 * otherwise (the model failed, or the question comes from outside the real game, such as another player's AI
 * looking ahead) it runs the default. A default is a fixed, rules-legal answer with no judgement in it: pass,
 * the minimum, the first listed options, "no" to anything optional. It never consults Forge's AI.
 */
public interface Asker {

    /** The player whose decisions these are. */
    Player getPlayer();

    /**
     * Answers with {@code modelAnswer} when the model can be asked and returns non-null, else with {@code defaultAnswer}
     * (counted as a decision the model did not make, unless the question was not a real decision of this game).
     */
    <R> R ask(String what, Supplier<R> modelAnswer, Supplier<R> defaultAnswer);

    /**
     * Asks the model to pick between {@code min} and {@code max} of the options.
     *
     * @param subject a few words naming the decision, for the turn's record ("Sacrifice (Fling)")
     * @param question the question, ending with a full stop; the count to pick is added
     * @return the picked payloads in the model's order, or null if the model gave no acceptable answer
     */
    <T> List<T> pick(String subject, String question, List<ChoiceOption<T>> options, int min, int max);

    /**
     * As {@link #pick(String, String, List, int, int)}, with a check of the picked payloads: it returns null if they
     * are acceptable, else the problem, which is shown to the model so it can answer again.
     */
    <T> List<T> pick(String subject, String question, List<ChoiceOption<T>> options, int min, int max,
                     Function<List<T>, String> check);

    /** A yes-or-no question; null if the model gave no acceptable answer. */
    Boolean yesNo(String subject, String question, String yes, String no);

    /** A number from {@code min} to {@code max} (any width of range); null if the model gave no acceptable answer. */
    Integer number(String subject, String question, int min, int max);

    /** Options for cards, labelled with their text; {@code seen} shows a hidden card's face (it is shown to this player). */
    List<ChoiceOption<Card>> cardOptions(Iterable<Card> cards, boolean seen);

    /**
     * Whether the model already chose to play this ability (or a mana ability while paying for it), so that a cost it
     * has to pay needs no second "pay this?" question. Costs of effects ("unless you pay") are still asked.
     */
    boolean committedTo(SpellAbility sa);

    /** " (Card name)" naming the ability's source, for questions and records; empty for null. */
    String about(SpellAbility sa);
}
