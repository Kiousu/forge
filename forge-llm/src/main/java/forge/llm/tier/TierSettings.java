package forge.llm.tier;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

import forge.llm.agent.DecisionKind;

/**
 * Everything a {@link TieredAgent} can be tuned by: keys, endpoints, models, effort, the decider's confidence
 * threshold, per-tier deadlines and which tier each kind of decision goes to first.
 *
 * Keys come from settings or, if unset, from the environment: {@code ANTHROPIC_API_KEY} and {@code JEV_API_KEY}
 * (or {@code TYPESAFE_API_KEY}, or {@code OPENROUTER_API_KEY} for Jev through OpenRouter). A Jev key that is an
 * OpenRouter key chooses OpenRouter by itself.
 */
public final class TierSettings {

    /** Where the decider is served. */
    public enum JevProvider {
        /** TypeSafe's own API. */
        TYPESAFE("https://api.typesafe.ai", "/v1/systemone", "jev-latest"),
        /** The AI/ML API gateway. */
        AIML("https://api.aimlapi.com", "/v1/decisions", "typesafe/jev-1.14"),
        /** OpenRouter's System One endpoint: an OpenRouter API key, no waitlist. */
        OPENROUTER("https://openrouter.ai/api", "/v1/systemone", "typesafe/jev-1.14");

        public final String baseUrl;
        public final String path;
        public final String model;

        JevProvider(String baseUrl, String path, String model) {
            this.baseUrl = baseUrl;
            this.path = path;
            this.model = model;
        }

        public static JevProvider parse(String s) {
            return valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        }
    }

    // ---- Claude ----
    public String anthropicApiKey;
    /** Null = the SDK's default (api.anthropic.com). */
    public String anthropicBaseUrl;
    /** Sonnet by default: it plans well at half the price of Opus ({@code --strategist-model claude-opus-5-5} for Opus). */
    public String strategistModel = "claude-sonnet-5-5";
    /** The strategist plans whole turns: at "high" it thought too little to count the triggers of a turn. */
    public String strategistEffort = "xhigh";
    /** A hard limit on thinking and answer together; at xhigh effort the thinking needs the room. */
    public long strategistMaxTokens = 64_000;
    /** Ask the API to retry a refused strategist request on another model (server-side fallback beta). */
    public boolean strategistFallbacks = true;
    /**
     * Keep the strategist's plan as the start of its conversation for that turn, and put the later decisions of the
     * turn that the fast model is unsure of to that conversation instead of the reviewer. The strategist then answers
     * with the reasoning behind its plan in front of it. In a session with no plan it answers them too, at its own
     * effort: with this on the reviewer is never asked. On by default. Needs a model with per-message effort
     * (Sonnet 5.5, Opus 5.5 and later).
     */
    public boolean planContinues = true;
    /** The effort of those later decisions: the plan is thought through already. */
    public String strategistContinueEffort = "low";
    public String reviewerModel = "claude-haiku-5-5";
    public String reviewerEffort = "low";
    public long reviewerMaxTokens = 4_000;

    // ---- Jev ----
    public boolean jevEnabled = true;
    public String jevApiKey;
    public String jevBaseUrl = JevProvider.TYPESAFE.baseUrl;
    public String jevPath = JevProvider.TYPESAFE.path;
    public String jevModel = JevProvider.TYPESAFE.model;
    /** Below this confidence the decider's answer goes to the reviewer instead. */
    public double jevConfidenceThreshold = 0.8;

    // ---- deadlines ----
    public Duration jevTimeout = Duration.ofSeconds(3);
    public Duration reviewerTimeout = Duration.ofSeconds(20);
    public Duration strategistTimeout = Duration.ofSeconds(300);
    /** No deadlines at all: every tier waits as long as the model takes. */
    public boolean waitForModel;

    // ---- routing ----
    /** The tier each kind of decision is put to first. */
    public final Map<DecisionKind, Tier> firstTier = new EnumMap<>(DecisionKind.class);
    /**
     * Where a priority decision goes when an opponent's spell or ability is on top of the stack. Most of these are
     * a plain pass, so the reviewer takes them first; it passes the ones that matter up to the strategist.
     */
    public Tier opponentStackTier = Tier.REVIEWER;

    public TierSettings() {
        for (DecisionKind k : DecisionKind.values()) {
            firstTier.put(k, Tier.DECIDER);
        }
    }

    /** Defaults, with the keys read from the environment. */
    public static TierSettings fromEnvironment() {
        return from(System::getenv);
    }

    /** As {@link #fromEnvironment()}, with the environment given as a lookup by variable name. */
    static TierSettings from(java.util.function.UnaryOperator<String> env) {
        final TierSettings s = new TierSettings();
        s.anthropicApiKey = env.apply("ANTHROPIC_API_KEY");
        s.jevApiKey = firstNonBlank(env.apply("JEV_API_KEY"), env.apply("TYPESAFE_API_KEY"));
        return s.matchJevProviderToKey();
    }

    /**
     * An OpenRouter key (they start with "sk-or-") is rejected by TypeSafe's own service, so a Jev key of that kind
     * sends Jev's questions to OpenRouter. Call it after the key is set and before a provider the person named is
     * applied, which wins.
     */
    public TierSettings matchJevProviderToKey() {
        if (jevApiKey != null && jevApiKey.trim().startsWith("sk-or-")) {
            useJevProvider(JevProvider.OPENROUTER);
        }
        return this;
    }

    /** As {@link #useJevProvider}, and for OpenRouter the key from {@code OPENROUTER_API_KEY} when no Jev key is set. */
    public TierSettings useJevProviderWithKey(JevProvider p) {
        useJevProvider(p);
        if (p == JevProvider.OPENROUTER && (jevApiKey == null || jevApiKey.isBlank())) {
            jevApiKey = System.getenv("OPENROUTER_API_KEY");
        }
        return this;
    }

    public TierSettings useJevProvider(JevProvider p) {
        jevBaseUrl = p.baseUrl;
        jevPath = p.path;
        jevModel = p.model;
        return this;
    }

    /** True if the decider can be used: enabled and given a key. */
    public boolean jevUsable() {
        return jevEnabled && jevApiKey != null && !jevApiKey.isBlank();
    }

    public Duration timeout(Tier tier) {
        if (waitForModel) {
            return null;
        }
        return switch (tier) {
            case DECIDER -> jevTimeout;
            case REVIEWER -> reviewerTimeout;
            case STRATEGIST -> strategistTimeout;
        };
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
