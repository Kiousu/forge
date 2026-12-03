package forge.game.event;

import forge.game.card.Card;
import forge.game.player.Player;

import java.util.List;

/**
 * A player puts cards of the hand on the bottom of the library as part of a mulligan; fired while the cards are
 * still in the hand. Like {@link CardDrawn} this is a plain {@link Event}, not a {@link GameEvent}: it names cards
 * that are hidden from the other players, so it is only heard by listeners inside the game process.
 */
public record MulliganCardsBottomed(Player player, List<Card> cards) implements Event {
}
