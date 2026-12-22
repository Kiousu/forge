package forge.player;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.actions.PlayerAction;
import forge.game.player.actions.SelectCardAction;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.player.AutoYieldStore.TriggerDecision;

/**
 * Repeat Actions and a "may" trigger the player has set to Always Yes or Always No. Played by hand, such a trigger is
 * answered without a question, and nothing is remembered for it. A repeat answers it the same way: with the answer the
 * loop holds for that trigger if there is one, and otherwise with the setting.
 */
public class RepeatTriggerAnswerShould {
    private HumanControlledGame g;
    private RecordActionsMacroSystem macros;
    private IGuiBase previousGuiBase;
    private boolean promptAnswer;
    private int prompts;

    @BeforeMethod
    public void newGame() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class); // its interface thread runs nothing at all
        Mockito.when(guiBase.getAssetsDir()).thenReturn(""); // the profile folders are resolved against it
        GuiBase.setInterface(guiBase);
        g = new HumanControlledGame();
        final IGuiGame gui = g.gui.asGui();
        Mockito.doReturn(true).when(gui).isLibgdxPort();
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any(), anyBoolean(), any());
        Mockito.doAnswer(invocation -> prompt()).when(gui).confirm(any(), any());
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
        Thread.sleep(200); // the playback thread ends the repeat a moment later, and asks for the interface as it does
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void answerAsAlwaysYesSaysWithoutAsking() throws InterruptedException {
        final WrappedAbility trigger = mayTrigger("");
        always(trigger, TriggerDecision.ACCEPT);
        assertThat(g.controller.confirmTrigger(trigger)).isTrue();
        assertThat(prompts).as("questions while playing by hand").isZero();
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmTrigger(trigger)).isTrue();
        assertThat(prompts).as("questions during the repeat").isZero();
    }

    @Test
    public void answerAsAlwaysNoSaysWithoutAsking() throws InterruptedException {
        final WrappedAbility trigger = mayTrigger("");
        always(trigger, TriggerDecision.DECLINE);
        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        repeatWhatWasJustDone();

        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        assertThat(prompts).as("questions during the repeat").isZero();
    }

    // Nothing new becomes a step of a loop: an answer on the list that no question takes would stop the repeat, and a
    // trigger does not have to come round again ("only once each turn").
    @Test
    public void rememberNothingForAnAnswerGivenWithoutAsking() {
        final WrappedAbility trigger = mayTrigger("");
        always(trigger, TriggerDecision.ACCEPT);
        assertThat(g.controller.confirmTrigger(trigger)).isTrue();

        macros.onEmptyStackPriority();

        assertThat(macros.hasRememberedActions()).isFalse();
    }

    // answered by hand first and set to Always Yes afterwards: the loop is repeated as it was played
    @Test
    public void giveTheAnswerTheLoopHoldsBeforeTheSetting() throws InterruptedException {
        final WrappedAbility trigger = mayTrigger("");
        promptAnswer = false;
        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        always(trigger, TriggerDecision.ACCEPT);
        repeatWhatWasJustDone();

        assertThat(g.controller.confirmTrigger(trigger)).as("the answer given by hand").isFalse();
        assertThat(g.controller.confirmTrigger(trigger)).as("the setting, once that answer is used").isTrue();
        assertThat(prompts).as("questions during the repeat").isZero();
    }

    // A trigger with a cost is never asked about: by hand, Always No refuses it outright. So it does in a repeat.
    @Test
    public void refuseATriggerWithACostThatIsSetToAlwaysNo() throws InterruptedException {
        final WrappedAbility trigger = mayTrigger(" | Cost$ PayLife<1>");
        always(trigger, TriggerDecision.DECLINE);
        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        repeatWhatWasJustDone();

        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        assertThat(prompts).as("questions during the repeat").isZero();
    }

    // no setting, no answer in the loop: the player decides, as before
    @Test
    public void askAsUsualAboutATriggerWithNoSetting() throws InterruptedException {
        final WrappedAbility trigger = mayTrigger("");
        repeatWhatWasJustDone();
        promptAnswer = false;

        assertThat(g.controller.confirmTrigger(trigger)).isFalse();
        assertThat(prompts).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ helpers

    /**
     * Has Repeat Actions take what was done since the last empty stack as the loop, and repeat it once. A click the
     * repeat can do nothing with closes the loop, so that there is a loop to repeat whatever was remembered before it.
     */
    private void repeatWhatWasJustDone() throws InterruptedException {
        final Card boulder = g.card(g.human, "Boulder", "Types:Artifact");
        g.human.getZone(ZoneType.Battlefield).add(boulder);
        macros.addRememberedAction(new SelectCardAction(boulder.getView(), PlayerAction.Prompt.PRIORITY, null));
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

    /**
     * Sets the trigger to Always Yes or Always No in each scope that is kept in memory. Not in the one kept on disk
     * ("Each Install"), which a test leaves alone; with that scope chosen in the settings these tests cannot pass.
     */
    private void always(final WrappedAbility trigger, final TriggerDecision decision) {
        final AutoYieldStore store = ((LobbyPlayerHuman) g.human.getLobbyPlayer()).getYieldStore();
        final String key = trigger.yieldKey();
        store.setTriggerDecision(AutoYieldStore.Tier.GAME, key, decision);
        store.setTriggerDecision(AutoYieldStore.Tier.MATCH, AutoYieldStore.abilitySuffix(key), decision);
        store.setTriggerDecision(AutoYieldStore.Tier.SESSION, AutoYieldStore.abilitySuffix(key), decision);
    }

    private WrappedAbility mayTrigger(final String cost) {
        final Card host = g.card(g.human, "Grazer", "Types:Creature Antelope", "PT:2/2",
                "T:Mode$ ChangesZone | Origin$ Any | Destination$ Battlefield | ValidCard$ Land.YouCtrl"
                        + " | TriggerZones$ Battlefield | OptionalDecider$ You | Execute$ TrigGainLife"
                        + " | TriggerDescription$ Whenever a land you control enters, you may gain 2 life.",
                "SVar:TrigGainLife:DB$ GainLife | Defined$ You | LifeAmount$ 2" + cost);
        g.human.getZone(ZoneType.Battlefield).add(host);
        final Trigger trigger = host.getTriggers().iterator().next();
        final SpellAbility sa = trigger.ensureAbility();
        sa.setActivatingPlayer(g.human);
        return new WrappedAbility(trigger, sa, g.human);
    }

    private boolean prompt() {
        prompts++;
        return promptAnswer;
    }
}
