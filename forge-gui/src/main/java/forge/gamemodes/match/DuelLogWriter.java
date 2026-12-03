package forge.gamemodes.match;

import com.google.common.eventbus.Subscribe;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameStage;
import forge.game.card.Card;
import forge.game.event.CardDrawn;
import forge.game.event.HandMulliganed;
import forge.game.event.MulliganCardsBottomed;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Observable;
import java.util.Observer;

/**
 * Saves one game's log to a text file while the game is played: every line of the {@link forge.game.GameLog} as it
 * is added, oldest first and written as Copy to Clipboard writes it, plus the cards the followed player mulligans,
 * puts on the bottom, keeps and draws. The other players' draws are noted without the card's name.
 *
 * <p>Each line is flushed as it is written, so a game that freezes or crashes leaves its log up to that point.
 * A file problem ends the logging quietly; it never reaches the game.
 */
public final class DuelLogWriter implements Observer {
    /** Where a game's file goes and what its header says. */
    public record Target(File folder, File fallbackFolder, String deckName) {
        /** The header names the first of the decks that is there; with none, the name is left empty. */
        public static Target forDecks(final File folder, final File fallbackFolder, final Deck... decks) {
            if (decks != null) {
                for (final Deck deck : decks) {
                    if (deck != null && deck.getName() != null) {
                        return new Target(folder, fallbackFolder, deck.getName());
                    }
                }
            }
            return new Target(folder, fallbackFolder, "");
        }
    }

    private static final String EOL = "\r\n"; // as the log copied from the end-of-game screen has it
    private static final String UNSAFE_IN_FILE_NAME = "[\\\\/:*?\"<>|\\p{Cntrl}]";
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss");
    private static final DateTimeFormatter HEADER_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final Game game;
    private final Player named;
    private final File file;
    private Writer out;
    private int written;
    private boolean openingHandWritten;

    private DuelLogWriter(final Game game0, final Player named0, final File file0, final Writer out0) {
        game = game0;
        named = named0;
        file = file0;
        out = out0;
    }

    /**
     * Opens the file, writes the header, and starts following the game.
     *
     * @param named the player whose cards are written by name
     * @return null when neither folder can take a file
     */
    public static DuelLogWriter begin(final Game game, final Player named, final Target target) {
        final LocalDateTime now = LocalDateTime.now();
        final List<String> opponents = new ArrayList<>();
        for (final Player player : game.getPlayers()) {
            if (player != named) {
                opponents.add(player.getName());
            }
        }
        final String opponent = String.join(", ", opponents);
        final String baseName = (now.format(FILE_STAMP) + " vs " + opponent.replaceAll(UNSAFE_IN_FILE_NAME, "_")).trim();

        final File file = createFile(target.folder(), baseName);
        final File usable = file != null ? file : createFile(target.fallbackFolder(), baseName);
        if (usable == null) {
            return null;
        }
        final DuelLogWriter writer;
        try {
            writer = new DuelLogWriter(game, named, usable,
                    new BufferedWriter(new OutputStreamWriter(new FileOutputStream(usable), StandardCharsets.UTF_8)));
        } catch (final IOException | RuntimeException e) {
            return null;
        }

        synchronized (writer) {
            try {
                writer.write("Duel: " + now.format(HEADER_STAMP));
                writer.write("Deck: " + target.deckName());
                writer.write("Opponent: " + opponent);
                final int gamesPerMatch = game.getRules().getGamesPerMatch();
                if (gamesPerMatch > 1) {
                    writer.write("Game: " + (game.getMatch().getOutcomes().size() + 1) + " of " + gamesPerMatch);
                }
                game.getGameLog().addObserver(writer);
                game.subscribeToEvents(writer);
                writer.writeNewLogEntries();
            } catch (final RuntimeException e) {
                // the game must start whether or not its log can be
                writer.close();
                return null;
            }
        }
        return writer;
    }

    /** A new, empty file in the folder, which is created if need be; null when that cannot be done. */
    private static File createFile(final File folder, final String baseName) {
        try {
            folder.mkdirs();
            for (int copy = 1; copy < 1000; copy++) {
                final File file = new File(folder, baseName + (copy == 1 ? "" : " (" + copy + ")") + ".txt");
                if (file.createNewFile()) {
                    return file;
                }
            }
        } catch (final IOException | RuntimeException e) {
            // this folder cannot be used
        }
        return null;
    }

    public File getFile() {
        return file;
    }

    /** Stops following the game and closes the file. Safe to call twice. */
    public synchronized void close() {
        if (out == null) {
            return;
        }
        final Writer closing = out;
        out = null;
        game.getGameLog().deleteObserver(this);
        try {
            closing.close();
        } catch (final IOException e) {
            // nothing more can be done for this file
        }
    }

    @Subscribe
    public synchronized void cardDrawn(final CardDrawn event) {
        try {
            if (event.player() == named) {
                write("Draw: " + named.getName() + " draws " + event.card());
            } else {
                write("Draw: " + event.player().getName() + " draws a card");
            }
        } catch (final RuntimeException e) {
            close();
        }
    }

    @Subscribe
    public synchronized void handMulliganed(final HandMulliganed event) {
        writeCardsOfTheNamedPlayer("Mulliganed hand: ", event.player(), event.hand());
    }

    @Subscribe
    public synchronized void mulliganCardsBottomed(final MulliganCardsBottomed event) {
        writeCardsOfTheNamedPlayer("Put on the bottom: ", event.player(), event.cards());
    }

    /** The other players' cards are hidden from the followed player, so nothing is written for them. */
    private void writeCardsOfTheNamedPlayer(final String label, final Player player, final List<Card> cards) {
        if (player != named) {
            return;
        }
        try {
            write(label + names(cards));
        } catch (final RuntimeException e) {
            close();
        }
    }

    private static String names(final Iterable<Card> cards) {
        final List<String> names = new ArrayList<>();
        for (final Card card : cards) {
            names.add(card.toString());
        }
        return String.join(", ", names);
    }

    /** Called by the game's log each time it changes. */
    @Override
    public synchronized void update(final Observable log, final Object arg) {
        try {
            writeNewLogEntries();
        } catch (final RuntimeException e) {
            close();
        }
    }

    private void writeNewLogEntries() {
        final List<GameLogEntry> entries = game.getGameLog().getAllEntries();
        if (entries.size() < written) {
            // an undo took lines back that are already in the file
            write("Undo: the last " + (written - entries.size()) + " log lines were taken back");
            written = entries.size();
        }
        while (written < entries.size() && out != null) {
            final GameLogEntry entry = entries.get(written++);
            write(entry.toString());
            if (entry.type() == GameLogEntryType.MATCH_RESULTS) {
                close(); // the last line of a game
            }
        }
    }

    private void write(final String line) {
        if (out == null) {
            return;
        }
        try {
            if (!openingHandWritten && game.getAge().ordinal() > GameStage.Mulligan.ordinal()) {
                openingHandWritten = true;
                out.write("Opening hand: " + names(named.getCardsIn(ZoneType.Hand)) + EOL);
            }
            out.write(line + EOL);
            out.flush();
        } catch (final IOException e) {
            close();
        }
    }
}
