package forge.util;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

public class LogExporterShould {

    private File tmp;

    @BeforeMethod
    public void makeFolders() throws IOException {
        tmp = Files.createTempDirectory("log-export-test").toFile();
    }

    @AfterMethod
    public void deleteFolders() {
        delete(tmp);
    }

    // duel logs land in Forge's own folder when the device's Downloads folder cannot be written
    @Test
    public void includeTheDuelLogsSavedInForgesOwnFolder() throws IOException {
        final File userDir = folder("user");
        final File duelLogs = folder("user/duellogs");
        final File forgeLog = file(userDir, "forge.log");
        final File duelLog = file(duelLogs, "2026-12-02 133650 vs Black Wizard.txt");
        file(duelLogs, "notes.md");
        file(userDir, "decklist.txt");

        assertThat(LogExporter.collectLogFiles(userDir, new File(tmp, "no-network-logs"), duelLogs))
                .containsExactlyInAnyOrder(forgeLog, duelLog);
    }

    @Test
    public void exportWithoutADuelLogFolder() throws IOException {
        final File userDir = folder("user");
        final File forgeLog = file(userDir, "forge.log");

        assertThat(LogExporter.collectLogFiles(userDir, new File(tmp, "no-network-logs"), new File(tmp, "no-duel-logs")))
                .containsExactly(forgeLog);
    }

    private File folder(final String name) {
        final File folder = new File(tmp, name);
        folder.mkdirs();
        return folder;
    }

    private static File file(final File folder, final String name) throws IOException {
        final File file = new File(folder, name);
        Files.writeString(file.toPath(), "x");
        return file;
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
