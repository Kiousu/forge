package forge.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import forge.item.PaperCard;

/** Writes a card collection to a text file, one line per card name. */
public final class CollectionExporter {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");

    private CollectionExporter() { }

    /**
     * @return the collection as "count name" lines, sorted by name without regard to case; every printing of a
     * name is counted under that name
     */
    public static String listByName(final Iterable<Map.Entry<PaperCard, Integer>> pool) {
        final Map<String, Integer> counts = new TreeMap<>(Comparator.comparing(CollectionExporter::sortKey)
                .thenComparing(String.CASE_INSENSITIVE_ORDER).thenComparing(Comparator.naturalOrder()));
        for (final Map.Entry<PaperCard, Integer> entry : pool) {
            counts.merge(entry.getKey().getName(), entry.getValue(), Integer::sum);
        }
        final StringBuilder list = new StringBuilder();
        for (final Map.Entry<String, Integer> entry : counts.entrySet()) {
            list.append(entry.getValue()).append(' ').append(entry.getKey()).append('\n');
        }
        return list.toString();
    }

    /**
     * Write the collection to a file named by the given date and time in folder, or in fallbackFolder when folder
     * cannot be written.
     * @return the file written
     * @throws IOException when neither folder can be written
     */
    public static File export(final Iterable<Map.Entry<PaperCard, Integer>> pool, final File folder,
            final File fallbackFolder, final LocalDateTime now) throws IOException {
        final String name = "forge-collection-" + now.format(STAMP) + ".txt";
        final String list = listByName(pool);
        try {
            return write(new File(folder, name), list);
        } catch (final IOException e) {
            return write(new File(fallbackFolder, name), list);
        }
    }

    /** The name in lower case with its accents taken off, so that an accented letter sorts with its plain letter. */
    private static String sortKey(final String name) {
        return ACCENTS.matcher(Normalizer.normalize(name, Normalizer.Form.NFD)).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private static File write(final File file, final String text) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        // not Files.writeString: Android does not have it
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return file;
    }
}
