package forge.player;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import forge.card.MagicColor;
import forge.game.GameEntityView;
import forge.game.player.actions.ActivateAbilityAction;
import forge.game.player.actions.ColorChoiceAction;
import forge.game.player.actions.ConfirmAction;
import forge.game.player.actions.PassPriorityAction;
import forge.game.player.actions.PlayerAction;
import forge.game.player.actions.SelectCardAction;
import forge.game.player.actions.SelectPlayerAction;

/**
 * The inputs of a turn, grouped for the player who has to say where a loop starts: one row for each thing they did at
 * their own priority (a land played, a land tapped, an ability activated), with the choices and passes that followed
 * folded into it. A land play alone is six inputs or more, and a list of every input is too long to find a start in.
 */
final class LoopSteps {
    /** How many of the things picked or targeted in a row are named in it. A row is one line, shrunk to fit. */
    private static final int MAX_NAMED = 3;
    /** How much of an ability's text a row shows. */
    private static final int MAX_ABILITY_LENGTH = 30;

    /**
     * @param start where the row begins among the inputs
     * @param label what the player did, and what they picked or targeted while it played out
     */
    record Row(int start, String label) { }

    private LoopSteps() {
    }

    /**
     * @param steps         the inputs, in the order they were made
     * @param proposedStart an input the loop may have to start at, which begins a row whatever it is
     * @param describeStep  the wording of a single input, for those this list has no better words for
     */
    static List<Row> rows(final List<PlayerAction> steps, final int proposedStart,
                          final Function<PlayerAction, String> describeStep) {
        final List<Row> rows = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= steps.size(); i++) {
            if (i == steps.size() || i == proposedStart || startsARow(steps.get(i))) {
                rows.add(new Row(start, label(steps.subList(start, i), describeStep)));
                start = i;
            }
        }
        return rows;
    }

    /**
     * The row to offer as the start of the loop. When the turn ends in the same rows played twice over, the player
     * has shown a whole round and its start is known. Otherwise it is the row holding the start the game proposes.
     * A round is never taken to start after that row: what the game proposes is one stretch of play, and the same
     * thing done twice inside it, or steps of the turn passed through at its end, are parts of it.
     */
    static int suggestedRow(final List<Row> rows, final int proposedStart) {
        final int count = rows.size();
        int proposed = 0;
        while (proposed + 1 < count && rows.get(proposed + 1).start() <= proposedStart) {
            proposed++;
        }
        int round = 0;
        int covered = 0;
        for (int length = 1; length * 2 <= count; length++) {
            // how far back from the end each row is the same as the one a round before it
            int same = 0;
            while (same + length < count
                    && rows.get(count - 1 - same).label().equals(rows.get(count - 1 - same - length).label())) {
                same++;
            }
            // a round counts once it was played twice in full; the one covering more of the turn is the loop
            if (same >= length && same + length > covered && count - length <= proposed) {
                covered = same + length;
                round = length;
            }
        }
        return round > 0 ? count - round : proposed;
    }

    /**
     * Text as a row of a list can show it: the mobile list takes " {" for the start of a mana cost, draws the text
     * before it as a title and tries to read the rest as mana symbols.
     */
    static String withoutBraces(final String text) {
        return text.replace("{", "").replace("}", "");
    }

    /** Something done at the player's own priority: a card played or used, or a pass that moves the turn on. */
    private static boolean startsARow(final PlayerAction step) {
        return step instanceof ActivateAbilityAction
                || step instanceof SelectCardAction select && select.getPrompt() == PlayerAction.Prompt.PRIORITY
                || step instanceof PassPriorityAction pass && pass.wasStackEmpty();
    }

    private static String label(final List<PlayerAction> row, final Function<PlayerAction, String> describeStep) {
        final List<String> named = new ArrayList<>();
        for (final PlayerAction step : row.subList(1, row.size())) {
            final String name = picked(step, describeStep);
            if (name != null && (named.isEmpty() || !named.get(named.size() - 1).equals(name))) {
                named.add(name);
            }
        }
        final StringBuilder label = new StringBuilder(done(row.get(0), describeStep));
        for (int i = 0; i < named.size() && i < MAX_NAMED; i++) {
            label.append(i == 0 ? " (" : ", ").append(named.get(i));
        }
        if (named.size() > MAX_NAMED) {
            label.append(", ...");
        }
        if (!named.isEmpty()) {
            label.append(')');
        }
        return label.toString();
    }

    /** What the player did to begin the row: the card and the ability of it they used. */
    private static String done(final PlayerAction step, final Function<PlayerAction, String> describeStep) {
        final String ability = step instanceof ActivateAbilityAction activate ? activate.getAbilityDescription()
                : step instanceof SelectCardAction select ? select.getAbilityDescription() : null;
        final String name = nameOf(step);
        if (ability == null || ability.isBlank() || name == null) {
            return describeStep.apply(step);
        }
        final String text = shortened(ability);
        // a spell's own text already begins with its name
        return text.startsWith(name) ? text : name + ": " + text;
    }

    /**
     * An ability's text as a row can show it: without the curly braces of its symbols, and cut off at a word when
     * it is long.
     */
    private static String shortened(final String ability) {
        String text = withoutBraces(ability).trim();
        if (text.endsWith(".")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.length() <= MAX_ABILITY_LENGTH) {
            return text;
        }
        final int space = text.lastIndexOf(' ', MAX_ABILITY_LENGTH);
        return text.substring(0, space > 0 ? space : MAX_ABILITY_LENGTH) + "...";
    }

    /** What an input after the first one picked, when that tells one round from another; null when it does not. */
    private static String picked(final PlayerAction step, final Function<PlayerAction, String> describeStep) {
        if (step instanceof SelectCardAction || step instanceof SelectPlayerAction) {
            return nameOf(step);
        }
        if (step instanceof ColorChoiceAction color) {
            return MagicColor.Color.fromByte(color.getColor()).getTranslatedName();
        }
        if (step instanceof ConfirmAction confirm && !confirm.isConfirmed()) {
            return describeStep.apply(step);
        }
        return null;
    }

    private static String nameOf(final PlayerAction step) {
        final GameEntityView entity = step.getGameEntityView();
        return entity == null ? null : entity.getName();
    }
}
