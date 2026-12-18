package forge.llm.lobby;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.gamemodes.match.LlmPlayerProvider;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.run.RunOptions;
import forge.llm.tier.TierSettings;
import forge.util.Localizer;

public class LlmSeatProviderTest {

    // PhaseType carries localized display names, so the Localizer must be loaded before the player config is made
    @BeforeClass
    public void loadLocalizer() {
        Localizer.getInstance().initialize("en-US", "../forge-gui/res/languages/");
    }

    @Test
    public void theLobbyFindsTheSeatProvider() {
        assertTrue(LlmPlayerProvider.isAvailable());
        assertTrue(LlmPlayerProvider.find() instanceof LlmSeatProvider);
    }

    @Test
    public void withoutASettingsFileTheSeatIsTheTieredAgent() throws Exception {
        final RunOptions options = LlmSeatProvider.settings(Path.of("no-such-dir", "llm.properties"));
        assertEquals(options.agentKind(), "tiered");
    }

    @Test
    public void theSettingsFileUsesTheCommandLineKeys() throws Exception {
        final Path dir = Files.createTempDirectory("llm-seat");
        final Path file = dir.resolve(LlmSeatProvider.SETTINGS_FILE);
        Files.writeString(file, String.join("\n",
                "# the lobby seat",
                "jev = off",
                "strategist-effort = max",
                "first-tier = attack=reviewer",
                "decision-timeout = 45",
                "anthropic-api-key = sk-test"), StandardCharsets.UTF_8);
        final RunOptions options = LlmSeatProvider.settings(file);
        assertEquals(options.agentKind(), "tiered");
        final TierSettings tiers = options.tierSettings();
        assertFalse(tiers.jevEnabled);
        assertEquals(tiers.strategistEffort, "max");
        assertEquals(options.playerConfig().decisionTimeoutSeconds, 45);
        if (System.getenv("ANTHROPIC_API_KEY") == null) {
            assertEquals(tiers.anthropicApiKey, "sk-test");
        }
    }

    @Test
    public void theSeatIsAnLlmPlayerWithTheChosenLooks() {
        final LobbyPlayerLlm player = LlmSeatProvider.createPlayer("Seat", 3, 5,
                RunOptions.of(java.util.Map.of("agent", "heuristic")));
        assertEquals(player.getName(), "Seat");
        assertEquals(player.getAvatarIndex(), 3);
        assertEquals(player.getSleeveIndex(), 5);
    }
}
