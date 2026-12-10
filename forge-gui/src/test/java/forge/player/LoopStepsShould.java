package forge.player;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.card.MagicColor;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.actions.ActivateAbilityAction;
import forge.game.player.actions.ColorChoiceAction;
import forge.game.player.actions.ConfirmAction;
import forge.game.player.actions.PassPriorityAction;
import forge.game.player.actions.PlayerAction;
import forge.game.player.actions.SelectCardAction;
import forge.game.player.actions.SelectPlayerAction;
import forge.game.player.actions.StackOrderAction;
import forge.game.zone.ZoneType;

/**
 * The list Repeat Actions shows for "Where does the loop start?": one row for each thing the player did at their own
 * priority, with the choices and passes that followed folded into it, instead of one row for every input.
 */
public class LoopStepsShould {
    private HumanControlledGame g;
    private Card carnarium;
    private Card ruins;
    private Card wall;
    private final List<PlayerAction> steps = new ArrayList<>();

    @BeforeMethod
    public void newGame() {
        g = new HumanControlledGame();
        carnarium = land("Rakdos Carnarium");
        ruins = land("Treva's Ruins");
        wall = land("Wall of Blood");
        steps.clear();
    }

    // ------------------------------------------------------------------------------------------ rows

    @Test
    public void showALandPlayAndAllThatFollowedFromItAsOneRow() {
        playCarnariumReturning(ruins);

        assertThat(labels()).containsExactly("Rakdos Carnarium: Play land (Treva's Ruins)");
    }

    @Test
    public void startANewRowAtEachThingDoneAtPriority() {
        tapRuinsForBlue();
        playCarnariumReturning(ruins);
        playRuinsReturning(carnarium);

        assertThat(labels()).containsExactly(
                "Treva's Ruins: T: Add G, W, or U (Blue)",
                "Rakdos Carnarium: Play land (Treva's Ruins)",
                "Treva's Ruins: Play land (Rakdos Carnarium)");
    }

    @Test
    public void sayWhereEachRowBeginsAmongTheInputs() {
        tapRuinsForBlue();            // 2 inputs
        playCarnariumReturning(ruins); // 6 inputs

        assertThat(starts()).containsExactly(0, 2);
    }

    @Test
    public void nameTheTargetOfARow() {
        steps.add(new SelectCardAction(carnarium.getView(), PlayerAction.Prompt.PRIORITY, "Play land"));
        steps.add(new SelectPlayerAction(g.opponent.getView(), PlayerAction.Prompt.TARGET));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));

        assertThat(labels()).containsExactly("Rakdos Carnarium: Play land (Opponent)");
    }

    @Test
    public void mentionARefusalButNotAYes() {
        steps.add(new SelectCardAction(carnarium.getView(), PlayerAction.Prompt.PRIORITY, "Play land"));
        steps.add(new ConfirmAction(wall.getView(), true));
        steps.add(new ConfirmAction(ruins.getView(), false));

        assertThat(labels()).containsExactly("Rakdos Carnarium: Play land (Treva's Ruins: No)");
    }

    @Test
    public void nameAnAbilityActivatedFromItsMenu() {
        steps.add(new ActivateAbilityAction(wall.getView(), "Pay 1 life: Wall of Blood gets +1/+1 until end of turn."));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));

        assertThat(labels()).containsExactly("Wall of Blood: Pay 1 life: Wall of Blood gets...");
    }

    // the phone's list takes " {" for the start of a mana cost and draws such a row wrongly
    @Test
    public void keepCurlyBracesOutOfARow() {
        tapRuinsForBlue();

        assertThat(labels().get(0)).doesNotContain("{").doesNotContain("}");
    }

    // a row is one line on the phone, and its text shrinks to fit
    @Test
    public void nameAtMostThreeOfTheThingsPicked() {
        steps.add(new SelectCardAction(carnarium.getView(), PlayerAction.Prompt.PRIORITY, "Play land"));
        for (final Card picked : List.of(ruins, wall, ruins, wall)) {
            steps.add(new SelectCardAction(picked.getView(), PlayerAction.Prompt.OTHER, null));
        }

        assertThat(labels()).containsExactly("Rakdos Carnarium: Play land (Treva's Ruins, Wall of Blood, Treva's Ruins, ...)");
    }

    // a spell's own text already begins with its name
    @Test
    public void notSayTheNameTwice() {
        steps.add(new SelectCardAction(wall.getView(), PlayerAction.Prompt.PRIORITY, "Wall of Blood - Creature 0 / 2"));

        assertThat(labels()).containsExactly("Wall of Blood - Creature 0 / 2");
    }

    @Test
    public void fallBackToThePlainStepTextWhenAClickRecordedNoAbility() {
        steps.add(new SelectCardAction(wall.getView(), PlayerAction.Prompt.PRIORITY, null));

        assertThat(labels()).containsExactly("step:SelectCardAction");
    }

    // moving on to the next step of the turn is something done at priority too
    @Test
    public void startARowAtAPassOnAnEmptyStack() {
        playCarnariumReturning(ruins);
        steps.add(new PassPriorityAction(true, PhaseType.MAIN1));
        steps.add(new SelectCardAction(wall.getView(), PlayerAction.Prompt.OTHER, null));

        assertThat(labels()).containsExactly(
                "Rakdos Carnarium: Play land (Treva's Ruins)",
                "step:PassPriorityAction (Wall of Blood)");
    }

    @Test
    public void startARowWhereTheGameProposesTheLoop() {
        steps.add(new ConfirmAction(wall.getView(), false));
        steps.add(new ConfirmAction(ruins.getView(), false));

        assertThat(LoopSteps.rows(steps, 1, LoopStepsShould::plain)).extracting(LoopSteps.Row::start).containsExactly(0, 1);
    }

    @Test
    public void haveNoRowsForNoInputs() {
        assertThat(labels()).isEmpty();
    }

    // ------------------------------------------------------------------------------------------ the row to highlight

    // two rounds played by hand: the second one is the loop
    @Test
    public void highlightTheStartOfTheRoundThatWasPlayedTwice() {
        playCarnariumReturning(ruins); // getting set up
        for (int round = 0; round < 2; round++) {
            tapRuinsForBlue();
            playCarnariumReturning(ruins);
            playRuinsReturning(carnarium);
        }

        assertThat(suggestedRow(steps.size() - 6)).isEqualTo(4);
    }

    @Test
    public void highlightTheLastRowOfAOneActionLoopPlayedSeveralTimes() {
        for (int round = 0; round < 4; round++) {
            playCarnariumReturning(carnarium);
        }

        assertThat(suggestedRow(steps.size() - 6)).isEqualTo(3);
    }

    // a round that ends in the same action twice: the whole round repeats, not only its last action
    @Test
    public void preferTheRoundThatCoversMoreOfTheTurn() {
        for (int round = 0; round < 2; round++) {
            tapRuinsForBlue();
            playCarnariumReturning(carnarium);
            playCarnariumReturning(carnarium);
        }

        assertThat(suggestedRow(steps.size() - 6)).isEqualTo(3);
    }

    // one round only: nothing repeats, so the game's own proposal stands
    @Test
    public void highlightTheRowTheGameProposesWhenNothingRepeats() {
        tapRuinsForBlue();
        playCarnariumReturning(ruins);
        playRuinsReturning(carnarium);

        assertThat(suggestedRow(steps.size() - 6)).isEqualTo(2);
        assertThat(suggestedRow(2)).isEqualTo(1);
    }

    // The same thing done twice inside the stretch the game proposes is part of one round, not a round of its own:
    // starting at the second one would drop what came before it.
    @Test
    public void keepTheGamesProposalWhenARepeatedRowLiesInsideIt() {
        steps.add(new SelectCardAction(carnarium.getView(), PlayerAction.Prompt.PRIORITY, "Play land"));
        steps.add(new SelectCardAction(wall.getView(), PlayerAction.Prompt.PRIORITY, "Pay 1 life: +1/+1"));
        steps.add(new SelectCardAction(wall.getView(), PlayerAction.Prompt.PRIORITY, "Pay 1 life: +1/+1"));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));

        assertThat(suggestedRow(0)).isEqualTo(0);
    }

    // steps of the turn passed through one after another are no round
    @Test
    public void notTakePassesAtTheEndOfTheTurnForARound() {
        playCarnariumReturning(ruins);
        steps.add(new PassPriorityAction(true, PhaseType.MAIN1));
        steps.add(new PassPriorityAction(true, PhaseType.COMBAT_BEGIN));
        steps.add(new PassPriorityAction(true, PhaseType.COMBAT_END));

        assertThat(suggestedRow(0)).isEqualTo(0);
    }

    // the mobile list takes " {" in any row for the start of a mana cost, in the list of saved loops as well
    @Test
    public void takeTheCurlyBracesOutOfAnyTextForAList() {
        assertThat(LoopSteps.withoutBraces("Activate Basalt Monolith: {3}: Untap Basalt Monolith."))
                .isEqualTo("Activate Basalt Monolith: 3: Untap Basalt Monolith.");
    }

    // ------------------------------------------------------------------------------------------ helpers

    private void tapRuinsForBlue() {
        steps.add(new SelectCardAction(ruins.getView(), PlayerAction.Prompt.PRIORITY, "{T}: Add {G}, {W}, or {U}."));
        steps.add(new ColorChoiceAction(MagicColor.BLUE));
    }

    private void playCarnariumReturning(final Card returned) {
        play(carnarium, returned);
    }

    private void playRuinsReturning(final Card returned) {
        play(ruins, returned);
    }

    /** A land play as the phone records it: the tap, the trigger order, three passes and the land picked up again. */
    private void play(final Card land, final Card returned) {
        steps.add(new SelectCardAction(land.getView(), PlayerAction.Prompt.PRIORITY, "Play land"));
        steps.add(new StackOrderAction(List.of("Fastbond", "Landfall")));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));
        steps.add(new PassPriorityAction(false, PhaseType.MAIN1));
        steps.add(new SelectCardAction(returned.getView(), PlayerAction.Prompt.OTHER, null));
    }

    private List<String> labels() {
        return LoopSteps.rows(steps, 0, LoopStepsShould::plain).stream().map(LoopSteps.Row::label).toList();
    }

    private List<Integer> starts() {
        return LoopSteps.rows(steps, 0, LoopStepsShould::plain).stream().map(LoopSteps.Row::start).toList();
    }

    private int suggestedRow(final int proposedStart) {
        return LoopSteps.suggestedRow(LoopSteps.rows(steps, proposedStart, LoopStepsShould::plain), proposedStart);
    }

    /** Stands in for the macro system's own wording of a single step. */
    private static String plain(final PlayerAction action) {
        if (action instanceof ConfirmAction confirm) {
            return confirm.getGameEntityView().getName() + ": " + (confirm.isConfirmed() ? "Yes" : "No");
        }
        return "step:" + action.getClass().getSimpleName();
    }

    private Card land(final String name) {
        final Card card = g.card(g.human, name, "Types:Land");
        g.human.getZone(ZoneType.Battlefield).add(card);
        return card;
    }
}
