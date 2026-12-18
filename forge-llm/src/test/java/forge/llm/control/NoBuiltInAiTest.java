package forge.llm.control;

import static org.testng.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.testng.annotations.Test;

import forge.ai.PlayerControllerAi;
import forge.game.player.PlayerController;

/**
 * The owner's rule for an LLM seat: Forge's built-in AI decides nothing. The controller extends the AI's controller
 * only because other parts of Forge expect a non-human seat to be one; these tests fail if any decision could still
 * reach the AI.
 */
public class NoBuiltInAiTest {

    /** Methods that make no decision: plumbing that every controller has. */
    private static final Set<String> NOT_DECISIONS = Set.of("getGame", "getPlayer", "getLobbyPlayer", "getMatch", "isAI",
            "isGuiPlayer", "getFullControl", "isFullControl", "canPlayUnlimitedLands", "getAnteResult", "tempShowCards",
            "endTempShowCards", "getAi", "setupAutoProfile", "toString");

    @Test
    public void everyQuestionTheEngineCanAskIsAnsweredWithoutTheBuiltInAi() {
        final List<String> inherited = new ArrayList<>();
        for (Method m : PlayerController.class.getMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isFinal(m.getModifiers()) || NOT_DECISIONS.contains(m.getName())) {
                continue;
            }
            try {
                final Method impl = PlayerControllerLlm.class.getMethod(m.getName(), m.getParameterTypes());
                final Class<?> owner = impl.getDeclaringClass();
                if (owner == PlayerControllerAi.class || owner == PlayerController.class && !Modifier.isAbstract(m.getModifiers())
                        && overriddenByAi(m)) {
                    inherited.add(m.getName() + " (answered by " + owner.getSimpleName() + ")");
                }
            } catch (NoSuchMethodException e) {
                inherited.add(m.getName() + " (missing)");
            }
        }
        assertTrue(inherited.isEmpty(), "still answered by Forge's AI: " + inherited);
    }

    private static boolean overriddenByAi(Method m) {
        try {
            return PlayerControllerAi.class.getDeclaredMethod(m.getName(), m.getParameterTypes()) != null;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    @Test
    public void theModuleCallsNothingOfTheBuiltInAiButItsControllerClass() throws IOException {
        final List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java/forge/llm"))) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                for (String line : Files.readAllLines(f)) {
                    final String t = line.trim();
                    if (t.startsWith("import forge.ai.") && !t.equals("import forge.ai.PlayerControllerAi;")
                            && !t.equals("import forge.ai.LobbyPlayerAi;")) {
                        offenders.add(f.getFileName() + ": " + t);
                    }
                    if (t.contains("super.") && !f.getFileName().toString().equals("LobbyPlayerLlm.java")) {
                        offenders.add(f.getFileName() + ": " + t);
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "reaches into Forge's AI: " + offenders);
    }
}
