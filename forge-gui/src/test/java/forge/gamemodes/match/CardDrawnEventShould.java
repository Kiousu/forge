package forge.gamemodes.match;

import com.google.common.eventbus.Subscribe;
import forge.game.GameStage;
import forge.game.card.Card;
import forge.game.event.CardDrawn;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.player.HumanControlledGame;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CardDrawnEventShould {

    private HumanControlledGame g;
    private List<CardDrawn> seen;

    @BeforeMethod
    public void startAGameThatListensForDraws() {
        g = new HumanControlledGame();
        g.leaveHandsUnsorted();
        g.game.setAge(GameStage.Play);
        seen = new ArrayList<>();
        g.game.subscribeToEvents(new Object() {
            @Subscribe
            public void on(final CardDrawn event) {
                seen.add(event);
            }
        });
    }

    @Test
    public void reportTheCardAPlayerDraws() {
        inLibrary(g.human, "Bear");

        g.human.drawCard();

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).player()).isSameAs(g.human);
        assertThat(seen.get(0).card().getName()).isEqualTo("Bear");
    }

    @Test
    public void stayQuietWhenACardReachesTheHandWithoutBeingDrawn() {
        final Card bear = inLibrary(g.human, "Bear");

        g.game.getAction().moveToHand(bear, null);

        assertThat(bear.getZone().is(ZoneType.Hand)).isTrue();
        assertThat(seen).isEmpty();
    }

    @Test
    public void stayQuietBeforeTheGameHasStarted() {
        g.game.setAge(GameStage.Mulligan);
        inLibrary(g.human, "Bear");

        g.human.drawCard();

        assertThat(g.human.getZone(ZoneType.Hand).size()).isEqualTo(1);
        assertThat(seen).isEmpty();
    }

    private Card inLibrary(final Player owner, final String name) {
        final Card card = g.card(owner, name, "Types:Creature Bear", "PT:2/2");
        owner.getZone(ZoneType.Library).add(card);
        return card;
    }
}
