package forge.gamemodes.net.client;

import forge.gamemodes.net.CompatibleObjectDecoder;
import forge.gamemodes.net.CompatibleObjectEncoder;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.ProtocolMethod;
import forge.gamemodes.net.event.GuiGameEvent;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.player.HumanControlledGame;
import forge.trackable.TrackableCollection;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.serialization.ClassResolvers;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static forge.gamemodes.net.ProtocolMethod.setGameView;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

/**
 * The host's word on whom a screen waits for, from the host's screen object for a remote player to that player's
 * own screen.
 */
public class WaitingNoticeShould {

    private IGuiBase previousGuiBase;
    private HumanControlledGame game;
    private int florence;

    @BeforeMethod
    public void mockGuiBase() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class);
        // Runs the GUI's half of each message at once, so the test sees it before the next message
        Mockito.doAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; }).when(guiBase).invokeInEdtLater(any());
        GuiBase.setInterface(guiBase);
        game = new HumanControlledGame("Teammate", "Florence");
        florence = game.game.getPlayers().get(2).getId();
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    // Fails if the host keeps the notice to itself, or if the client cannot find what to call for it
    @Test
    public void carryThePriorityHolderToTheClientsScreen() throws Exception {
        final IGuiGame clientScreen = afterTheHost(host -> host.setPriorityHolder(florence));

        verify(clientScreen).setPriorityHolder(florence);
    }

    // Fails if the host keeps the notice to itself, or if the client cannot find what to call for it
    @Test
    public void carryTheDecidingSeatToTheClientsScreen() throws Exception {
        final IGuiGame clientScreen = afterTheHost(host -> host.setDecidingPlayer(florence));

        verify(clientScreen).setDecidingPlayer(florence);
    }

    // Fails if a client that lost its connection while someone was deciding comes back to a prompt that names the
    // wrong player: its new view of the game starts without either name
    @Test
    public void tellAClientThatComesBackWhomItWaitsFor() {
        final List<GuiGameEvent> sent = new ArrayList<>();
        final ProtocolGuiGame host = recordingHost(sent);
        host.setGameView(game.game.getView());
        host.openView(new TrackableCollection<>(game.game.getView().getPlayers().get(0)));
        host.setPriorityHolder(game.game.getPlayers().get(1).getId());
        host.setDecidingPlayer(florence);
        sent.clear();

        // As FServerManager.resumeAndResync does for a client that reconnects
        host.resetSync();
        host.openView(new TrackableCollection<>(game.game.getView().getPlayers().get(0)));

        assertThat(sent.stream().map(GuiGameEvent::getMethod).toList())
                .containsSubsequence(ProtocolMethod.setGameView, ProtocolMethod.openView, ProtocolMethod.setPriorityHolder, ProtocolMethod.setDecidingPlayer);
        assertThat(sent.get(sent.size() - 2).getObjects()).containsExactly(game.game.getPlayers().get(1).getId());
        assertThat(sent.get(sent.size() - 1).getObjects()).containsExactly(florence);
    }

    // Fails if the names of one game are sent again at the start of the next, where the ids mean other players
    @Test
    public void notRepeatTheNamesOfTheGameBefore() {
        final List<GuiGameEvent> sent = new ArrayList<>();
        final ProtocolGuiGame host = recordingHost(sent);
        host.setGameView(game.game.getView());
        host.openView(new TrackableCollection<>(game.game.getView().getPlayers().get(0)));
        host.setPriorityHolder(game.game.getPlayers().get(1).getId());
        host.setDecidingPlayer(florence);
        sent.clear();

        final HumanControlledGame next = new HumanControlledGame("Teammate", "Florence");
        assertThat(next.game.getView().getId()).as("a game of its own").isNotEqualTo(game.game.getView().getId());
        host.setGameView(next.game.getView());
        host.openView(new TrackableCollection<>(next.game.getView().getPlayers().get(0)));

        assertThat(sent.stream().map(GuiGameEvent::getMethod).toList())
                .doesNotContain(ProtocolMethod.setPriorityHolder, ProtocolMethod.setDecidingPlayer);
    }

    private static ProtocolGuiGame recordingHost(final List<GuiGameEvent> sent) {
        return new ProtocolGuiGame(new IRemote() {
            @Override
            public void send(final NetEvent event) {
                sent.add((GuiGameEvent) event);
            }

            @Override
            public Object sendAndWait(final IdentifiableNetEvent event) {
                throw new AssertionError("no prompt expected: " + event);
            }
        });
    }

    /** The client's screen, after the one message the host's screen object sent for {@code notice} has reached it. */
    private IGuiGame afterTheHost(final Consumer<ProtocolGuiGame> notice) throws Exception {
        final List<GuiGameEvent> sent = new ArrayList<>();
        final ProtocolGuiGame host = new ProtocolGuiGame(new IRemote() {
            @Override
            public void send(final NetEvent event) {
                sent.add((GuiGameEvent) event);
            }

            @Override
            public Object sendAndWait(final IdentifiableNetEvent event) {
                throw new AssertionError("no prompt expected: " + event);
            }
        });

        notice.accept(host);

        assertThat(sent).hasSize(1);
        final IGuiGame clientScreen = Mockito.mock(IGuiGame.class);
        // Handlers are added after the channel is active, so the handler's login on channelActive does not run
        final EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(
                new CompatibleObjectEncoder(null),
                new CompatibleObjectDecoder(9766 * 1024, ClassResolvers.cacheDisabled(null)),
                new GameClientHandler(new FGameClient("Alice", clientScreen, "localhost", 0)));
        final CompatibleObjectEncoder wire = new CompatibleObjectEncoder(null);
        wire.setTracker(game.game.getTracker());
        try {
            channel.writeInbound(wire.encodeToBuf(new GuiGameEvent(setGameView, game.game.getView(), 0L), ByteBufAllocator.DEFAULT));
            channel.writeInbound(wire.encodeToBuf(sent.get(0), ByteBufAllocator.DEFAULT));
            channel.checkException();
        } finally {
            channel.finishAndReleaseAll();
        }
        return clientScreen;
    }
}
