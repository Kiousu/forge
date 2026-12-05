package forge.player;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.player.actions.ConfirmAction;
import forge.game.player.actions.PayCostAction;
import forge.game.player.actions.PlayerAction;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputConfirm;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;

/**
 * A macro being played back on the mobile UI, where a yes/no question is a blocking prompt and not an input the
 * playback can press: the recorded answer is given without the prompt being shown.
 */
public class MacroConfirmReplayShould {
    private HumanControlledGame g;
    private RecordActionsMacroSystem macros;
    private IGuiBase previousGuiBase;
    private boolean promptAnswer;
    private int prompts;

    @BeforeMethod
    public void newGame() {
        previousGuiBase = GuiBase.getInterface();
        GuiBase.setInterface(Mockito.mock(IGuiBase.class)); // the playback's own ticks ask it for the interface thread
        g = new HumanControlledGame();
        final IGuiGame gui = g.gui.asGui();
        Mockito.doReturn(true).when(gui).isLibgdxPort();
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any(), anyBoolean(), any());
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any());
        macros = (RecordActionsMacroSystem) g.controller.macros();
        promptAnswer = true;
        prompts = 0;
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    // ------------------------------------------------------------------------------------------ a question

    @Test
    public void answerARecordedYesWithoutAsking() {
        promptAnswer = false;
        replay(new ConfirmAction(null, true));

        assertThat(ask()).isTrue();
        assertThat(prompts).isZero();
    }

    @Test
    public void answerARecordedNoWithoutAsking() {
        replay(new ConfirmAction(null, false));

        assertThat(ask()).isFalse();
        assertThat(prompts).isZero();
    }

    // paying a cost is recorded as its own kind of action, and is asked through the same prompt
    @Test
    public void acceptARecordedCostPaymentWithoutAsking() {
        promptAnswer = false;
        replay(new PayCostAction(null));

        assertThat(ask()).isTrue();
        assertThat(prompts).isZero();
    }

    @Test
    public void askAsUsualWhenNoMacroPlays() {
        assertThat(ask()).isTrue();
        assertThat(prompts).isEqualTo(1);
    }

    @Test
    public void askAsUsualWhileRecording() {
        macros.startRecording();
        macros.addRememberedAction(new ConfirmAction(null, false));

        assertThat(ask()).isTrue();
        assertThat(prompts).isEqualTo(1);
    }

    @Test
    public void askAgainOnceTheRecordedAnswersAreUsed() {
        promptAnswer = false;
        replay(new ConfirmAction(null, true));

        assertThat(ask()).isTrue();
        assertThat(ask()).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ a "may" trigger

    @Test
    public void answerAMayTriggerFromTheRecordingWithoutAsking() {
        promptAnswer = false;
        final WrappedAbility trigger = mayTrigger();
        replay(new ConfirmAction(trigger.getCardView(), true));

        assertThat(g.controller.confirmTrigger(trigger)).isTrue();
        assertThat(prompts).isZero();
    }

    @Test
    public void askAboutAMayTriggerWhenNoMacroPlays() {
        promptAnswer = false;

        assertThat(g.controller.confirmTrigger(mayTrigger())).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private boolean prompt() {
        prompts++;
        return promptAnswer;
    }

    private boolean ask() {
        return InputConfirm.confirm(g.controller, (CardView) null, "Do it?");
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

    private WrappedAbility mayTrigger() {
        final Card host = g.card(g.human, "Fallen One", "Types:Creature Demon", "PT:3/3",
                "T:Mode$ ChangesZone | Origin$ Any | Destination$ Battlefield | ValidCard$ Land.YouCtrl"
                        + " | TriggerZones$ Battlefield | OptionalDecider$ You | Execute$ TrigDraw"
                        + " | TriggerDescription$ Whenever a land you control enters, you may draw a card.",
                "SVar:TrigDraw:DB$ Draw | Defined$ You | NumCards$ 1");
        g.human.getZone(ZoneType.Battlefield).add(host);
        final Trigger trigger = host.getTriggers().iterator().next();
        final SpellAbility sa = trigger.ensureAbility();
        sa.setActivatingPlayer(g.human);
        return new WrappedAbility(trigger, sa, g.human);
    }
}
