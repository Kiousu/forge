package forge.gamemodes.match;

import forge.game.player.Player;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.interfaces.IGameController;
import forge.player.HumanControlledGame;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The "Waiting for ..." prompt of a game with more than two players, where the player a screen waits for is not
 * always the same one: the screen of "Human", whose teammate is next in turn order and whose opponent Florence
 * comes after the teammate. A network game unless a test says otherwise.
 */
public class WaitingPromptShould {

    private IGuiBase previousGuiBase;
    private HumanControlledGame game;
    private AbstractGuiGame gui;
    private final List<String> prompts = new CopyOnWriteArrayList<>();
    private Player human;
    private Player teammate;
    private Player florence;

    @BeforeMethod
    public void openTheScreen() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class);
        // The timers hand their work to the GUI thread, which this test does not have
        Mockito.doAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; }).when(guiBase).invokeInEdtLater(any());
        GuiBase.setInterface(guiBase);

        game = new HumanControlledGame("Teammate", "Florence");
        human = game.human;
        teammate = game.game.getPlayers().get(1);
        florence = game.game.getPlayers().get(2);

        prompts.clear();
        gui = screen(true);
    }

    private AbstractGuiGame screen(final boolean ofANetworkGame) {
        final AbstractGuiGame screen = Mockito.mock(AbstractGuiGame.class,
                Mockito.withSettings().useConstructor().stubOnly().defaultAnswer(Mockito.CALLS_REAL_METHODS));
        // Showing a prompt ends a wait for one, as the screens of the desktop and the phone do
        Mockito.doAnswer(inv -> {
            screen.cancelAwaitNextInput();
            return prompts.add(inv.getArgument(1));
        }).when(screen).showPromptMessage(any(), anyString(), any());
        Mockito.doAnswer(inv -> prompts.add(inv.getArgument(1))).when(screen).showPromptMessageNoCancel(any(), anyString());
        screen.setGameView(game.game.getView());
        if (ofANetworkGame) {
            screen.setNetGame();
        }
        // The screen asks its player's controller whether a yield is running; none is
        final IGameController controller = Mockito.mock(IGameController.class, Mockito.RETURNS_DEEP_STUBS);
        screen.setOriginalGameController(human.getView(), controller);
        return screen;
    }

    @AfterMethod
    public void closeTheScreen() {
        gui.afterGameEnd();
        GuiBase.setInterface(previousGuiBase);
    }

    // Fails if a client reads the holder from its own copy of the players, which a pass on its own does not update
    @Test
    public void nameThePlayerTheHostSaysHoldsPriority() {
        giveThePriorityFlagTo(teammate);
        gui.setPriorityHolder(florence.getId());

        gui.awaitNextInput();

        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Florence...");
    }

    // Fails if the name is chosen once and then repeated while priority moves on
    @Test
    public void followPriorityToTheNextPlayer() {
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Teammate...");

        giveThePriorityFlagTo(florence);

        assertThat(firstPrompt(p -> !p.contains("Teammate"))).startsWith("Waiting for Florence...");
        assertThat(lastPrompt()).startsWith("Waiting for Florence...");
    }

    // Fails if the clock keeps the time the first player took and shows it beside the next player's name
    @Test
    public void countFromWhenTheNameChanged() {
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> p.contains("("))).isEqualTo("Waiting for Teammate... (2s)");

        giveThePriorityFlagTo(florence);

        assertThat(firstPrompt(p -> p.contains("Florence"))).isEqualTo("Waiting for Florence...");
        assertThat(firstPrompt(p -> p.contains("Florence") && p.contains("("))).isEqualTo("Waiting for Florence... (2s)");
    }

    // Fails if a moment in which this screen's own player nominally holds priority swaps the name for a guess
    @Test
    public void keepTheNameWhileItsOwnPlayerHoldsPriority() {
        giveThePriorityFlagTo(florence);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Florence...");

        giveThePriorityFlagTo(human);

        assertThat(firstPrompt(p -> p.contains("(3s)"))).isEqualTo("Waiting for Florence... (3s)");
        assertThat(prompts).allMatch(p -> p.startsWith("Waiting for Florence..."));
    }

    // Fails if a seat that is asked something while another player holds priority is not named, or only at the
    // clock's next tick
    @Test
    public void nameTheSeatThatSaysItIsDeciding() {
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Teammate...");

        gui.setDecidingPlayer(florence.getId());

        assertThat(lastPrompt()).isEqualTo("Waiting for Florence...");
    }

    // Fails if the seat stays named after it has answered
    @Test
    public void goBackToThePriorityHolderWhenTheSeatHasDecided() {
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        firstPrompt(p -> true);
        gui.setDecidingPlayer(florence.getId());
        assertThat(lastPrompt()).isEqualTo("Waiting for Florence...");
        prompts.clear();

        gui.setDecidingPlayer(-1);

        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Teammate...");
    }

    // Fails if a seat's clock starts again when the seat, already named as the holder, is asked for its decision
    @Test
    public void keepTheClockWhenTheHolderStartsDeciding() {
        giveThePriorityFlagTo(florence);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> p.contains("("))).isEqualTo("Waiting for Florence... (2s)");

        gui.setDecidingPlayer(florence.getId());

        assertThat(firstPrompt(p -> p.contains("(3s)"))).isEqualTo("Waiting for Florence... (3s)");
        assertThat(prompts.stream().filter("Waiting for Florence..."::equals)).hasSize(1);
    }

    // Fails if a seat's notice puts a waiting prompt over the prompt that asks this screen's own player something
    @Test
    public void leaveAPromptOfItsOwnPlayerAlone() throws InterruptedException {
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        firstPrompt(p -> true);
        gui.cancelAwaitNextInput(); // what showing the player's own prompt does
        prompts.clear();

        gui.setDecidingPlayer(florence.getId());
        Thread.sleep(1200); // past the clock's next tick, had it kept running

        assertThat(prompts).isEmpty();
    }

    // Fails if the deciding seat is only shown by the clock, which a game without a network does not have
    @Test
    public void nameTheDecidingSeatWithoutANetwork() {
        gui.afterGameEnd();
        gui = screen(false);
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Teammate...");

        gui.setDecidingPlayer(florence.getId());

        assertThat(lastPrompt()).isEqualTo("Waiting for Florence...");
    }

    // Fails if the seat stays named after it has answered in a game without a network, where no clock comes by
    // to put the name right
    @Test
    public void goBackToThePriorityHolderWithoutANetwork() {
        gui.afterGameEnd();
        gui = screen(false);
        giveThePriorityFlagTo(teammate);
        gui.awaitNextInput();
        firstPrompt(p -> true);
        gui.setDecidingPlayer(florence.getId());
        assertThat(lastPrompt()).isEqualTo("Waiting for Florence...");

        gui.setDecidingPlayer(-1);

        assertThat(lastPrompt()).isEqualTo("Waiting for Teammate...");
    }

    // Fails if a seat that was deciding when a game ended is still named in the next game
    @Test
    public void forgetTheDecidingSeatOfTheGameBefore() {
        gui.setDecidingPlayer(florence.getId());
        gui.setGameView(game.game.getView());
        giveThePriorityFlagTo(teammate);

        gui.awaitNextInput();

        assertThat(firstPrompt(p -> true)).isEqualTo("Waiting for Teammate...");
    }

    private void giveThePriorityFlagTo(final Player holder) {
        for (final Player p : List.of(human, teammate, florence)) {
            p.setHasPriority(p == holder);
        }
    }

    private String lastPrompt() {
        return prompts.get(prompts.size() - 1);
    }

    /** The first prompt shown so far that matches, waiting for the screen's timers to show one. */
    private String firstPrompt(final Predicate<String> wanted) {
        final long giveUp = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < giveUp) {
            for (final String prompt : prompts) {
                if (wanted.test(prompt)) {
                    return prompt;
                }
            }
            try {
                Thread.sleep(20);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("No such prompt within 6 s; shown: " + prompts);
    }
}
