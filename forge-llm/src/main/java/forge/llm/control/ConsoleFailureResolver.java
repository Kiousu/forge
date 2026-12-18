package forge.llm.control;

import java.io.Console;
import java.util.ArrayList;
import java.util.List;

import forge.llm.action.GameAction;

/** Asks on the terminal (headless runs started from one). */
public final class ConsoleFailureResolver implements FailureResolver {
    private final Console console;

    public ConsoleFailureResolver(Console console) {
        this.console = console;
    }

    @Override
    public synchronized Resolution resolve(String seat, String problem, String question, List<? extends GameAction> options,
                                           int minPicks, int maxPicks) {
        console.printf("%n[llm] %s could not decide: %s%n[llm] The question was: %s%n", seat, problem, question);
        for (GameAction a : options) {
            console.printf("    [%d] %s%n", a.id(), a.describe());
        }
        while (true) {
            final String line = console.readLine("[llm] r = try the model again, d = use the default, c = concede, "
                    + "or type option ids (%d to %d of them) to decide yourself: ", minPicks, maxPicks);
            if (line == null) {
                return Resolution.of(Choice.CONCEDE);
            }
            final String t = line.trim().toLowerCase();
            switch (t) {
                case "r" -> {
                    return Resolution.of(Choice.RETRY);
                }
                case "d" -> {
                    return Resolution.of(Choice.DEFAULT);
                }
                case "c" -> {
                    return Resolution.of(Choice.CONCEDE);
                }
                default -> {
                    final List<Integer> ids = new ArrayList<>();
                    try {
                        for (String part : t.split("[,\\s]+")) {
                            if (!part.isEmpty()) {
                                ids.add(Integer.parseInt(part));
                            }
                        }
                    } catch (NumberFormatException e) {
                        console.printf("[llm] Not understood.%n");
                        continue;
                    }
                    if (ids.size() >= minPicks && ids.size() <= maxPicks) {
                        return new Resolution(Choice.PICK, ids);
                    }
                    console.printf("[llm] Pick %d to %d ids.%n", minPicks, maxPicks);
                }
            }
        }
    }
}
