package forge.gamemodes.match;

import forge.deck.Deck;
import forge.game.player.RegisteredPlayer;
import forge.gui.interfaces.IGuiGame;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Only a seat a person plays has a window. A match start that finds a window entry for a computer seat treats it as a
 * person's: on a network host that entry is null, and locally it is the human's own window a second time.
 */
public class LobbySeatWindowShould {

    private Map<RegisteredPlayer, IGuiGame> guis;
    private final RegisteredPlayer seat = new RegisteredPlayer(new Deck("deck"));
    private final IGuiGame window = Mockito.mock(IGuiGame.class);

    @BeforeMethod
    public void startWithNoWindows() {
        guis = new HashMap<>();
    }

    @Test
    public void keepTheWindowOfASeatAPersonPlaysHere() {
        GameLobby.rememberWindow(guis, seat, LobbySlotType.LOCAL, window);
        assertThat(guis).containsEntry(seat, window);
    }

    @Test
    public void keepTheWindowOfASeatAPersonPlaysOverTheNetwork() {
        GameLobby.rememberWindow(guis, seat, LobbySlotType.REMOTE, window);
        assertThat(guis).containsEntry(seat, window);
    }

    @Test
    public void keepNoWindowForTheBuiltInAi() {
        GameLobby.rememberWindow(guis, seat, LobbySlotType.AI, null);
        assertThat(guis).isEmpty();
    }

    @Test
    public void keepNoWindowForAnLlmSeat() {
        GameLobby.rememberWindow(guis, seat, LobbySlotType.LLM, null);
        assertThat(guis).isEmpty();
    }
}
