package forge.llm.log;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Observer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.phase.PhaseHandler;

/**
 * One log per game of everything that happened, in time order: the game's own events (Forge's game log), every step
 * of the LLM controllers (what they asked, the answers, refusals, retries, defaults, passes made without asking), and
 * every model call (which model, how long, tokens, cost, confidence, what it was shown).
 *
 * <p>Each run gets a folder named for its start time inside the log directory, and each game two files in it:
 * {@code game-N.jsonl}, one JSON object per line for tools, and {@code game-N.log}, the same entries as readable text.
 * All LLM seats (and the models they share) write to the same files. Every entry carries its sequence number, the time, the
 * seconds since the game started, and the turn, phase and active player.
 *
 * <p>{@link #OFF} logs nothing; it is what everything uses when no log directory is set.
 */
public class EventLog implements AutoCloseable {

    /** Logs nothing. */
    public static final EventLog OFF = new EventLog();

    private final Path dir;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();
    private Game game;
    private int gameNumber;
    private BufferedWriter json;
    private BufferedWriter text;
    private long seq;
    private long startMillis;
    private int gameLogSeen;
    private Observer gameLogObserver;

    private EventLog() {
        this.dir = null;
    }

    private EventLog(Path dir) {
        this.dir = dir;
    }

    private boolean playersLogged;
    private static final Map<Path, EventLog> OPEN = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The log for {@code dir}: one per directory and run, shared by every seat that names it, writing into a new
     * folder {@code dir/yyyyMMdd-HHmmss}.
     */
    public static EventLog to(Path dir) throws IOException {
        final Path key = dir.toAbsolutePath().normalize();
        final EventLog existing = OPEN.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (OPEN) {
            if (OPEN.containsKey(key)) {
                return OPEN.get(key);
            }
            final String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            Path run = key.resolve(stamp);
            for (int i = 2; Files.exists(run); i++) {
                run = key.resolve(stamp + "-" + i);
            }
            Files.createDirectories(run);
            final EventLog log = new EventLog(run);
            OPEN.put(key, log);
            return log;
        }
    }

    /** The folder this run writes into; null for {@link #OFF}. */
    public Path folder() {
        return dir;
    }

    public boolean isOn() {
        return dir != null;
    }

    /**
     * Starts the files of {@code g} if they are not started yet (each LLM seat's controller calls this; the first call
     * of a game opens its files and closes the previous game's), and follows the game's own log from then on.
     */
    public synchronized void beginGame(Game g) {
        if (dir == null || g == null || g == game || g.isSimulationCopy()) {
            return;
        }
        closeFiles();
        game = g;
        gameNumber++;
        seq = 0;
        startMillis = System.currentTimeMillis();
        gameLogSeen = 0;
        playersLogged = false;
        try {
            json = Files.newBufferedWriter(dir.resolve("game-" + gameNumber + ".jsonl"), StandardCharsets.UTF_8);
            text = Files.newBufferedWriter(dir.resolve("game-" + gameNumber + ".log"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            json = null;
            text = null;
            return;
        }
        final Game followed = g;
        gameLogObserver = (o, arg) -> gameLogChanged(followed);
        g.getGameLog().addObserver(gameLogObserver);
        final Map<String, Object> f = new LinkedHashMap<>();
        f.put("game", gameNumber);
        write("game-start", null, f);
    }

    /**
     * Starts files named {@code stem.jsonl} and {@code stem.log} with no game behind them, for model calls made outside
     * a Forge game (a tool trying out the agent, tests). Entries carry no turn or phase.
     */
    public synchronized void beginStandalone(String stem) {
        if (dir == null) {
            return;
        }
        closeFiles();
        game = null;
        seq = 0;
        startMillis = System.currentTimeMillis();
        try {
            json = Files.newBufferedWriter(dir.resolve(stem + ".jsonl"), StandardCharsets.UTF_8);
            text = Files.newBufferedWriter(dir.resolve(stem + ".log"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            json = null;
            text = null;
        }
    }

    /** New entries of Forge's own game log, oldest first, written as "game" entries. */
    private synchronized void gameLogChanged(Game g) {
        if (g != game) {
            return;
        }
        final List<GameLogEntry> entries = new ArrayList<>(g.getGameLog().getLogEntries(null));
        java.util.Collections.reverse(entries); // the game log lists the newest first
        for (int i = gameLogSeen; i < entries.size(); i++) {
            final GameLogEntry e = entries.get(i);
            final Map<String, Object> f = new LinkedHashMap<>();
            f.put("type", e.type().name());
            f.put("text", forge.llm.state.MatchLogView.text(g, e)); // a copy of a spell is called a copy
            write("game", null, f);
        }
        gameLogSeen = Math.max(gameLogSeen, entries.size());
    }

    /**
     * Writes one entry.
     *
     * @param kind   what happened ("request", "answer", "model-call", "auto-pass", ...)
     * @param seat   the LLM seat it concerns, or null
     * @param fields the details; long texts (prompts) are written whole
     */
    public synchronized void write(String kind, String seat, Map<String, Object> fields) {
        if (json == null) {
            return;
        }
        if (!playersLogged && game != null && !game.getPlayers().isEmpty()) { // the seats exist only once the game is set up
            playersLogged = true;
            write("players", null, "players", game.getPlayers().stream().map(p -> p.getName()).toList());
        }
        final Map<String, Object> e = new LinkedHashMap<>();
        e.put("seq", ++seq);
        e.put("time", Instant.now().toString());
        final double secs = (System.currentTimeMillis() - startMillis) / 1000.0;
        e.put("seconds", Math.round(secs * 10) / 10.0);
        final PhaseHandler ph = game == null ? null : game.getPhaseHandler();
        if (ph != null) {
            e.put("turn", ph.getTurn());
            if (ph.getPhase() != null) {
                e.put("phase", ph.getPhase().name());
            }
            if (ph.getPlayerTurn() != null) {
                e.put("activePlayer", ph.getPlayerTurn().getName());
            }
        }
        e.put("kind", kind);
        if (seat != null) {
            e.put("seat", seat);
        }
        if (fields != null) {
            e.putAll(fields);
        }
        try {
            json.write(gson.toJson(e));
            json.write('\n');
            json.flush();
            text.write(readable(e));
            text.flush();
        } catch (IOException ex) {
            // a log that cannot be written must not stop the game
        }
    }

    /** Convenience: {@code write(kind, seat, map of key/value pairs)}. */
    public void write(String kind, String seat, Object... keyValues) {
        if (json == null) {
            return;
        }
        final Map<String, Object> f = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            f.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        write(kind, seat, f);
    }

    private static final java.util.Set<String> HEAD = java.util.Set.of("seq", "time", "seconds", "turn", "phase", "activePlayer", "kind", "seat");

    private static String readable(Map<String, Object> e) {
        final StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "#%d %7.1fs  T%s %-34s %-14s %s", e.get("seq"), (Double) e.get("seconds"),
                e.getOrDefault("turn", "-"), e.getOrDefault("phase", "-") + (e.get("activePlayer") == null ? "" : " (" + e.get("activePlayer") + ")"),
                e.get("kind"), e.get("seat") == null ? "" : "[" + e.get("seat") + "]"));
        final StringBuilder longOnes = new StringBuilder();
        for (Map.Entry<String, Object> f : e.entrySet()) {
            if (HEAD.contains(f.getKey()) || f.getValue() == null) {
                continue;
            }
            final String v = String.valueOf(f.getValue());
            if (v.contains("\n") || v.length() > 160) {
                longOnes.append("    ").append(f.getKey()).append(":\n");
                for (String line : v.split("\n", -1)) {
                    longOnes.append("      | ").append(line).append('\n');
                }
            } else {
                sb.append("  ").append(f.getKey()).append('=').append(v);
            }
        }
        sb.append('\n').append(longOnes);
        return sb.toString();
    }

    private void closeFiles() {
        if (game != null && gameLogObserver != null) {
            game.getGameLog().deleteObserver(gameLogObserver);
        }
        if (json != null) {
            write("game-end", null, "outcome", game == null || game.getOutcome() == null ? null
                    : game.getOutcome().isDraw() ? "draw" : game.getOutcome().getWinningLobbyPlayer().getName() + " wins");
        }
        try {
            if (json != null) {
                json.close();
            }
            if (text != null) {
                text.close();
            }
        } catch (IOException e) {
            // nothing more to do
        }
        json = null;
        text = null;
    }

    /** Closes the files of {@code g} once it is over (writing its outcome). */
    public synchronized void endGame(Game g) {
        if (g != null && g == game) {
            closeFiles();
            game = null;
        }
    }

    /** Closes the current game's files; a later {@link #to} for the same directory starts a new run folder. */
    @Override
    public synchronized void close() {
        closeFiles();
        game = null;
        if (dir != null) {
            OPEN.values().remove(this);
        }
    }
}
