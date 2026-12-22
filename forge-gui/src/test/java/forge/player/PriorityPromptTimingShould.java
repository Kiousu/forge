package forge.player;

import static org.assertj.core.api.Assertions.assertThat;

import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;

/**
 * A priority prompt is shown by the thread that draws the interface, some time after the game has put it in front.
 * On the mobile UI a tap, or a step of a loop being repeated, answers it from another thread, and can do so while
 * it is still being shown. The prompt used to forget what was chosen whenever it was shown, so an answer given at that
 * moment was wiped, and the game takes "nothing chosen" as a pass: a land play in a repeated loop became a pass of
 * priority and the loop left its main phase.
 */
public class PriorityPromptTimingShould {
    private HumanControlledGame g;
    private IGuiBase previousGuiBase;

    @BeforeMethod
    public void newGame() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class); // its interface thread runs nothing at all
        Mockito.when(guiBase.getAssetsDir()).thenReturn(""); // the profile folders are resolved against it
        GuiBase.setInterface(guiBase);
        g = new HumanControlledGame();
        Mockito.doReturn(true).when(g.gui.asGui()).isLibgdxPort();
        g.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, g.human); // a prompt names the phase it is shown in
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void keepThePlayChosenAtAPriorityPromptWhenThePromptIsShownAfterwards() {
        final SpellAbility play = anAbility();
        final InputPassPriority prompt = new InputPassPriority(g.controller);

        prompt.selectAbility(play);
        prompt.showMessageInitial(); // the interface thread gets to it only now

        assertThat(prompt.getChosenSa()).containsExactly(play);
    }

    @Test
    public void haveNothingChosenAtAPriorityPromptThatIsOnlyShown() {
        final InputPassPriority prompt = new InputPassPriority(g.controller);

        prompt.showMessageInitial();

        assertThat(prompt.getChosenSa()).isNull(); // which the game reads as a pass
    }

    private SpellAbility anAbility() {
        final Card host = g.card(g.human, "Sapling", "Types:Creature Plant", "PT:1/1");
        g.human.getZone(ZoneType.Battlefield).add(host);
        final SpellAbility ability = AbilityFactory.getAbility(
                "AB$ Draw | Cost$ 0 | Defined$ You | NumCards$ 1 | SpellDescription$ Draw a card.", host);
        ability.setActivatingPlayer(g.human);
        return ability;
    }
}
