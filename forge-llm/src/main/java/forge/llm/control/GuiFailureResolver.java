package forge.llm.control;

import java.util.ArrayList;
import java.util.List;

import forge.gui.util.SGuiChoose;
import forge.gui.util.SOptionPane;
import forge.llm.action.GameAction;

/** Asks in Forge's window (the lobby's LLM seat and {@code llm play}). */
public final class GuiFailureResolver implements FailureResolver {

    @Override
    public synchronized Resolution resolve(String seat, String problem, String question, List<? extends GameAction> options,
                                           int minPicks, int maxPicks) {
        final List<String> buttons = List.of("Try the model again", "Decide this myself", "Use the default", "Concede for " + seat);
        final int answer = SOptionPane.showOptionDialog(seat + " could not make a decision.\n\n" + problem
                + "\n\nThe question was: " + question, "LLM seat", null, buttons, 0);
        switch (answer) {
            case 0 -> {
                return Resolution.of(Choice.RETRY);
            }
            case 1 -> {
                final List<GameAction> picked = SGuiChoose.getChoices(question, minPicks, maxPicks, new ArrayList<>(options),
                        null, GameAction::describe);
                if (picked == null) {
                    return resolve(seat, problem, question, options, minPicks, maxPicks);
                }
                final List<Integer> ids = new ArrayList<>();
                for (GameAction a : picked) {
                    ids.add(a.id());
                }
                return new Resolution(Choice.PICK, ids);
            }
            case 3 -> {
                return Resolution.of(Choice.CONCEDE);
            }
            default -> {
                return Resolution.of(Choice.DEFAULT);
            }
        }
    }
}
