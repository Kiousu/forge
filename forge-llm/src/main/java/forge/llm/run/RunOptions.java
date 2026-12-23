package forge.llm.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import forge.llm.agent.DecisionAgent;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.ModelAgent;
import forge.llm.agent.RecordingAgent;
import forge.llm.agent.stub.HeuristicStubAgent;
import forge.llm.agent.stub.PassOnlyStubAgent;
import forge.llm.control.LlmPlayerConfig;
import forge.llm.log.EventLog;
import forge.llm.tier.Tier;
import forge.llm.tier.TierSettings;
import forge.llm.tier.TieredAgent;

/**
 * The command-line options shared by the headless runner and the GUI launcher, and the objects built from them
 * (agent and per-player configuration).
 *
 * <pre>
 * Game:    --format constructed|commander        --seats llm,ai,ai,...   --deck1 .. --deckN (file or library name or "random")
 *          --seed S   --transcript &lt;dir&gt;   --log-dir &lt;dir&gt; (a full log of each game: game events, every step, every model call)
 * Agent:   --agent tiered|heuristic|pass         --decision-timeout &lt;s&gt;   --max-log-lines N   --max-consultations N
 *          --max-retries N   --retries N (failed model calls, default 10)   --retry-delay &lt;ms&gt; (first wait, doubling)
 *          --on-failure ask|default|concede (after the retries: ask the person running the game, by default)
 * Tiered:  --jev on|off   --jev-provider typesafe|aiml|openrouter   --jev-base-url URL   --jev-path /v1/systemone
 *          --jev-model M   --jev-threshold 0.8   --wait-for-model
 *          --strategist-model M   --strategist-effort E   --reviewer-model M   --reviewer-effort E
 *          --first-tier priority=decider,attack=reviewer,...   --stack-tier strategist|reviewer|decider
 *          --strategist-x-from N (a value for X that could be N or more is chosen by the strategist alone; default 5, 0 = never)
 *          --plans on|off   --response-plans on|off (a strategist plan in another player's turn, at the seat's first response decision)
 *          --plan-decides on|off (the strategist answers the decision a plan is made at, in the same call)
 *          --plan-continues on|off (on by default: the plan starts the strategist's conversation for the turn, and
 *                                  it answers what the fast model is unsure of, in the reviewer's place; off brings
 *                                  the reviewer back)
 *          --continue-effort E     (the effort of those answers; low by default)
 *          Keys: ANTHROPIC_API_KEY, and JEV_API_KEY or TYPESAFE_API_KEY, from the environment.
 * </pre>
 */
public final class RunOptions {
    private final Map<String, String> opts;

    private RunOptions(Map<String, String> opts) {
        this.opts = opts;
    }

    public static RunOptions parse(String[] args) {
        final Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("unexpected argument " + args[i]);
            }
            final String key = args[i].substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                m.put(key, args[++i]);
            } else {
                m.put(key, "true");
            }
        }
        return new RunOptions(m);
    }

    /** Options from a map of the same keys as the command line, without the leading dashes (as in llm.properties). */
    public static RunOptions of(Map<String, String> options) {
        return new RunOptions(new HashMap<>(options));
    }

    /** These options with {@code key} set to {@code value} unless it was given explicitly. */
    public RunOptions withDefault(String key, String value) {
        final Map<String, String> copy = new HashMap<>(opts);
        copy.putIfAbsent(key, value);
        return new RunOptions(copy);
    }

    /** These options with {@code overrides} on top. */
    public RunOptions with(Map<String, String> overrides) {
        final Map<String, String> copy = new HashMap<>(opts);
        copy.putAll(overrides);
        return new RunOptions(copy);
    }

    public boolean has(String key) {
        return opts.containsKey(key);
    }

    public String get(String key) {
        return opts.get(key);
    }

    public String get(String key, String fallback) {
        return opts.getOrDefault(key, fallback);
    }

    public int getInt(String key, int fallback) {
        return opts.containsKey(key) ? Integer.parseInt(opts.get(key)) : fallback;
    }

    // ---- game ------------------------------------------------------------------------------------------

    public Format format() {
        return Format.parse(opts.get("format"));
    }

    /** The seats named by {@code --seats}, or by {@code defaultSpec} (comma separated human|llm|ai). */
    public List<Seat.Kind> seatKinds(String defaultSpec) {
        final List<Seat.Kind> kinds = new ArrayList<>();
        for (String s : opts.getOrDefault("seats", defaultSpec).split(",")) {
            kinds.add(Seat.Kind.parse(s));
        }
        if (kinds.size() < 2) {
            throw new IllegalArgumentException("a game needs at least two seats");
        }
        return kinds;
    }

    /** The deck given for seat {@code number} (1-based) with {@code --deckN}; null = none given (use a random one). */
    public String deckSpec(int number) {
        return opts.get("deck" + number);
    }

    public Path transcriptDir() throws IOException {
        if (!opts.containsKey("transcript")) {
            return null;
        }
        return Files.createDirectories(Path.of(opts.get("transcript")));
    }

    // ---- agent -----------------------------------------------------------------------------------------

    /**
     * The time limit for one game in seconds; 0 is no limit. {@code --timeout} sets it. Without it, a game played by a
     * stub agent gets the given limit (a stuck game must not hang a test run), and a game in which real models decide
     * gets none: every decision waits for a model there, so such a game can take an hour, and a limit that stops it
     * halfway scores a game that was paid for as a draw.
     */
    public int gameTimeoutSeconds(int limitForStubAgents) {
        if (has("timeout")) {
            return Math.max(0, getInt("timeout", 0));
        }
        return "tiered".equals(agentKind()) ? 0 : limitForStubAgents;
    }

    public String agentKind() {
        return opts.getOrDefault("agent", "heuristic");
    }

    /** Creates the agent. Close it when done if it is AutoCloseable. */
    public DecisionAgent createAgent() {
        return switch (agentKind()) {
            case "pass" -> new PassOnlyStubAgent();
            case "heuristic" -> new HeuristicStubAgent();
            case "tiered" -> {
                final TieredAgent tiered = TieredAgent.create(tierSettings());
                tiered.log(eventLog());
                yield tiered;
            }
            default -> throw new IllegalArgumentException("unknown agent '" + agentKind() + "' (tiered|heuristic|pass)");
        };
    }

    /** The tiered agent's settings: the defaults, the keys from the environment, and any options given. */
    public TierSettings tierSettings() {
        final TierSettings s = TierSettings.fromEnvironment();
        // Keys may also come from llm.properties (the lobby seat); the environment wins when both are set.
        if (s.anthropicApiKey == null || s.anthropicApiKey.isBlank()) {
            s.anthropicApiKey = opts.get("anthropic-api-key");
        }
        if (s.jevApiKey == null || s.jevApiKey.isBlank()) {
            s.jevApiKey = opts.get("jev-api-key");
            s.matchJevProviderToKey();
        }
        if (opts.containsKey("jev-provider")) {
            s.useJevProviderWithKey(TierSettings.JevProvider.parse(opts.get("jev-provider")));
        }
        if (opts.containsKey("jev-base-url")) {
            s.jevBaseUrl = opts.get("jev-base-url");
        }
        if (opts.containsKey("jev-path")) {
            s.jevPath = opts.get("jev-path");
        }
        if (opts.containsKey("jev-model")) {
            s.jevModel = opts.get("jev-model");
        }
        if (opts.containsKey("jev")) {
            s.jevEnabled = !"off".equalsIgnoreCase(opts.get("jev")) && !"false".equalsIgnoreCase(opts.get("jev"));
        }
        if (opts.containsKey("jev-threshold")) {
            s.jevConfidenceThreshold = Double.parseDouble(opts.get("jev-threshold"));
        }
        s.waitForModel = opts.containsKey("wait-for-model") && !"false".equalsIgnoreCase(opts.get("wait-for-model"));
        s.strategistModel = get("strategist-model", s.strategistModel);
        s.strategistEffort = get("strategist-effort", s.strategistEffort);
        if (opts.containsKey("plan-continues")) {
            s.planContinues = isOn(opts.get("plan-continues"));
        }
        s.strategistContinueEffort = get("continue-effort", s.strategistContinueEffort);
        s.reviewerModel = get("reviewer-model", s.reviewerModel);
        s.reviewerEffort = get("reviewer-effort", s.reviewerEffort);
        if (opts.containsKey("first-tier")) {
            for (String pair : opts.get("first-tier").split(",")) {
                final String[] kv = pair.split("=", 2);
                if (kv.length != 2) {
                    throw new IllegalArgumentException("--first-tier wants kind=tier pairs, got '" + pair + "'");
                }
                s.firstTier.put(DecisionKind.valueOf(kv[0].trim().toUpperCase(Locale.ROOT)),
                        Tier.valueOf(kv[1].trim().toUpperCase(Locale.ROOT)));
            }
        }
        if (opts.containsKey("stack-tier")) {
            s.opponentStackTier = Tier.valueOf(opts.get("stack-tier").trim().toUpperCase(Locale.ROOT));
        }
        return s;
    }

    /** Wraps the agent so every prompt and answer is written to {@code <transcript dir>/<tag>.txt}; the agent itself if no transcript was asked for. */
    public DecisionAgent recorded(DecisionAgent base, String tag) throws IOException {
        final Path dir = transcriptDir();
        if (dir == null) {
            return base;
        }
        final String header = base instanceof ModelAgent model
                ? "======== STANDING INSTRUCTIONS (the system prompt of every session) ========\n" + model.systemPrompt() + "\n"
                : "";
        return new RecordingAgent(base, Files.newBufferedWriter(dir.resolve(tag + ".txt"), StandardCharsets.UTF_8), header);
    }

    /** The game log for {@code --log-dir} (shared by every seat naming that directory), or {@link EventLog#OFF}. */
    public EventLog eventLog() {
        if (!has("log-dir")) {
            return EventLog.OFF;
        }
        try {
            return EventLog.to(Path.of(get("log-dir")));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot create the log folder in " + get("log-dir"), e);
        }
    }

    public LlmPlayerConfig playerConfig() {
        final LlmPlayerConfig config = new LlmPlayerConfig();
        if (opts.containsKey("decision-timeout")) {
            config.decisionTimeoutSeconds = Integer.parseInt(opts.get("decision-timeout"));
        }
        if (opts.containsKey("max-log-lines")) {
            config.maxLogLines = Integer.parseInt(opts.get("max-log-lines"));
        }
        if (opts.containsKey("max-consultations")) {
            config.maxConsultationsPerTurn = Integer.parseInt(opts.get("max-consultations"));
        }
        config.strategistXFrom = getInt("strategist-x-from", config.strategistXFrom);
        config.maxRetries = getInt("max-retries", config.maxRetries);
        config.failureRetries = getInt("retries", config.failureRetries);
        if (opts.containsKey("retry-delay")) {
            config.retryBaseDelayMs = Long.parseLong(opts.get("retry-delay"));
        }
        if (opts.containsKey("on-failure")) {
            final String v = opts.get("on-failure").toLowerCase();
            if (!Set.of("ask", "default", "concede").contains(v)) {
                throw new IllegalArgumentException("--on-failure must be ask, default or concede, not " + v);
            }
            config.onFailure = v;
        }
        if (opts.containsKey("plan-decides")) {
            config.planDecides = isOn(opts.get("plan-decides"));
        }
        if (opts.containsKey("response-plans")) {
            config.responsePlans = isOn(opts.get("response-plans"));
        }
        if (opts.containsKey("plans")) {
            config.plans = isOn(opts.get("plans"));
        }
        if (opts.containsKey("wait-for-model") && !"false".equalsIgnoreCase(opts.get("wait-for-model"))) {
            config.decisionTimeoutSeconds = 0; // the models set no deadlines, so neither does the controller
        }
        config.log = eventLog();
        return config;
    }

    private static boolean isOn(String value) {
        return !"off".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value);
    }
}
