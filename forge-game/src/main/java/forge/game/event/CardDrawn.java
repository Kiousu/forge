package forge.game.event;

import forge.game.card.Card;
import forge.game.player.Player;

/**
 * A player drew a card after the game had started. This is a plain {@link Event}, not a {@link GameEvent}: it names
 * a card that is hidden from the other players, so it is not passed on to GUIs or network clients and is only
 * heard by listeners inside the game process, such as a log writer.
 */
public record CardDrawn(Player player, Card card) implements Event {
}
