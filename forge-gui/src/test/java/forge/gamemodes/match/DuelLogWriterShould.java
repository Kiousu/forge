package forge.gamemodes.match;

import forge.deck.Deck;
import forge.game.GameLogEntryType;
import forge.game.GameStage;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.event.CardDrawn;
import forge.game.event.HandMulliganed;
import forge.game.event.MulliganCardsBottomed;
import forge.game.mulligan.LondonMulligan;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.DuelLogWriter.Target;
import forge.player.HumanControlledGame;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DuelLogWriterShould {

    private HumanControlledGame g;
    private File tmp;
    private Target t;
    private final List<DuelLogWriter> writers = new ArrayList<>();

    @BeforeMethod
    public void startAGame() throws IOException {
        g = new HumanControlledGame();
        g.leaveHandsUnsorted();
        g.game.getRules().setGamesPerMatch(1);
        tmp = Files.createTempDirectory("duel-log-test").toFile();
        t = new Target(new File(tmp, "logs"), new File(tmp, "fallback"), "Kudzu Lands");
    }

    @AfterMethod
    public void closeAndDeleteTheFiles() {
        // an open file cannot be deleted on Windows
        for (final DuelLogWriter writer : writers) {
            writer.close();
        }
        writers.clear();
        delete(tmp);
    }

    @Test
    public void startTheFileWithDeckAndOpponent() {
        final DuelLogWriter w = begin(t);

        assertThat(w.getFile().getParentFile()).isEqualTo(t.folder());
        assertThat(w.getFile().getName()).matches("\\d{4}-\\d{2}-\\d{2} \\d{6} vs Opponent\\.txt");
        assertThat(lines(w)).hasSize(3);
        assertThat(lines(w).get(0)).matches("Duel: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");
        assertThat(lines(w).subList(1, 3)).containsExactly("Deck: Kudzu Lands", "Opponent: Opponent");
    }

    // read while the writer is still open: the lines must already be in the file
    @Test
    public void writeEachLogLineAsTheGameAddsIt() {
        final DuelLogWriter w = begin(t);

        g.game.getGameLog().add(GameLogEntryType.LAND, "Human played Taiga (37)");
        g.game.getGameLog().add(GameLogEntryType.MANA, "Taiga (37) - {T}: Add {G}.");

        assertThat(lines(w)).endsWith("Land: Human played Taiga (37)", "Mana: Taiga (37) - {T}: Add {G}.");
    }

    @Test
    public void writeLinesThatWereLoggedBeforeItStarted() {
        g.game.getGameLog().add(GameLogEntryType.MULLIGAN, "Human has kept a hand of 7 cards");

        final DuelLogWriter w = begin(t);

        assertThat(lines(w)).endsWith("Mulligan: Human has kept a hand of 7 cards");
    }

    @Test
    public void nameTheCardsOfTheFollowedPlayerOnly() {
        final DuelLogWriter w = begin(t);
        final Card bear = card(g.human, "Bear");
        final Card wolf = card(g.opponent(), "Wolf");

        w.cardDrawn(new CardDrawn(g.human, bear));
        w.cardDrawn(new CardDrawn(g.opponent(), wolf));

        assertThat(lines(w)).endsWith("Draw: Human draws " + bear, "Draw: Opponent draws a card");
        assertThat(text(w)).doesNotContain("Wolf");
    }

    @Test
    public void writeTheDrawsTheGameReports() {
        final DuelLogWriter w = begin(t);
        g.game.setAge(GameStage.Play);
        final Card bear = card(g.human, "Bear");
        g.human.getZone(ZoneType.Library).add(bear);

        g.human.drawCard();

        assertThat(lines(w)).contains("Draw: Human draws " + bear);
    }

    @Test
    public void listTheOpeningHandOnceBeforeTheFirstLineOfPlay() {
        final Card bear = inHand(g.human, "Bear");
        final Card forest = inHand(g.human, "Forest");
        inHand(g.opponent(), "Wolf");
        final DuelLogWriter w = begin(t);

        g.game.getGameLog().add(GameLogEntryType.MULLIGAN, "Human has kept a hand of 2 cards");
        g.game.setAge(GameStage.Play);
        g.game.getGameLog().add(GameLogEntryType.TURN, "Turn 1 (Human)");
        g.game.getGameLog().add(GameLogEntryType.TURN, "Turn 2 (Opponent)");

        assertThat(lines(w)).endsWith("Mulligan: Human has kept a hand of 2 cards",
                "Opening hand: " + bear + ", " + forest, "Turn: Turn 1 (Human)", "Turn: Turn 2 (Opponent)");
        assertThat(text(w)).doesNotContain("Wolf");
    }

    @Test
    public void nameTheHandTheFollowedPlayerSendsBack() {
        final DuelLogWriter w = begin(t);
        final Card bear = card(g.human, "Bear");
        final Card forest = card(g.human, "Forest");

        w.handMulliganed(new HandMulliganed(g.human, List.of(bear, forest)));
        w.handMulliganed(new HandMulliganed(g.opponent(), List.of(card(g.opponent(), "Wolf"))));

        assertThat(lines(w)).endsWith("Opponent: Opponent", "Mulliganed hand: " + bear + ", " + forest);
        assertThat(text(w)).doesNotContain("Wolf");
    }

    @Test
    public void nameTheCardsTheFollowedPlayerPutsOnTheBottom() {
        final DuelLogWriter w = begin(t);
        final Card bear = card(g.human, "Bear");
        final Card forest = card(g.human, "Forest");

        w.mulliganCardsBottomed(new MulliganCardsBottomed(g.human, List.of(bear, forest)));
        w.mulliganCardsBottomed(new MulliganCardsBottomed(g.opponent(), List.of(card(g.opponent(), "Wolf"))));

        assertThat(lines(w)).endsWith("Opponent: Opponent", "Put on the bottom: " + bear + ", " + forest);
        assertThat(text(w)).doesNotContain("Wolf");
    }

    // the lines of a mulligan as the game makes them, in the order they happen
    @Test
    public void writeTheMulligansTheGameReports() {
        g.game.setAge(GameStage.Mulligan);
        final Card bear = inHand(g.human, "Bear");
        final Card forest = inHand(g.human, "Forest");
        Mockito.doAnswer(asked -> new CardCollection(((CardCollectionView) asked.getArgument(0)).subList(0, 1)))
                .when(g.human.getController()).tuckCardsViaMulligan(Mockito.any(), Mockito.anyInt());
        final DuelLogWriter w = begin(t);

        new LondonMulligan(g.human, false).mulligan();

        final List<String> written = lines(w).subList(3, lines(w).size());
        assertThat(written).hasSize(3);
        assertThat(written.get(0)).isEqualTo("Mulliganed hand: " + bear + ", " + forest);
        assertThat(written.get(1)).isEqualTo("Put on the bottom: " + g.human.getCardsIn(ZoneType.Library).get(0));
        assertThat(written.get(2)).isEqualTo("Mulligan: Human has mulliganed down to 1 cards.");
    }

    @Test
    public void sayWhichGameOfALongerMatchItIs() {
        g.game.getRules().setGamesPerMatch(3);

        final DuelLogWriter w = begin(t);

        assertThat(lines(w)).hasSize(4);
        assertThat(lines(w).get(3)).isEqualTo("Game: 1 of 3");
    }

    @Test
    public void leaveTheGameNumberOutOfASingleGameMatch() {
        g.game.getRules().setGamesPerMatch(1);

        final DuelLogWriter w = begin(t);

        assertThat(lines(w)).noneMatch(line -> line.startsWith("Game:"));
    }

    @Test
    public void stopAfterTheMatchResultLine() {
        final DuelLogWriter w = begin(t);

        g.game.getGameLog().add(GameLogEntryType.MATCH_RESULTS, "Human: 1 Opponent: 0");
        g.game.getGameLog().add(GameLogEntryType.INFORMATION, "late");
        w.cardDrawn(new CardDrawn(g.opponent(), card(g.opponent(), "Wolf")));
        w.close();
        w.close();

        assertThat(lines(w)).endsWith("Match Result: Human: 1 Opponent: 0");
    }

    @Test
    public void replaceCharactersAFileNameCannotHold() {
        g = new HumanControlledGame("Who/What: \"Why\"?");

        final DuelLogWriter w = begin(t);

        assertThat(w.getFile().getName()).endsWith(" vs Who_What_ _Why__.txt");
        assertThat(lines(w)).contains("Opponent: Who/What: \"Why\"?");
    }

    @Test
    public void useTheFallbackFolderWhenTheFirstCannotBeWritten() throws IOException {
        final Target blocked = new Target(new File(blocker(), "logs"), new File(tmp, "fallback"), "Deck");

        final DuelLogWriter w = begin(blocked);

        assertThat(w.getFile().getParentFile()).isEqualTo(blocked.fallbackFolder());
        assertThat(lines(w)).contains("Deck: Deck");
    }

    @Test
    public void giveUpQuietlyWhenNoFolderCanBeWritten() throws IOException {
        final File blocker = blocker();
        final Target blocked = new Target(new File(blocker, "logs"), new File(blocker, "fallback"), "Deck");

        final DuelLogWriter w = DuelLogWriter.begin(g.game, g.human, blocked);
        g.game.getGameLog().add(GameLogEntryType.LAND, "Human played Taiga (37)");

        assertThat(w).isNull();
    }

    @Test
    public void noteAnUndoAndCarryOn() {
        final DuelLogWriter w = begin(t);

        g.game.getGameLog().add(GameLogEntryType.STACK_ADD, "Human cast Bear");
        g.game.getGameLog().add(GameLogEntryType.MANA, "Forest (1) - {T}: Add {G}.");
        g.game.getGameLog().truncateTo(0);
        g.game.getGameLog().add(GameLogEntryType.LAND, "Human played Forest (1)");

        assertThat(lines(w)).endsWith("Add To Stack: Human cast Bear", "Mana: Forest (1) - {T}: Add {G}.",
                "Undo: the last 2 log lines were taken back", "Land: Human played Forest (1)");
    }

    @Test
    public void keepAMessageOfSeveralLinesWhole() {
        final DuelLogWriter w = begin(t);

        g.game.getGameLog().add(GameLogEntryType.COMBAT, "Human assigned Bear to attack Opponent.\nHuman assigned Wolf to attack Jace.");

        assertThat(text(w)).endsWith("Combat: Human assigned Bear to attack Opponent.\nHuman assigned Wolf to attack Jace.\r\n");
    }

    @Test
    public void notOverwriteAnotherGameStartedInTheSameSecond() {
        final List<DuelLogWriter> started = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            started.add(begin(t));
        }

        assertThat(started.stream().map(DuelLogWriter::getFile).distinct()).hasSize(3);
        assertThat(started).allSatisfy(w -> assertThat(lines(w)).contains("Deck: Kudzu Lands"));
    }

    // nothing that goes wrong while a log is started may stop the duel from starting
    @Test
    public void giveUpQuietlyWhenStartingGoesWrong() {
        g.game.setAge(GameStage.Play);

        final DuelLogWriter w = DuelLogWriter.begin(g.game, null, t); // no player to follow: the opening hand cannot be read

        assertThat(w).isNull();
    }

    @Test
    public void takeTheDeckNameFromTheFirstDeckThereIs() {
        final Deck elves = new Deck("Elves");

        assertThat(Target.forDecks(t.folder(), t.fallbackFolder(), null, elves).deckName()).isEqualTo("Elves");
        assertThat(Target.forDecks(t.folder(), t.fallbackFolder(), new Deck("Draft"), elves).deckName()).isEqualTo("Draft");
        assertThat(Target.forDecks(t.folder(), t.fallbackFolder(), null, null).deckName()).isEmpty();
    }

    private DuelLogWriter begin(final Target target) {
        final DuelLogWriter writer = DuelLogWriter.begin(g.game, g.human, target);
        assertThat(writer).isNotNull();
        writers.add(writer);
        return writer;
    }

    private Card inHand(final Player owner, final String name) {
        final Card card = card(owner, name);
        owner.getZone(ZoneType.Hand).add(card);
        return card;
    }

    private Card card(final Player owner, final String name) {
        return g.card(owner, name, "Types:Creature Beast", "PT:2/2");
    }

    /** A plain file: no folder can be made beneath it. */
    private File blocker() throws IOException {
        final File blocker = new File(tmp, "blocker");
        Files.writeString(blocker.toPath(), "x");
        return blocker;
    }

    private static String text(final DuelLogWriter writer) {
        try {
            return Files.readString(writer.getFile().toPath(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new AssertionError(e);
        }
    }

    private static List<String> lines(final DuelLogWriter writer) {
        return Arrays.asList(text(writer).split("\r\n"));
    }

    private static void delete(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                delete(child);
            }
        }
        file.delete();
    }
}
