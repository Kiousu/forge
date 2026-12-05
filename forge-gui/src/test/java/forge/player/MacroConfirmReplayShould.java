package forge.player;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.ability.AbilityFactory;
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

    // ------------------------------------------------------------------------------------------ a cost

    // "Sacrifice this?", "Pay 1 life?": asked each time the ability is used, so a loop meets it every turn
    @Test
    public void rememberTheAnswerToACostQuestionAndGiveItOnReplay() {
        final SpellAbility ability = abilityWithACost();
        macros.startRecording();
        assertThat(g.controller.confirmPayment(null, "Sacrifice it?", ability)).isTrue();
        macros.finishRecording();
        promptAnswer = false;
        macros.nextRememberedAction();

        assertThat(g.controller.confirmPayment(null, "Sacrifice it?", ability)).isTrue();
        assertThat(prompts).isEqualTo(1);
    }

    @Test
    public void rememberARefusedCostToo() {
        final SpellAbility ability = abilityWithACost();
        promptAnswer = false;
        macros.startRecording();
        assertThat(g.controller.confirmPayment(null, "Sacrifice it?", ability)).isFalse();
        macros.finishRecording();
        promptAnswer = true;
        macros.nextRememberedAction();

        assertThat(g.controller.confirmPayment(null, "Sacrifice it?", ability)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ the playback itself

    // This interface refuses a dialog opened from the thread that draws it, and a played-back tap or a playback that
    // gives up can open one. The interface thread of this test runs nothing at all, so a playback that gets to its end
    // has taken its steps somewhere else.
    @Test
    public void takeItsStepsOffTheInterfaceThread() throws InterruptedException {
        replay(new ConfirmAction(null, true));
        ask(); // the one recorded action is used up: the next step finds nothing left and ends the playback

        for (int i = 0; i < 60 && macros.isReplaying(); i++) {
            Thread.sleep(50);
        }
        assertThat(macros.isReplaying()).isFalse();
    }

    // asked for from the menu or a button, on some other thread than the one playing back
    @Test
    public void endWhenAskedToStop() throws InterruptedException {
        replay(new ConfirmAction(null, true));

        macros.cancelCurrentMacro();

        for (int i = 0; i < 40 && macros.isReplaying(); i++) {
            Thread.sleep(50);
        }
        assertThat(macros.isReplaying()).isFalse();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private SpellAbility abilityWithACost() {
        final Card host = g.card(g.human, "Sapling", "Types:Creature Plant", "PT:1/1");
        g.human.getZone(ZoneType.Battlefield).add(host);
        final SpellAbility ability = AbilityFactory.getAbility(
                "AB$ Draw | Cost$ Sac<1/CARDNAME> | Defined$ You | NumCards$ 1 | SpellDescription$ Draw a card.", host);
        ability.setActivatingPlayer(g.human);
        return ability;
    }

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
