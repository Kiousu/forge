package forge.net;

import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.server.ServerGameLobby;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** Which seat of a lobby is the player's own: the name typed there is the name Forge remembers for the player. */
public class LobbyOwnSeatTest {

    @BeforeClass
    public void initialise() {
        TestUtils.ensureFModelInitialized();
    }

    // Fails if a player who joined someone else's game is only remembered when they happen to sit in the first seat
    @Test
    public void theSeatAJoiningPlayerHoldsIsTheirOwn() {
        final ClientGameLobby lobby = new ClientGameLobby();
        lobby.setLocalPlayer(1);
        Assert.assertTrue(lobby.isOwnSeat(1), "the seat the player holds");
        Assert.assertFalse(lobby.isOwnSeat(0), "the host's seat");
    }

    // Fails if a host's name is taken from a seat the host only fills in for somebody else, such as an AI's
    @Test
    public void onlyTheFirstSeatIsTheHostsOwn() {
        final ServerGameLobby lobby = new ServerGameLobby();
        Assert.assertTrue(lobby.isOwnSeat(0), "the host's seat");
        Assert.assertFalse(lobby.isOwnSeat(1), "another seat of the host's lobby");
    }
}
