package forge.gamemodes.match;

import forge.game.player.Player;
import forge.gamemodes.match.input.InputSynchronized;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.player.HumanControlledGame;
import forge.player.PlayerControllerHuman;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Two people at one table, each at a screen of their own: while one is asked something, the other's screen is told,
 * so that its waiting prompt can name them, whoever holds priority.
 */
public class AskedPlayerAnnouncerShould {

    private IGuiBase previousGuiBase;
    private Player nomad;
    private PlayerControllerHuman kioususSeat;
    private PlayerControllerHuman nomadsSeat;
    private IGuiGame kioususScreen;
    private IGuiGame nomadsScreen;

    @BeforeMethod
    public void seatThePeople() {
        previousGuiBase = GuiBase.getInterface();
        // Opening an input hands its prompt to the GUI thread, which this test does not have
        GuiBase.setInterface(Mockito.mock(IGuiBase.class));

        final HumanControlledGame g = new HumanControlledGame("Nomad");
        nomad = g.opponent();
        kioususSeat = (PlayerControllerHuman) g.human.getController();
        nomadsSeat = (PlayerControllerHuman) nomad.getController();
        kioususScreen = Mockito.mock(IGuiGame.class);
        nomadsScreen = Mockito.mock(IGuiGame.class);
        kioususSeat.setGui(kioususScreen);
        nomadsSeat.setGui(nomadsScreen);
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    // Fails if the other screen is not told who is asked, or is still told so when the answer is in
    @Test
    public void nameAPersonToTheOtherScreenWhileAnInputIsOpenForThem() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final InputSynchronized blocks = Mockito.mock(InputSynchronized.class);

        nomadsSeat.getInputQueue().setInput(blocks);
        verify(kioususScreen).setDecidingPlayer(nomad.getId());
        verify(kioususScreen, never()).setDecidingPlayer(-1);

        nomadsSeat.getInputQueue().removeInput(blocks);
        verify(kioususScreen).setDecidingPlayer(-1);
    }

    // Fails if a person's own screen, which shows them the question, is told as well
    @Test
    public void leaveThePersonsOwnScreenAlone() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final InputSynchronized blocks = Mockito.mock(InputSynchronized.class);

        nomadsSeat.getInputQueue().setInput(blocks);
        nomadsSeat.getInputQueue().removeInput(blocks);

        verify(nomadsScreen, never()).setDecidingPlayer(anyInt());
    }

    // Fails if a question opened inside another (a cost to pay while choosing) takes the name away when it closes
    @Test
    public void keepThePersonNamedUntilTheirLastInputCloses() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final InputSynchronized choice = Mockito.mock(InputSynchronized.class);
        final InputSynchronized payment = Mockito.mock(InputSynchronized.class);

        nomadsSeat.getInputQueue().setInput(choice);
        nomadsSeat.getInputQueue().setInput(payment);
        nomadsSeat.getInputQueue().removeInput(payment);
        verify(kioususScreen, times(1)).setDecidingPlayer(nomad.getId());
        verify(kioususScreen, never()).setDecidingPlayer(-1);

        nomadsSeat.getInputQueue().removeInput(choice);
        verify(kioususScreen).setDecidingPlayer(-1);
    }

    // Fails if two people who share one screen (hot seat) have it told about each other: it shows the question itself
    @Test
    public void tellNothingToAScreenThePersonShares() {
        nomadsSeat.setGui(kioususScreen);
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final InputSynchronized blocks = Mockito.mock(InputSynchronized.class);

        nomadsSeat.getInputQueue().setInput(blocks);
        nomadsSeat.getInputQueue().removeInput(blocks);

        verify(kioususScreen, never()).setDecidingPlayer(anyInt());
    }

    // Fails if a question the host's own person answers in a dialog, which opens no input, goes unannounced
    @Test
    public void nameTheHostsPersonWhileTheirOwnScreenAnswersADialog() {
        final List<String> toldWhenAsked = new ArrayList<>();
        Mockito.doAnswer(inv -> {
            toldWhenAsked.add(Mockito.mockingDetails(nomadsScreen).getInvocations().toString());
            return 1;
        }).when(kioususScreen).showOptionDialog(any(), any(), any(), any(), anyInt());
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));

        final int answer = kioususSeat.getGui().showOptionDialog("Which mode?", "Charm", null, List.of("First", "Second"), 0);

        assertThat(answer).as("the person's answer comes back").isEqualTo(1);
        final InOrder order = Mockito.inOrder(nomadsScreen);
        order.verify(nomadsScreen).setDecidingPlayer(kioususSeat.getPlayer().getId());
        order.verify(nomadsScreen).setDecidingPlayer(-1);
        assertThat(toldWhenAsked).hasSize(1);
        assertThat(toldWhenAsked.get(0)).as("told before the dialog opened, not taken back yet")
                .contains("setDecidingPlayer(" + kioususSeat.getPlayer().getId() + ")").doesNotContain("setDecidingPlayer(-1)");
    }

    // Fails if something the host's screen shows its person, and the game waits for them to dismiss, goes unannounced:
    // these return no answer, so they are easy to leave out
    @Test
    public void nameTheHostsPersonWhileTheyReadWhatTheirScreenShowsThem() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final int kiousu = kioususSeat.getPlayer().getId();

        kioususSeat.getGui().reveal("Nomad's hand", List.of("Forest"));
        kioususSeat.getGui().message("Nomad chose Elf.", "Forge");
        kioususSeat.getGui().showErrorDialog("That cannot be paid.", "Forge");

        verify(kioususScreen).reveal("Nomad's hand", List.of("Forest"));
        verify(nomadsScreen, times(3)).setDecidingPlayer(kiousu);
        verify(nomadsScreen, times(3)).setDecidingPlayer(-1);
    }

    // Fails if a screen two people share is told about one of them because a third person, at a screen of their own,
    // made the first one's screen something to watch
    @Test
    public void tellNothingToASharedScreenWhenAThirdPersonHasTheirOwn() {
        final HumanControlledGame g = new HumanControlledGame("Nomad", "Guest");
        final PlayerControllerHuman first = (PlayerControllerHuman) g.human.getController();
        final PlayerControllerHuman second = (PlayerControllerHuman) g.game.getPlayers().get(1).getController();
        final PlayerControllerHuman third = (PlayerControllerHuman) g.game.getPlayers().get(2).getController();
        final IGuiGame shared = Mockito.mock(IGuiGame.class);
        final IGuiGame guestsScreen = Mockito.mock(IGuiGame.class);
        first.setGui(shared);
        second.setGui(shared);
        third.setGui(guestsScreen);
        AskedPlayerAnnouncer.watch(List.of(first, second, third));
        final InputSynchronized blocks = Mockito.mock(InputSynchronized.class);

        second.getInputQueue().setInput(blocks);
        second.getInputQueue().removeInput(blocks);

        verify(shared, never()).setDecidingPlayer(anyInt());
        verify(guestsScreen).setDecidingPlayer(second.getPlayer().getId());
        verify(guestsScreen).setDecidingPlayer(-1);
    }

    // Fails if a dialog the person opened themselves, which the game is not waiting for, names them to the others
    @Test
    public void sayNothingOfADialogThePersonOpenedThemselves() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        Mockito.when(GuiBase.getInterface().isGuiThread()).thenReturn(true);

        kioususSeat.getGui().showConfirmDialog("Concede?", "Forge", "Yes", "No", false);

        verify(kioususScreen).showConfirmDialog("Concede?", "Forge", "Yes", "No", false);
        verify(nomadsScreen, never()).setDecidingPlayer(anyInt());
    }

    // Fails if the seat's view of its own screen stops behaving as that screen: calls lost, or failures swallowed
    // or wrapped
    @Test
    public void passEverythingElseToTheHostsOwnScreen() {
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));
        final IGuiGame seen = kioususSeat.getGui();
        Mockito.doThrow(new IllegalStateException("no such card")).when(kioususScreen).updateDayTime("Night");

        seen.updateButtons(null, "OK", "Cancel", true, false, true);
        verify(kioususScreen).updateButtons(null, "OK", "Cancel", true, false, true);
        assertThatThrownBy(() -> seen.updateDayTime("Night")).isInstanceOf(IllegalStateException.class).hasMessage("no such card");
        assertThat(seen).isEqualTo(kioususSeat.getGui());
        assertThat(new java.util.HashSet<>(List.of(seen))).contains(kioususSeat.getGui());
        verify(nomadsScreen, never()).setDecidingPlayer(anyInt());
    }

    // Fails when the screen interface gains a question that nobody has sorted: a dialog the game waits on must be
    // announced, a plain query must not be
    @Test
    public void knowEveryQuestionAScreenCanBeAsked() {
        final Set<String> queries = Set.of("getGameView", "isLibgdxPort", "isSelecting", "isGamePaused", "getGameSpeed",
                "getDayTime", "isUiSetToSkipPhase", "isNetGame", "canPickStackTargets");
        final Set<String> unsorted = new TreeSet<>();
        for (final Method m : IGuiGame.class.getMethods()) {
            if (m.getReturnType() != void.class && !AskedPlayerAnnouncer.DIALOGS.contains(m.getName()) && !queries.contains(m.getName())) {
                unsorted.add(m.getName());
            }
        }
        assertThat(unsorted).isEmpty();
    }

    // Fails if a question a remote person answers in a dialog, which opens no input on the host, goes unannounced
    @Test
    public void nameARemotePersonWhileTheirScreenAnswersADialog() {
        final List<String> toldWhenAsked = new ArrayList<>();
        final ProtocolGuiGame nomadsRemoteScreen = new ProtocolGuiGame(new IRemote() {
            @Override
            public void send(final NetEvent event) {
            }

            @Override
            public Object sendAndWait(final IdentifiableNetEvent event) {
                toldWhenAsked.add(Mockito.mockingDetails(kioususScreen).getInvocations().toString());
                return 0;
            }
        });
        nomadsSeat.setGui(nomadsRemoteScreen);
        AskedPlayerAnnouncer.watch(List.of(kioususSeat, nomadsSeat));

        nomadsRemoteScreen.showOptionDialog("Which mode?", "Charm", null, List.of("First", "Second"), 0);

        assertThat(toldWhenAsked).as("the remote screen was asked once").hasSize(1);
        final InOrder order = Mockito.inOrder(kioususScreen);
        order.verify(kioususScreen).setDecidingPlayer(nomad.getId());
        order.verify(kioususScreen).setDecidingPlayer(-1);
        assertThat(toldWhenAsked.get(0)).as("told before the question went out, not taken back yet")
                .contains("setDecidingPlayer(" + nomad.getId() + ")").doesNotContain("setDecidingPlayer(-1)");
    }
}
