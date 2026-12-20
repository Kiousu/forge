package forge.llm.run;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import forge.GuiDesktop;
import forge.game.Game;
import forge.gui.GuiBase;
import forge.llm.agent.DecisionAgent;
import forge.llm.control.LlmStats;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.tier.TieredAgent;
import forge.model.FModel;
import forge.util.MyRandom;

/**
 * Plays the same games under several agent setups and compares them: the LLM seat's win rate against the built-in
 * AI, how often a decision fell back to the AI, and the estimated cost per game. By default it compares the tiered
 * agent with Jev deciding first against the same agent with Jev off (Haiku deciding). Every variant gets the same
 * decks and the same random seed for game N, so the games differ only by what the agents chose.
 *
 * <pre>
 * Usage: LlmCompare [--games N] [--seed S] [--format constructed|commander] [--seats llm,ai] [--deck1 ... --deckN]
 *          [--timeout &lt;seconds per game&gt;] [--variants "name:key=value,key=value;name:..."]
 *          plus the agent options listed in {@link RunOptions}, which every variant starts from
 * </pre>
 * The default variants are {@code jev-first:agent=tiered;haiku-only:agent=tiered,jev=off}. With the tiered agent this
 * makes real, billed model calls: about one strategist call per own turn plus the per-decision calls, for every game of
 * every variant.
 */
public final class LlmCompare {
    public static final String DEFAULT_VARIANTS = "jev-first:agent=tiered;haiku-only:agent=tiered,jev=off";

    private LlmCompare() {
    }

    /** One variant's totals over its games. */
    public record Result(String name, int games, int llmWins, int draws, int timedOut, int consultations, int fallbacks,
                         double costUsd, String error) {
        public double winRate() {
            return games == 0 ? 0 : (double) llmWins / games;
        }

        public double fallbackRate() {
            return consultations == 0 ? 0 : (double) fallbacks / consultations;
        }

        /** Dollars per game, NaN when unknown (a model without a known price), 0 for the stub agents. */
        public double costPerGame() {
            return games == 0 ? 0 : costUsd / games;
        }
    }

    public static void main(String[] args) throws Exception {
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
        final RunOptions options = RunOptions.parse(args);
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        final List<Result> results = compare(options);
        System.out.println(table(results));
        System.out.flush();
        System.exit(0);
    }

    /** Plays every variant and returns their totals, in the order given. Needs Forge's model to be initialized. */
    public static List<Result> compare(RunOptions options) {
        final Format format = options.format();
        final List<Seat.Kind> kinds = options.seatKinds(format.isCommander() ? "llm,ai,ai,ai" : "llm,ai");
        final long seed = options.has("seed") ? Long.parseLong(options.get("seed")) : System.nanoTime();
        final int games = options.getInt("games", 2);

        MyRandom.setRandom(new Random(seed));
        final List<Seat> seats = MatchSetup.seats(options, format, kinds); // the same decks for every variant
        System.out.println(format + ", " + games + " game(s) per variant, seed " + seed);
        seats.forEach(s -> System.out.println("  " + s.kind() + " " + s.name() + " - " + s.deck().getName()));

        final List<Result> results = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> v : variants(options.get("variants", DEFAULT_VARIANTS)).entrySet()) {
            final Map<String, String> overrides = new java.util.LinkedHashMap<>(v.getValue());
            if (options.has("log-dir")) { // each variant gets its own folder of game logs
                overrides.put("log-dir", java.nio.file.Path.of(options.get("log-dir"), v.getKey()).toString());
            }
            results.add(playVariant(v.getKey(), options.with(overrides), format, seats, games, seed));
        }
        return results;
    }

    private static Result playVariant(String name, RunOptions options, Format format, List<Seat> seats, int games,
                                      long seed) {
        final int timeoutSec = options.gameTimeoutSeconds(900); // per variant: one may use real models, another a stub
        final DecisionAgent agent;
        try {
            agent = options.createAgent();
        } catch (RuntimeException e) {
            return new Result(name, 0, 0, 0, 0, 0, 0, 0, e.getMessage());
        }
        try {
            final MatchSetup.Table table = MatchSetup.table(format, seats, seat -> agent, options::playerConfig);
            int wins = 0;
            int draws = 0;
            int timedOut = 0;
            for (int i = 0; i < games; i++) {
                MyRandom.setRandom(new Random(seed + i));
                final GameLauncher.Result r = GameLauncher.play(GameLauncher.newMatch(table.players(), format), timeoutSec);
                final Game game = r.game();
                if (r.timedOut()) {
                    timedOut++; // stopped by the time limit: not a result
                } else if (game.getOutcome() == null || game.getOutcome().isDraw()) {
                    draws++;
                } else if (game.getOutcome().getWinningLobbyPlayer() instanceof LobbyPlayerLlm) {
                    wins++;
                }
                System.out.println(name + " game " + (i + 1) + ": " + outcome(game, r) + ", turn " + game.getPhaseHandler().getTurn());
            }
            int consultations = 0;
            int fallbacks = 0;
            for (LobbyPlayerLlm llm : table.llmSeats()) {
                final LlmStats s = llm.stats();
                consultations += s.consultations.get();
                fallbacks += s.defaults.get();
            }
            final double cost = agent instanceof TieredAgent t ? t.stats().estimatedCostUsd(t.settings()) : 0;
            if (agent instanceof TieredAgent t) {
                System.out.println(name + " tiers:\n" + t.stats());
            }
            return new Result(name, games, wins, draws, timedOut, consultations, fallbacks, cost, null);
        } finally {
            if (agent instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {
                    // closing a client: nothing to do about a failure
                }
            }
            final forge.llm.log.EventLog eventLog = options.eventLog();
            if (eventLog.isOn()) {
                eventLog.close();
                System.out.println(name + " game logs: " + eventLog.folder());
            }
        }
    }

    private static String outcome(Game game, GameLauncher.Result r) {
        if (r.timedOut()) {
            return "cut off by the time limit (--timeout), no result";
        }
        if (game.getOutcome() == null || game.getOutcome().isDraw()) {
            return "draw";
        }
        return game.getOutcome().getWinningLobbyPlayer().getName() + " wins";
    }

    /** Parses {@code name:key=value,key=value;name:...}; a variant may have no overrides ({@code name:}). */
    static Map<String, Map<String, String>> variants(String spec) {
        final Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (String part : spec.split(";")) {
            if (part.isBlank()) {
                continue;
            }
            final int colon = part.indexOf(':');
            final String name = (colon < 0 ? part : part.substring(0, colon)).trim();
            if (name.isEmpty() || out.containsKey(name)) {
                throw new IllegalArgumentException("each variant needs its own name: " + spec);
            }
            final Map<String, String> overrides = new LinkedHashMap<>();
            if (colon >= 0) {
                for (String kv : part.substring(colon + 1).split(",")) {
                    if (kv.isBlank()) {
                        continue;
                    }
                    final int eq = kv.indexOf('=');
                    if (eq <= 0) {
                        throw new IllegalArgumentException("expected key=value in variant " + name + ": " + kv);
                    }
                    overrides.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                }
            }
            out.put(name, overrides);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("no variants given");
        }
        return out;
    }

    /** The results as a plain-text table. */
    public static String table(List<Result> results) {
        final StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "%-16s %6s %9s %7s %8s %10s %12s%n",
                "variant", "games", "LLM wins", "draws", "cut off", "fallbacks", "$ per game"));
        for (Result r : results) {
            if (r.error() != null) {
                sb.append(String.format(Locale.ROOT, "%-16s not run: %s%n", r.name(), r.error()));
                continue;
            }
            sb.append(String.format(Locale.ROOT, "%-16s %6d %8.0f%% %7d %8d %9.1f%% %12s%n", r.name(), r.games(),
                    100 * r.winRate(), r.draws(), r.timedOut(), 100 * r.fallbackRate(),
                    Double.isNaN(r.costPerGame()) ? "unknown" : String.format(Locale.ROOT, "%.3f", r.costPerGame())));
        }
        return sb.toString();
    }
}
