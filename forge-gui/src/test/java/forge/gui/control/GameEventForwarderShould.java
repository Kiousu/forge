package forge.gui.control;

import forge.game.event.GameEventPlayerPriority;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.gui.interfaces.IGuiGame;
import forge.player.HumanControlledGame;
import org.mockito.Mockito;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

public class GameEventForwarderShould {

    // A pass on its own sends no batch, so no player state: without this notice the screen at the other end keeps
    // believing that whoever held priority at the last batch still holds it
    @Test
    public void tellTheScreenWhoHoldsPriorityWhenAPassSendsNoBatch() {
        final HumanControlledGame g = new HumanControlledGame("Teammate", "Florence");
        final Player florence = g.game.getPlayers().get(2);
        final IGuiGame screen = Mockito.mock(IGuiGame.class);
        final GameEventForwarder forwarder = new GameEventForwarder(screen);

        forwarder.receiveGameEvent(new GameEventPlayerPriority(g.human.getView(), PhaseType.MAIN1, florence.getView()));

        verify(screen).setPriorityHolder(florence.getId());
        verify(screen, never()).handleGameEvents(any());
    }
}
