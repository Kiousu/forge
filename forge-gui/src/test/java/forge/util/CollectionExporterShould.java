package forge.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.List;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.card.CardRarity;
import forge.card.CardRules;
import forge.deck.CardPool;
import forge.item.PaperCard;

/**
 * The card collection written to a text file, one line per card name. Built without {@code FModel}: the cards come
 * from inline scripts.
 */
public class CollectionExporterShould {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 4, 17, 15, 0);

    private File tmp;
    private CardPool pool;

    @BeforeMethod
    public void makeFolder() throws IOException {
        tmp = Files.createTempDirectory("collection-export-test").toFile();
        pool = new CardPool();
    }

    @AfterMethod
    public void deleteFolder() {
        delete(tmp);
    }

    // ------------------------------------------------------------------------------------------ the list

    @Test
    public void listOneLinePerCardNameWithItsCount() {
        pool.add(card("Llanowar Elves", "FDN"), 2);

        assertThat(CollectionExporter.listByName(pool)).isEqualTo("2 Llanowar Elves\n");
    }

    @Test
    public void addThePrintingsOfANameTogether() {
        pool.add(card("Toski, Bearer of Secrets", "KHM"), 1);
        pool.add(card("Toski, Bearer of Secrets", "BLC"), 2);

        assertThat(CollectionExporter.listByName(pool)).isEqualTo("3 Toski, Bearer of Secrets\n");
    }

    @Test
    public void sortTheLinesByNameIgnoringCase() {
        pool.add(card("Zoo Escapees", "FDN"), 1);
        pool.add(card("apes of Rath", "TMP"), 4);
        pool.add(card("Birds of Paradise", "FDN"), 2);

        assertThat(CollectionExporter.listByName(pool))
                .isEqualTo("4 apes of Rath\n2 Birds of Paradise\n1 Zoo Escapees\n");
    }

    // by plain code-point order these two would come after "Zoo Escapees"
    @Test
    public void sortAccentedLettersWithTheirPlainLetter() {
        pool.add(card("Zoo Escapees", "FDN"), 1);
        pool.add(card("\u00c9owyn, Lady of Rohan", "LTR"), 1);
        pool.add(card("Forest", "FDN"), 3);
        pool.add(card("Elvish Mystic", "FDN"), 2);

        assertThat(CollectionExporter.listByName(pool))
                .isEqualTo("2 Elvish Mystic\n1 \u00c9owyn, Lady of Rohan\n3 Forest\n1 Zoo Escapees\n");
    }

    // the clipboard copy lists a split card under both halves, and so does this
    @Test
    public void listASplitCardUnderBothItsNames() {
        final CardRules rules = CardRules.fromScript(List.of("Name:Bedeck", "ManaCost:1", "Types:Instant",
                "AlternateMode:Split", "ALTERNATE", "Name:Bedazzle", "ManaCost:2", "Types:Instant"));
        pool.add(new PaperCard(rules, "RNA", CardRarity.Rare), 1);

        assertThat(CollectionExporter.listByName(pool)).isEqualTo("1 Bedeck // Bedazzle\n");
    }

    @Test
    public void countAFoilUnderTheSameName() {
        final PaperCard elves = card("Llanowar Elves", "FDN");
        pool.add(elves, 2);
        pool.add(elves.getFoiled(), 1);

        assertThat(CollectionExporter.listByName(pool)).isEqualTo("3 Llanowar Elves\n");
    }

    // ------------------------------------------------------------------------------------------ the file

    @Test
    public void nameTheFileByDateAndTime() throws IOException {
        pool.add(card("Llanowar Elves", "FDN"), 2);
        pool.add(card("Birds of Paradise", "FDN"), 1);
        final File downloads = new File(tmp, "Download");

        final File written = CollectionExporter.export(pool, downloads, new File(tmp, "fallback"), NOW);

        assertThat(written).isEqualTo(new File(downloads, "forge-collection-20261204-171500.txt"));
        assertThat(Files.readString(written.toPath(), StandardCharsets.UTF_8))
                .isEqualTo("1 Birds of Paradise\n2 Llanowar Elves\n");
    }

    @Test
    public void keepNamesWithAccentsIntact() throws IOException {
        pool.add(card("Arwen Und\u00f3miel", "LTR"), 1);

        final File written = CollectionExporter.export(pool, tmp, new File(tmp, "fallback"), NOW);

        assertThat(Files.readString(written.toPath(), StandardCharsets.UTF_8)).isEqualTo("1 Arwen Und\u00f3miel\n");
    }

    @Test
    public void writeAnEmptyFileForAnEmptyCollection() throws IOException {
        final File written = CollectionExporter.export(pool, tmp, new File(tmp, "fallback"), NOW);

        assertThat(written).exists().isEmpty();
    }

    // ------------------------------------------------------------------------------------------ a folder that cannot be written

    @Test
    public void useTheFallbackFolderWhenTheFirstCannotBeWritten() throws IOException {
        pool.add(card("Llanowar Elves", "FDN"), 2);
        final File fallback = new File(tmp, "forge/collections");

        final File written = CollectionExporter.export(pool, unwritableFolder(), fallback, NOW);

        assertThat(written).isEqualTo(new File(fallback, "forge-collection-20261204-171500.txt"));
        assertThat(Files.readString(written.toPath(), StandardCharsets.UTF_8)).isEqualTo("2 Llanowar Elves\n");
    }

    // the folder is there, but the file cannot be made in it: something else has its name
    @Test
    public void useTheFallbackFolderWhenTheFileCannotBeWritten() throws IOException {
        pool.add(card("Llanowar Elves", "FDN"), 2);
        final File downloads = new File(tmp, "Download");
        Files.createDirectories(new File(downloads, "forge-collection-20261204-171500.txt").toPath());
        final File fallback = new File(tmp, "forge/collections");

        final File written = CollectionExporter.export(pool, downloads, fallback, NOW);

        assertThat(written).isEqualTo(new File(fallback, "forge-collection-20261204-171500.txt"));
        assertThat(Files.readString(written.toPath(), StandardCharsets.UTF_8)).isEqualTo("2 Llanowar Elves\n");
    }

    @Test
    public void failWhenNeitherFolderCanBeWritten() throws IOException {
        pool.add(card("Llanowar Elves", "FDN"), 2);
        final File blocked = unwritableFolder();

        assertThatThrownBy(() -> CollectionExporter.export(pool, blocked, new File(blocked, "also"), NOW))
                .isInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static PaperCard card(final String name, final String edition) {
        final CardRules rules = CardRules.fromScript(List.of("Name:" + name, "ManaCost:1", "Types:Creature Bear", "PT:2/2"));
        return new PaperCard(rules, edition, CardRarity.Common);
    }

    /** A folder that cannot be made: its parent is a file. */
    private File unwritableFolder() throws IOException {
        final File file = new File(tmp, "a-file");
        Files.writeString(file.toPath(), "x");
        return new File(file, "Download");
    }

    private static void delete(final File f) {
        final File[] children = f.listFiles();
        if (children != null) {
            for (final File c : children) {
                delete(c);
            }
        }
        f.delete();
    }
}
