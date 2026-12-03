package forge.gamemodes.match;

import com.google.common.eventbus.Subscribe;
import forge.game.GameStage;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.event.Event;
import forge.game.event.HandMulliganed;
import forge.game.event.MulliganCardsBottomed;
import forge.game.mulligan.HoustonMulligan;
import forge.game.mulligan.LondonMulligan;
import forge.game.mulligan.ParisMulligan;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.player.HumanControlledGame;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MulliganEventsShould {

    private HumanControlledGame g;
    private List<Event> seen;

    @BeforeMethod
    public void startAGameThatListensForMulligans() {
        g = new HumanControlledGame();
        g.leaveHandsUnsorted();
        g.game.setAge(GameStage.Mulligan);
        // asked for cards to put on the bottom, the player gives the first ones of the hand
        Mockito.doAnswer(asked -> {
            final CardCollectionView hand = asked.getArgument(0);
            final int count = asked.getArgument(1);
            return new CardCollection(hand.subList(0, count));
        }).when(g.human.getController()).tuckCardsViaMulligan(Mockito.any(), Mockito.anyInt());
        seen = new ArrayList<>();
        g.game.subscribeToEvents(new Object() {
            @Subscribe
            public void on(final HandMulliganed event) {
                seen.add(event);
            }

            @Subscribe
            public void on(final MulliganCardsBottomed event) {
                seen.add(event);
            }
        });
    }

    @Test
    public void reportTheHandAPlayerSendsBack() {
        final Card bear = inHand(g.human, "Bear");
        final Card forest = inHand(g.human, "Forest");

        new ParisMulligan(g.human, false).mulligan();

        assertThat(seen).hasSize(1);
        final HandMulliganed sentBack = (HandMulliganed) seen.get(0);
        assertThat(sentBack.player()).isSameAs(g.human);
        assertThat(sentBack.hand()).containsExactly(bear, forest);
    }

    @Test
    public void reportTheCardsPutOnTheBottomAfterTheNewHandIsDrawn() {
        inHand(g.human, "Bear");
        inHand(g.human, "Forest");
        inHand(g.human, "Wolf");

        new LondonMulligan(g.human, false).mulligan();

        assertThat(seen).hasSize(2);
        assertThat(seen.get(0)).isInstanceOf(HandMulliganed.class);
        final MulliganCardsBottomed bottomed = (MulliganCardsBottomed) seen.get(1);
        assertThat(bottomed.player()).isSameAs(g.human);
        assertThat(bottomed.cards()).hasSize(1);
        final CardCollectionView library = g.human.getCardsIn(ZoneType.Library);
        assertThat(library).hasSize(1);
        assertThat(bottomed.cards().get(0).getName()).isEqualTo(library.get(0).getName());
        assertThat(g.human.getCardsIn(ZoneType.Hand)).extracting(Card::getName)
                .hasSize(2).doesNotContain(library.get(0).getName());
    }

    @Test
    public void stayQuietAboutTheBottomWhenNoCardGoesThere() {
        inHand(g.human, "Bear");
        inHand(g.human, "Forest");

        new LondonMulligan(g.human, true).mulligan(); // the first one is free

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)).isInstanceOf(HandMulliganed.class);
    }

    @Test
    public void reportTheCardsPutOnTheBottomWhenAHoustonHandIsKept() {
        final Card bear = inHand(g.human, "Bear");
        final Card forest = inHand(g.human, "Forest");
        final Card wolf = inHand(g.human, "Wolf");
        inHand(g.human, "Taiga");

        new HoustonMulligan(g.human, false).keep();

        assertThat(seen).hasSize(1);
        final MulliganCardsBottomed bottomed = (MulliganCardsBottomed) seen.get(0);
        assertThat(bottomed.player()).isSameAs(g.human);
        assertThat(bottomed.cards()).containsExactly(bear, forest, wolf);
        assertThat(g.human.getCardsIn(ZoneType.Hand)).extracting(Card::getName).containsExactly("Taiga");
    }

    private Card inHand(final Player owner, final String name) {
        final Card card = g.card(owner, name, "Types:Creature Bear", "PT:2/2");
        owner.getZone(ZoneType.Hand).add(card);
        return card;
    }
}
