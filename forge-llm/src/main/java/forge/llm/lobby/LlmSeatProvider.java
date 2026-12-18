package forge.llm.lobby;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import forge.LobbyPlayer;
import forge.gamemodes.match.LlmPlayerProvider;
import forge.gui.util.SOptionPane;
import forge.llm.agent.DecisionAgent;
import forge.llm.control.GuiFailureResolver;
import forge.llm.control.LlmPlayerConfig;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.run.RunOptions;
import forge.localinstance.properties.ForgeConstants;

/**
 * Puts an LLM seat in Forge's lobby. Registered through {@code META-INF/services}, so the lobby offers the seat
 * whenever this module is on the classpath (the {@code llm forge} launcher).
 *
 * <p>The seat's settings are the command-line options of {@code llm play}, read from {@code llm.properties} in
 * Forge's user directory (keys without the leading dashes), with the tiered agent as the default. The API keys
 * come from the environment, or from {@code anthropic-api-key} and {@code jev-api-key} in that file.
 *
 * <p>If the agent cannot be made (no key, a bad setting), the player is told why and the match does not start: Forge's
 * AI never takes the seat over.
 */
public final class LlmSeatProvider implements LlmPlayerProvider {
    /** The settings file, in Forge's user directory. */
    public static final String SETTINGS_FILE = "llm.properties";

    @Override
    public LobbyPlayer createPlayer(String name, int avatarIndex, int sleeveIndex) {
        try {
            return createPlayer(name, avatarIndex, sleeveIndex, settings(Path.of(ForgeConstants.USER_DIR, SETTINGS_FILE)));
        } catch (RuntimeException | IOException e) {
            System.err.println("[llm] cannot set up the LLM seat for " + name + ": " + e);
            SOptionPane.showErrorDialog("The LLM seat for " + name + " could not start: " + e.getMessage()
                    + "\n\nThe match is not started. Set ANTHROPIC_API_KEY (and JEV_API_KEY), or put the keys in "
                    + Path.of(ForgeConstants.USER_DIR, SETTINGS_FILE) + ".", "LLM seat");
            return null;
        }
    }

    static LobbyPlayerLlm createPlayer(String name, int avatarIndex, int sleeveIndex, RunOptions options) {
        final DecisionAgent agent = options.createAgent();
        final LlmPlayerConfig cfg = options.playerConfig();
        cfg.resolver = new GuiFailureResolver(); // ask in Forge's window when the model cannot decide
        final LobbyPlayerLlm player = new LobbyPlayerLlm(name, agent, cfg);
        player.setAvatarIndex(avatarIndex);
        player.setSleeveIndex(sleeveIndex);
        return player;
    }

    /** The seat's options: the file's settings (if it exists) over the defaults. */
    static RunOptions settings(Path file) throws IOException {
        final Map<String, String> map = new HashMap<>();
        if (Files.isRegularFile(file)) {
            final Properties props = new Properties();
            try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                props.load(in);
            }
            for (String key : props.stringPropertyNames()) {
                map.put(key.trim(), props.getProperty(key).trim());
            }
        }
        return RunOptions.of(map).withDefault("agent", "tiered");
    }
}
