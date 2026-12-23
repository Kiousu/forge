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
 * The "Waiting for ..." prompt of a network game with more than two players, where the player a screen waits
 * for is not always the same one: the screen of "Human", whose teammate is next in turn order and whose
 * opponent Florence comes after the teammate.
 */
public class WaitingPromptShould {

    private IGuiBase previousGuiBase;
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

        final HumanControlledGame g = new HumanControlledGame("Teammate", "Florence");
        human = g.human;
        teammate = g.game.getPlayers().get(1);
        florence = g.game.getPlayers().get(2);

        prompts.clear();
        gui = Mockito.mock(AbstractGuiGame.class,
                Mockito.withSettings().useConstructor().stubOnly().defaultAnswer(Mockito.CALLS_REAL_METHODS));
        Mockito.doAnswer(inv -> prompts.add(inv.getArgument(1))).when(gui).showPromptMessage(any(), anyString(), any());
        Mockito.doAnswer(inv -> prompts.add(inv.getArgument(1))).when(gui).showPromptMessageNoCancel(any(), anyString());
        gui.setGameView(g.game.getView());
        gui.setNetGame();
        // The screen asks its player's controller whether a yield is running; none is
        final IGameController controller = Mockito.mock(IGameController.class, Mockito.RETURNS_DEEP_STUBS);
        gui.setOriginalGameController(human.getView(), controller);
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
        assertThat(prompts.get(prompts.size() - 1)).startsWith("Waiting for Florence...");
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

    private void giveThePriorityFlagTo(final Player holder) {
        for (final Player p : List.of(human, teammate, florence)) {
            p.setHasPriority(p == holder);
        }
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
