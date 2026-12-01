package forge.gamemodes.match;

import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.player.HumanControlledGame;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

public class AwaitNextInputShould {

    private static final int PASSES = 20000;

    private IGuiBase previousGuiBase;

    @BeforeMethod
    public void mockGuiBase() {
        // A waiting timer that comes due hands its work to the GUI thread, which this test does not have
        previousGuiBase = GuiBase.getInterface();
        GuiBase.setInterface(Mockito.mock(IGuiBase.class));
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    // The game thread starts the "Waiting for opponent..." timer each time priority is passed for the
    // player, while the GUI thread cancels it each time it shows a prompt
    @Test
    public void startTheWaitingTimerWhileAnotherThreadCancelsIt() throws InterruptedException {
        AbstractGuiGame gui = gui();
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        AtomicBoolean passing = new AtomicBoolean(true);
        CountDownLatch start = new CountDownLatch(1);

        Thread gameThread = new Thread(() -> {
            await(start);
            try {
                for (int i = 0; i < PASSES; i++) {
                    gui.awaitNextInput();
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                passing.set(false);
            }
        }, "Game-test");
        Thread guiThread = new Thread(() -> {
            await(start);
            try {
                while (passing.get()) {
                    gui.cancelAwaitNextInput();
                }
            } catch (Throwable t) {
                failures.add(t);
            }
        }, "Gui-test");

        gameThread.start();
        guiThread.start();
        start.countDown();
        gameThread.join();
        guiThread.join();
        gui.afterGameEnd();

        assertThat(failures).isEmpty();
    }

    private static AbstractGuiGame gui() {
        // stubOnly: the calls are not recorded, there are tens of thousands of them
        AbstractGuiGame gui = Mockito.mock(AbstractGuiGame.class,
                Mockito.withSettings().useConstructor().stubOnly().defaultAnswer(Mockito.CALLS_REAL_METHODS));
        gui.setGameView(new HumanControlledGame().game.getView());
        return gui;
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
