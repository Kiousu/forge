package forge.util;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;

import forge.error.ExceptionHandler;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.properties.ForgeProfileProperties;

public final class LogExporter {
    private LogExporter() { }

    /**
     * Bundle the forge and network debug logs, and any duel logs saved in Forge's own folder, into a timestamped
     * zip in destDir.
     * @return the created zip file, or null if no log files were found
     */
    public static File exportLogs(File destDir) throws IOException {
        List<File> files = collectLogFiles(new File(ForgeProfileProperties.getUserDir()),
                new File(ForgeConstants.USER_DUEL_LOGS_DIR));
        if (files.isEmpty()) {
            return null;
        }
        // The active log is locked for the process lifetime; on Windows it can't be read directly,
        // so substitute an in-process snapshot read through the owning channel.
        File snapshotDir = null;
        File activeLog = ExceptionHandler.getActiveLogFile();
        try {
            if (activeLog != null) {
                snapshotDir = Files.createTempDirectory("forge-logs").toFile();
                File snapshot = new File(snapshotDir, activeLog.getName());
                if (ExceptionHandler.snapshotActiveLog(snapshot)) {
                    String activeName = activeLog.getName();
                    files.replaceAll(f -> f.getName().equals(activeName) ? snapshot : f);
                }
            }
            return LogFiles.zip(files, destDir);
        } finally {
            if (snapshotDir != null) {
                File[] contents = snapshotDir.listFiles();
                if (contents != null) {
                    for (File f : contents) {
                        f.delete();
                    }
                }
                snapshotDir.delete();
            }
        }
    }

    static List<File> collectLogFiles(final File userDir, final File duelLogsDir) {
        final List<File> files = LogFiles.collect(userDir);
        // duel logs are saved here only when the device's Downloads folder could not be written
        final File[] duelLogs = duelLogsDir.listFiles((d, n) -> n.endsWith(".txt"));
        if (duelLogs != null) {
            Collections.addAll(files, duelLogs);
        }
        return files;
    }
}
