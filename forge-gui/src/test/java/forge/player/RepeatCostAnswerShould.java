package forge.player;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;

import java.util.List;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.actions.ConfirmAction;
import forge.game.player.actions.PlayerAction;
import forge.game.player.actions.SelectCardAction;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;

/**
 * Repeat Actions on the mobile UI, where a question about paying a cost ("Pay 1 life?", "Sacrifice it?") is a dialog
 * of its own and not an input the playback can press: the answer given when the loop was played by hand is given
 * again on every repeat, without the dialog being shown.
 */
public class RepeatCostAnswerShould {
    private HumanControlledGame g;
    private RecordActionsMacroSystem macros;
    private IGuiBase previousGuiBase;
    private boolean promptAnswer;
    private int prompts;

    @BeforeMethod
    public void newGame() {
        previousGuiBase = GuiBase.getInterface();
        GuiBase.setInterface(Mockito.mock(IGuiBase.class)); // its interface thread runs nothing at all
        g = new HumanControlledGame();
        final IGuiGame gui = g.gui.asGui();
        Mockito.doReturn(true).when(gui).isLibgdxPort();
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any(), anyBoolean(), any());
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any());
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirmWithCards(any(), any(), any(), anyBoolean(), any());
        // Repeat Actions asks where the loop starts, what to call it and how often to repeat it
        Mockito.doAnswer(invocation -> invocation.getArgument(4)).when(gui)
                .getChoices(any(), anyInt(), anyInt(), any(), any(), any());
        Mockito.doReturn("1").when(gui).showInputDialog(any(), any(), any(), any(), any(), anyBoolean());
        // and asks a human opponent whether the loop may run
        ((PlayerControllerHuman) g.opponent.getController()).setGui(gui);
        g.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, g.human);
        macros = (RecordActionsMacroSystem) g.controller.macros();
        promptAnswer = true;
        prompts = 0;
    }

    @AfterMethod
    public void restoreGuiBase() throws InterruptedException {
        macros.cancelPlayback();
        for (int i = 0; i < 40 && macros.isReplaying(); i++) {
            Thread.sleep(50);
        }
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void payACostAgainWithoutAsking() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        assertThat(prompts).isZero();
    }

    // A refusal ends the activation, so it is no step of a loop. Kept off the list on purpose: a "no" on the list is
    // what the playback presses Cancel with when it meets a mana payment.
    @Test
    public void notMakeARefusedCostAStepOfTheLoop() {
        promptAnswer = false;
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", abilityWithACost("Sapling"))).isFalse();

        macros.onEmptyStackPriority();

        assertThat(macros.hasRememberedActions()).isFalse();
    }

    // The game asks from its own thread as soon as the click is made, and the playback takes the click off its list
    // only once the click has returned: the question can come while the click is still the first thing on the list.
    @Test
    public void payACostAgainWhileTheClickThatRaisedItIsStillFirstOnTheList() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        macros.addRememberedAction(new SelectCardAction(cardNoRepeatCanClick("Boulder").getView(), PlayerAction.Prompt.PRIORITY, null));
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        assertThat(prompts).isZero();
    }

    // Only the click being made at this moment can stand before the answer. Anything more means the game has gone
    // differently from the round played by hand, and the player decides.
    @Test
    public void askAsUsualWhenTheRecordedAnswerIsNotNextOnTheList() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        // two different cards: the same click twice would be taken for a round played twice, and only the second kept
        macros.addRememberedAction(new SelectCardAction(cardNoRepeatCanClick("Boulder").getView(), PlayerAction.Prompt.PRIORITY, null));
        macros.addRememberedAction(new SelectCardAction(cardNoRepeatCanClick("Pebble").getView(), PlayerAction.Prompt.PRIORITY, null));
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // "Use its triggered ability?" and the like are recorded for the same card, and are no answer about a cost
    @Test
    public void askAsUsualWhenTheNextAnswerIsToAnotherQuestionAboutTheSameCard() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        macros.addRememberedAction(new ConfirmAction(ability.getCardView(), true));
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // paused at the player's own priority, a repeat does nothing: what the player then does by hand is theirs to answer
    @Test
    public void askAsUsualWhileTheRepeatIsPaused() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        repeatWhatWasJustDone();
        macros.pauseOrStepPlayback();
        for (int i = 0; i < 60 && !macros.isPaused(); i++) {
            Thread.sleep(50);
        }
        Thread.sleep(300); // its next step, 50 ms on, finds the priority prompt and halts there
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // a cost shown together with the cards it touches is asked through another dialog
    @Test
    public void payACostShownWithItsCardsAgainWithoutAsking() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        final List<Card> paid = List.of(cardNoRepeatCanClick("Boulder"));
        assertThat(g.controller.confirmPaymentWithCards(null, "Sacrifice it?", ability, paid)).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPaymentWithCards(null, "Sacrifice it?", ability, paid)).isTrue();
        assertThat(prompts).isZero();
    }

    @Test
    public void askAgainOnceTheRecordedAnswerIsUsed() throws InterruptedException {
        final SpellAbility ability = abilityWithACost("Sapling");
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isTrue();
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // the next recorded answer belongs to another card: something has gone differently, so the player decides
    @Test
    public void askAsUsualAboutACardTheNextRecordedAnswerIsNotFor() throws InterruptedException {
        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", abilityWithACost("Sapling"))).isTrue();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", abilityWithACost("Thornbush"))).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    @Test
    public void askAsUsualWhenNothingIsRepeated() {
        final SpellAbility ability = abilityWithACost("Sapling");
        g.controller.confirmPayment(null, "Pay 1 life?", ability);
        promptAnswer = false;

        assertThat(g.controller.confirmPayment(null, "Pay 1 life?", ability)).isFalse();
        assertThat(prompts).isEqualTo(2);
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** Has Repeat Actions take what was done since the last empty stack as the loop, and repeat it once. */
    private void repeatWhatWasJustDone() throws InterruptedException {
        macros.onEmptyStackPriority();
        // Repeat Actions only opens at the player's own priority prompt
        g.controller.getInputQueue().setInput(new InputPassPriority(g.controller));
        macros.repeatRememberedActions();
        for (int i = 0; i < 60 && !macros.isReplaying(); i++) {
            Thread.sleep(50); // the opponent is asked on another thread, and the playback starts on its own
        }
        assertThat(macros.isReplaying()).as("the repeat has started").isTrue();
        Thread.sleep(100); // it counts as started a moment before its list is filled
        prompts = 0;
    }

    private SpellAbility abilityWithACost(final String name) {
        final Card host = g.card(g.human, name, "Types:Creature Plant", "PT:1/1");
        g.human.getZone(ZoneType.Battlefield).add(host);
        final SpellAbility ability = AbilityFactory.getAbility(
                "AB$ Pump | Cost$ PayLife<1> | Defined$ Self | NumAtt$ +1 | SpellDescription$ CARDNAME gets +1/+0.", host);
        ability.setActivatingPlayer(g.human);
        return ability;
    }

    /** A card with nothing to play or activate: a repeat that clicks it gets nowhere, so the click stays on its list. */
    private Card cardNoRepeatCanClick(final String name) {
        final Card card = g.card(g.human, name, "Types:Artifact");
        g.human.getZone(ZoneType.Battlefield).add(card);
        return card;
    }

    private boolean prompt() {
        prompts++;
        return promptAnswer;
    }
}
