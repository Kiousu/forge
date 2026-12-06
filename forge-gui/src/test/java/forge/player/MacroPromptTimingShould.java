package forge.player;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.actions.ConfirmAction;
import forge.game.player.actions.PlayerAction;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;

/**
 * A priority prompt is shown by the thread that draws the interface, some time after the game has put it in front.
 * On the mobile UI a tap, or a step of a macro being played back, answers it from another thread, and can do so while
 * it is still being shown. The prompt used to forget what was chosen whenever it was shown, so an answer given at that
 * moment was wiped, and the game takes "nothing chosen" as a pass: a land play in a macro loop became a pass of
 * priority and the loop left its main phase.
 */
public class MacroPromptTimingShould {
    private HumanControlledGame g;
    private RecordActionsMacroSystem macros;
    private IGuiBase previousGuiBase;

    @BeforeMethod
    public void newGame() {
        previousGuiBase = GuiBase.getInterface();
        GuiBase.setInterface(Mockito.mock(IGuiBase.class)); // its interface thread runs nothing at all
        g = new HumanControlledGame();
        Mockito.doReturn(true).when(g.gui.asGui()).isLibgdxPort();
        g.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, g.human); // a prompt names the phase it is shown in
        macros = (RecordActionsMacroSystem) g.controller.macros();
    }

    @AfterMethod
    public void restoreGuiBase() throws InterruptedException {
        macros.cancelCurrentMacro();
        for (int i = 0; i < 40 && macros.isReplaying(); i++) {
            Thread.sleep(50); // the playback's next step ends it, and tells the interface so: let it, on this one
        }
        GuiBase.setInterface(previousGuiBase);
    }

    // ------------------------------------------------------------------------------------------ the prompt

    @Test
    public void keepThePlayChosenAtAPriorityPromptWhenThePromptIsShownAfterwards() {
        final SpellAbility play = anAbility();
        macros.startRecording(); // as during a playback, the prompt goes straight to its usual text
        final InputPassPriority prompt = new InputPassPriority(g.controller);

        prompt.selectAbility(play);
        prompt.showMessageInitial(); // the interface thread gets to it only now

        assertThat(prompt.getChosenSa()).containsExactly(play);
    }

    @Test
    public void haveNothingChosenAtAPriorityPromptThatIsOnlyShown() {
        macros.startRecording();
        final InputPassPriority prompt = new InputPassPriority(g.controller);

        prompt.showMessageInitial();

        assertThat(prompt.getChosenSa()).isNull(); // which the game reads as a pass
    }

    // ------------------------------------------------------------------------------------------ the log

    // forge.log on the phone is the only record of what a playback did
    @Test
    public void writeItsStepsToTheLogOnThePhone() throws InterruptedException {
        final String log = logOf(() -> replay(new ConfirmAction(null, true)));

        assertThat(log).contains("[MacroReplay] start loops=1");
    }

    @Test
    public void keepQuietOnTheDesktop() throws InterruptedException {
        Mockito.doReturn(false).when(g.gui.asGui()).isLibgdxPort();

        final String log = logOf(() -> replay(new ConfirmAction(null, true)));

        assertThat(log).doesNotContain("[MacroReplay]");
    }

    // a playback that waits takes the same step over and over
    @Test
    public void writeAStepItRepeatsOnlyOnce() throws InterruptedException {
        final String log = logOf(() -> {
            replay(new ConfirmAction(null, true));
            sleep(400); // eight steps, all of them waiting at the same place for something to answer
        });

        assertThat(log.split("\\[MacroReplay\\] loop 1/1 ", -1)).hasSize(2);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private SpellAbility anAbility() {
        final Card host = g.card(g.human, "Sapling", "Types:Creature Plant", "PT:1/1");
        g.human.getZone(ZoneType.Battlefield).add(host);
        final SpellAbility ability = AbilityFactory.getAbility(
                "AB$ Draw | Cost$ 0 | Defined$ You | NumCards$ 1 | SpellDescription$ Draw a card.", host);
        ability.setActivatingPlayer(g.human);
        return ability;
    }

    private static void sleep(final int milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** What is written to the standard output, which the phone keeps in forge.log, while this runs. */
    private String logOf(final Runnable work) throws InterruptedException {
        final PrintStream standardOutput = System.out;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        System.setOut(new PrintStream(written, true, StandardCharsets.UTF_8));
        try {
            work.run();
            Thread.sleep(150); // the playback's first steps
            macros.cancelCurrentMacro();
            for (int i = 0; i < 40 && macros.isReplaying(); i++) {
                Thread.sleep(50);
            }
        } finally {
            System.setOut(standardOutput);
        }
        return written.toString(StandardCharsets.UTF_8);
    }

    /** Record these actions and start playing them back once. */
    private void replay(final PlayerAction... recorded) {
        macros.startRecording();
        for (final PlayerAction action : recorded) {
            macros.addRememberedAction(action);
        }
        macros.finishRecording();
        macros.nextRememberedAction();
    }
}
