package forge.llm.tier;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.tinylog.Logger;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;

import forge.llm.action.GameAction;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.ModelAgent;
import forge.llm.agent.PermanentModelException;
import forge.llm.agent.PlanAnswer;
import forge.llm.agent.PlanRequest;
import forge.llm.agent.SummaryRequest;
import forge.llm.prompt.SystemPrompt;

/**
 * Routes each decision between three models.
 * <ul>
 * <li>A priority decision with an opponent's spell or ability on top of the stack goes to the strategist.</li>
 * <li>Every other decision goes to the decider (Jev) first. If the decider is off, cannot express the decision,
 *     fails, misses its deadline or answers below the confidence threshold, the reviewer (Haiku) decides.</li>
 * <li>The reviewer may pass a decision up; the strategist (Sonnet by default) then decides. A reviewer failure also goes up.</li>
 * <li>An answer the game rejected is re-asked one tier higher.</li>
 * </ul>
 * The two Claude tiers keep one conversation per session. Prompts one tier never saw, because another answered
 * them, are held and sent ahead of its next prompt with a note of what was chosen, so each conversation stays
 * complete and only grows at the end. A strategist failure propagates: the controller then lets Forge's AI decide.
 *
 * <p>With {@link TierSettings#planContinues} a plan made at a decision is a turn of the strategist's conversation
 * for that session, and for the rest of the session the strategist takes the reviewer's place: what the decider is
 * unsure of is answered in that conversation, at a lower effort, with the plan's reasoning in front of the model.</p>
 */
public final class TieredAgent implements ModelAgent {

    static final String ANSWER_RULES = """

            HOW TO ANSWER (this replaces the answer format above)
            Answer with the JSON object the response format asks for: "ids" holds the ids you choose (one id for a
            priority decision, where 0 passes; any number, or none, for attacks and blocks; as many as the headline
            says for a choice), and "reason" gives your reason in one sentence. The reason is saved as your memory.
            Some prompts begin with earlier decisions of this session that another model answered; read them as
            what happened.
            The memory may hold a game plan and a plan for this turn, written by the strategist. Follow them
            unless the board has changed in a way they did not expect; then play what the position needs.
            """;

    static final String REVIEWER_RULES = """

            YOUR ROLE
            A fast decision model handles routine decisions; you get the ones it was unsure of. A stronger player is
            available: set "escalate" to true, with empty "ids", when the decision is beyond a quick read - a stack
            fight, a combat that could decide the game, a turn whose sequencing matters a lot. Otherwise answer it
            yourself and set "escalate" to false.
            """;

    static final String STRATEGIST_RULES = """

            YOUR ROLE
            You are the strongest player on this seat. Faster models handle routine decisions and hand you stack
            responses, hard decisions and anything they were unsure of. Play to win.
            """;

    static final String SUMMARY_INSTRUCTIONS = """
            You are the memory of a Magic: The Gathering player. You are given notes about what the player did, with
            the reasons. Compress them into at most 120 words of plain text that the player can read at the start
            of a later turn: the plan being followed, what the opponent has and seems to be doing, cards being
            held back and why, and anything to remember.

            The notes end with the player's hand as it is. Name as held
            only the cards the notes list as your hand:
            a card that was revealed, searched for or looked at is held only if it is in that list.
            When you mention a card, give its name and what happened with it in this game;
            do not restate what it does.
            The notes hold no card text, and the player reads each card's own text on the board.

            Reply with the summary only - no actions, no preamble.
            """;

    static final String GAME_PLAN_INSTRUCTIONS = """
            You are the strategist of a Magic: The Gathering player, at the start of a game. Read the decklist, the
            opening position and what is known about the opponents, then write the game plan that faster models will
            follow for routine decisions. Cover: what this deck is trying to do and how it wins; whether to be the
            beatdown or the control in this matchup; which cards matter most and should be protected, held or
            saved for a key moment; what the opponents are likely to do and which of their threats must be answered;
            how to use the mana in the early turns. Be concrete: name cards. At most 150 words of plain text, no
            headings, no preamble.
            """;

    /** Added to the strategist's rules when its plans are turns of its conversations ({@link TierSettings#planContinues}). */
    static final String CONTINUES_RULES = """

            PLANS IN THIS CONVERSATION
            A conversation covers one turn of the game. Some prompts ask you for a plan and give the instructions for
            it. Where those say that you see the board only now, read instead: you are asked again, in this
            conversation, at the later decisions of the turn that a fast model was not sure of. That fast model sees
            the plan's text and none of your reasoning, so the plan must still be complete.
            Every answer is the JSON object the response format asks for. "plan" holds the plan when a prompt asks
            for one, and is an empty string at every other decision. At those decisions, answer from the plan and the
            reasoning you already have in this conversation: work a decision through again only where the board has
            changed in a way the plan did not expect.
            """;

    /** Added to a plan's instructions when the plan is made at a decision the strategist answers with it. */
    static final String PLAN_DECIDES_RULES = """

            THE DECISION IN FRONT OF THE PLAYER
            The situation ends with the decision the player faces now and its numbered options. You answer it along
            with the plan. Answer with the JSON object the response format asks for: "plan" holds the plan described
            above, as plain text; "reason" says in one sentence why you choose what you choose at that decision;
            "ids" holds the ids of the options you choose for it (one id for a priority decision, where 0 passes;
            any number, or none, for attacks and blocks; as many as the headline says for a choice).
            Your choice is played as you give it, and the faster models take the turn on from there with your plan.
            """;

    static final String RESPONSE_PLAN_INSTRUCTIONS = """
            You are the strategist of a Magic: The Gathering player. It is another player's turn, and the player has
            its first chance in this turn to respond: the situation ends with that decision and its options. Read the
            game plan, the memory, the recent events and the board, then write the plan for the rest of this turn.
            Faster models carry it out, one decision at a time, and they see the real stack at each decision; you
            see it only now.

            Say what the opponent is doing this turn and what it could do next with what is on the table. Say which
            of its spells or abilities must not resolve, and what the player answers each with and at what cost;
            which may resolve; which of the player's own instant-speed actions to take and when (in response, or
            when the turn ends); what to hold back. If an answer is needed and is not in hand but can be found now
            (cards to draw, a search), say how. Give the answer to the decision in front of the player first.

            Be concrete: name cards and players. At most 150 words of plain text, no headings, no preamble.
            """;

    static final String TURN_PLAN_INSTRUCTIONS = """
            You are the strategist of a Magic: The Gathering player, at the player's first decision of the turn. The
            situation says which step it is: before the first main phase the card for this turn may not be drawn yet,
            and you are asked again once it is. Read the game plan, the memory and the board, then write the plan for
            this turn. Faster models carry it out,
            one decision at a time, and they see the real board at each decision; you see it only now.

            Before you write, work the turn through one event at a time: each land that enters, each spell cast and
            each trigger, in order, with the board as it stands after each. Count every trigger on its own: a land
            that fetches another land is two lands entering, and an ability that triggers for each of them triggers
            twice. Work through the other lines you could take in the same way, and choose the strongest.

            The plan gives the steps in order: the land to play, the spells and abilities to use. With each step,
            give the reason it comes at that point (what it sets up, which trigger it is for), so that the models
            can go on correctly if a step turns out differently. Say what mana or cards to hold back for the
            opponents' turns and why, and what would make you change the plan.

            Do not fix the attack on sizes you predict. Give it as conditions the models check when attackers are
            declared: which creatures attack and at whom if what is true then, and which stay home for what reason
            (for example: every creature that cannot be blocked at a loss attacks if the opponent has no untapped
            creature; one stays home if the swing back would otherwise kill you). Where you state a size or an
            amount of damage, say that it is your estimate and that the board decides.

            Be concrete: name cards and players. At most 250 words of plain text, no headings, no preamble.
            """;

    /** What the Claude tiers of one session have not seen yet. */
    private static final class Route {
        final Map<Tier, StringBuilder> unseen = new EnumMap<>(Tier.class);
        Tier lastTier;
        /** The strategist made a plan in this session's conversation: it takes the reviewer's place from then on. */
        boolean planned;
        /** That plan was made just now, at a decision the agent has not been asked or told about yet. */
        boolean planJustMade;

        Route() {
            unseen.put(Tier.REVIEWER, new StringBuilder());
            unseen.put(Tier.STRATEGIST, new StringBuilder());
        }
    }

    private final TierSettings settings;
    private final JevDecider decider;
    private final ClaudeTier reviewer;
    private final ClaudeTier strategist;
    private final AnthropicClient ownedClient;
    private final TierStats stats = new TierStats();
    private final Map<String, Route> routes = new ConcurrentHashMap<>();

    /** A tiered agent on the real APIs, as {@code settings} describe them. */
    public static TieredAgent create(TierSettings settings) {
        if (settings.anthropicApiKey == null || settings.anthropicApiKey.isBlank()) {
            throw new IllegalStateException("no Anthropic API key: set ANTHROPIC_API_KEY or enter one in the LLM player settings");
        }
        final AnthropicOkHttpClient.Builder b = AnthropicOkHttpClient.builder().apiKey(settings.anthropicApiKey)
                .maxRetries(0); // the controller tries again itself; a second try in here would outlast its time limit
        if (settings.anthropicBaseUrl != null && !settings.anthropicBaseUrl.isBlank()) {
            b.baseUrl(settings.anthropicBaseUrl);
        }
        final AnthropicClient client = b.build();
        final JevDecider decider = settings.jevUsable()
                ? new JevDecider(new JevClient(settings.jevBaseUrl, settings.jevPath, settings.jevApiKey, settings.jevModel))
                : null;
        return new TieredAgent(settings, decider, client, true);
    }

    /** For tests: the given decider (null = none) and Anthropic client, which this agent does not close. */
    public TieredAgent(TierSettings settings, JevDecider decider, AnthropicClient client) {
        this(settings, decider, client, false);
    }

    private TieredAgent(TierSettings settings, JevDecider decider, AnthropicClient client, boolean ownsClient) {
        this.settings = settings;
        this.decider = decider;
        this.reviewer = new ClaudeTier(client, settings.reviewerModel, settings.reviewerEffort, settings.reviewerMaxTokens,
                false, true, SystemPrompt.TEXT + ANSWER_RULES + REVIEWER_RULES);
        this.strategist = new ClaudeTier(client, settings.strategistModel, settings.strategistEffort,
                settings.strategistMaxTokens, settings.strategistFallbacks, false, strategistPrompt(settings), settings.planContinues);
        this.ownedClient = ownsClient ? client : null;
    }

    private volatile forge.llm.log.EventLog log = forge.llm.log.EventLog.OFF;

    /** Logs every model call (tier, model, time, tokens, cost, what it was shown) to {@code log}. */
    public void log(forge.llm.log.EventLog log) {
        this.log = log == null ? forge.llm.log.EventLog.OFF : log;
    }

    private void logCall(String session, Tier tier, String model, long startedAt, ClaudeTier.Usage u, Object... more) {
        if (!log.isOn()) {
            return;
        }
        final java.util.Map<String, Object> f = new java.util.LinkedHashMap<>();
        f.put("session", session);
        f.put("tier", name(tier));
        f.put("model", model);
        f.put("ms", System.currentTimeMillis() - startedAt);
        if (u != null) {
            f.put("tokensIn", u.input());
            f.put("tokensOut", u.output());
            f.put("cacheRead", u.cacheRead());
            f.put("cacheWrite", u.cacheWrite());
            final Pricing p = Pricing.of(model);
            if (p != null) {
                f.put("costUsd", p.cost(u.input(), u.output(), u.cacheRead(), u.cacheWrite()));
            }
        }
        for (int i = 0; i + 1 < more.length; i += 2) {
            f.put(String.valueOf(more[i]), more[i + 1]);
        }
        log.write("model-call", seatOf(session), f);
    }

    /** Session keys start with the player's name ("Alice-T3-own"). */
    private static String seatOf(String session) {
        if (session == null) {
            return null;
        }
        final int t = session.lastIndexOf("-T");
        return t > 0 ? session.substring(0, t) : session;
    }

    public TierSettings settings() {
        return settings;
    }

    public TierStats stats() {
        return stats;
    }

    @Override
    public int contextTokens() {
        return 1_000_000;
    }

    @Override
    public String systemPrompt() {
        return strategistPrompt(settings);
    }

    private static String strategistPrompt(TierSettings settings) {
        return SystemPrompt.TEXT + ANSWER_RULES + STRATEGIST_RULES + (settings.planContinues ? CONTINUES_RULES : "");
    }

    @Override
    public AgentChoice decide(AgentRequest request) {
        final Route route = routes.computeIfAbsent(request.sessionKey(), k -> new Route());
        synchronized (route) {
            if (request.newSession() && !route.planJustMade) {
                reset(request.sessionKey(), route);
            }
            route.planJustMade = false;
            Tier tier = firstTier(request, route);
            final Set<Tier> saw = EnumSet.noneOf(Tier.class);
            String note = null;

            if (tier == Tier.STRATEGIST && request.context().strategistFirst()) {
                // a decision the controller sends straight to the strategist; if it cannot be reached, the reviewer decides
                try {
                    return askStrategist(request, route, saw, null, null);
                } catch (RuntimeException e) {
                    Logger.warn("tiered agent: the strategist failed on a decision sent straight to it ({}); asking the reviewer", e.toString());
                    note = "The strategist could not be reached for this decision, so you decide it.";
                    tier = Tier.REVIEWER;
                }
            }
            if (tier == Tier.DECIDER) {
                final DeciderOutcome d = tryDecider(request);
                if (d.choice() != null) {
                    return finish(request, route, Tier.DECIDER, d.choice(), saw);
                }
                note = d.note();
                tier = Tier.REVIEWER;
            }
            if (tier == Tier.REVIEWER && settings.planContinues && route.planned) {
                // the strategist planned this turn in this conversation: it answers there, in the reviewer's place
                try {
                    final AgentChoice choice = askStrategist(request, route, saw, note, settings.strategistContinueEffort);
                    stats.continued.incrementAndGet();
                    return choice;
                } catch (RuntimeException e) {
                    Logger.warn("tiered agent: the strategist failed on a decision of its planned turn ({}); asking the reviewer", e.toString());
                    final String unreachable = "The strategist could not be reached for this decision, so you decide it.";
                    note = note == null || note.isBlank() ? unreachable : note + "\n" + unreachable;
                }
            }
            if (tier == Tier.REVIEWER) {
                final String text = pending(route, Tier.REVIEWER) + withNote(request.prompt(), note);
                final long reviewerAt = System.currentTimeMillis();
                try {
                    final ClaudeTier.Reply reply = reviewer.decide(request.sessionKey(), text, settings.timeout(Tier.REVIEWER));
                    count(Tier.REVIEWER, reviewer);
                    logCall(request.sessionKey(), Tier.REVIEWER, settings.reviewerModel, reviewerAt, reviewer.lastUsage(),
                            "outcome", reply.escalate() ? "passed up to the strategist" : "answered", "ids", reply.ids(),
                            "reason", reply.reason(), "shown", text);
                    route.unseen.get(Tier.REVIEWER).setLength(0);
                    saw.add(Tier.REVIEWER);
                    if (!reply.escalate()) {
                        return finish(request, route, Tier.REVIEWER, AgentChoice.of(reply.ids(), reply.reason()), saw);
                    }
                    stats.escalations.incrementAndGet();
                    note = "The reviewer passed this decision to you" + (reply.reason().isBlank() ? "." : ": " + reply.reason());
                } catch (RuntimeException e) {
                    stats.failures.get(Tier.REVIEWER).incrementAndGet();
                    logCall(request.sessionKey(), Tier.REVIEWER, settings.reviewerModel, reviewerAt, null,
                            "outcome", "failed", "error", String.valueOf(e), "shown", text);
                    Logger.warn("tiered agent: the reviewer failed ({}); asking the strategist", e.toString());
                }
                tier = Tier.STRATEGIST;
            }
            return askStrategist(request, route, saw, note, null);
        }
    }

    /**
     * The strategist's answer; a failure is counted, logged and thrown.
     *
     * @param effort the effort of this answer when it is not the strategist's own: a decision of a turn it has planned
     */
    private AgentChoice askStrategist(AgentRequest request, Route route, Set<Tier> saw, String note, String effort) {
        final String text = pending(route, Tier.STRATEGIST) + withNote(request.prompt(), note);
        final ClaudeTier.Reply reply;
        final long strategistAt = System.currentTimeMillis();
        try {
            reply = strategist.decide(request.sessionKey(), text, settings.timeout(Tier.STRATEGIST), effort);
        } catch (RuntimeException e) {
            stats.failures.get(Tier.STRATEGIST).incrementAndGet();
            logCall(request.sessionKey(), Tier.STRATEGIST, settings.strategistModel, strategistAt, null,
                    "outcome", "failed", "error", String.valueOf(e), "shown", text);
            throw permanent(e) ? new PermanentModelException(String.valueOf(e.getMessage()), e) : e;
        }
        count(Tier.STRATEGIST, strategist);
        logCall(request.sessionKey(), Tier.STRATEGIST, settings.strategistModel, strategistAt, strategist.lastUsage(),
                "outcome", effort == null ? "answered" : "answered in the conversation of its plan", "ids", reply.ids(),
                "reason", reply.reason(), "effort", effort == null ? settings.strategistEffort : effort, "shown", text);
        route.unseen.get(Tier.STRATEGIST).setLength(0);
        saw.add(Tier.STRATEGIST);
        return finish(request, route, Tier.STRATEGIST, AgentChoice.of(reply.ids(), reply.reason()), saw);
    }

    /** The decider's answer if it stands, else a note for the tier that decides instead. */
    /**
     * True for a failure that sending the same request again cannot fix: the key or the request was rejected, the
     * model does not exist, or the reply was cut off at the output limit.
     */
    static boolean permanent(RuntimeException e) {
        return e instanceof com.anthropic.errors.BadRequestException
                || e instanceof com.anthropic.errors.UnauthorizedException
                || e instanceof com.anthropic.errors.PermissionDeniedException
                || e instanceof com.anthropic.errors.NotFoundException
                || e instanceof com.anthropic.errors.UnprocessableEntityException
                || e instanceof ClaudeTier.OutOfTokensException;
    }

    private record DeciderOutcome(AgentChoice choice, String note) { }

    private DeciderOutcome tryDecider(AgentRequest request) {
        final long deciderAt = System.currentTimeMillis();
        try {
            final String state = snapshot(request);
            final JevDecider.Decision d = decider.decide(request, state, settings.timeout(Tier.DECIDER));
            stats.inputTokens.get(Tier.DECIDER).addAndGet(d.inputTokens());
            final int picked = d.choice().actionIds().size();
            final boolean stands = d.confidence() >= settings.jevConfidenceThreshold && picked >= request.minPicks() && picked <= request.maxPicks();
            logCall(request.sessionKey(), Tier.DECIDER, settings.jevModel, deciderAt, null, "tokensIn", d.inputTokens(),
                    "costUsd", Double.isNaN(d.costUsd()) ? null : d.costUsd(), "confidence", d.confidence(),
                    "ids", d.choice().actionIds(), "outcome", stands ? "answered" : "unsure: passed to the reviewer",
                    "shown", decider.lastRequestBody());
            if (!Double.isNaN(d.costUsd())) {
                stats.reportedDeciderMicroUsd.addAndGet(Math.round(d.costUsd() * 1_000_000));
            }
            final int n = d.choice().actionIds().size();
            if (d.confidence() >= settings.jevConfidenceThreshold && n >= request.minPicks() && n <= request.maxPicks()) {
                return new DeciderOutcome(d.choice(), null);
            }
            stats.lowConfidence.incrementAndGet();
            return new DeciderOutcome(null, String.format(Locale.ROOT, "(A fast model leaned towards %s but was unsure, confidence %.2f.)",
                    describe(request, d.choice().actionIds()), d.confidence()));
        } catch (JevDecider.Unexpressible e) {
            stats.unexpressible.incrementAndGet();
            logCall(request.sessionKey(), Tier.DECIDER, settings.jevModel, deciderAt, null,
                    "outcome", "not asked: its question types cannot express this decision", "why", e.getMessage());
            return new DeciderOutcome(null, "");
        } catch (RuntimeException e) {
            stats.failures.get(Tier.DECIDER).incrementAndGet();
            logCall(request.sessionKey(), Tier.DECIDER, settings.jevModel, deciderAt, null, "outcome", "failed",
                    "error", String.valueOf(e), "shown", decider.lastRequestBody());
            Logger.warn("tiered agent: the decider failed ({}); asking the reviewer", e.toString());
            return new DeciderOutcome(null, "");
        }
    }

    private Tier firstTier(AgentRequest request, Route route) {
        Tier tier;
        if (request.context().strategistFirst()) {
            tier = Tier.STRATEGIST;
        } else if (request.context().attempt() > 0) {
            stats.retries.incrementAndGet();
            tier = route.lastTier == null ? Tier.REVIEWER : route.lastTier.above();
        } else if (request.kind() == DecisionKind.PRIORITY && request.context().opponentItemOnStack()) {
            stats.stackResponses.incrementAndGet();
            tier = settings.opponentStackTier;
        } else {
            tier = settings.firstTier.getOrDefault(request.kind(), Tier.DECIDER);
        }
        if (tier == Tier.DECIDER && decider == null) {
            tier = Tier.REVIEWER;
        }
        return tier;
    }

    private AgentChoice finish(AgentRequest request, Route route, Tier by, AgentChoice choice, Set<Tier> saw) {
        stats.answered.get(by).incrementAndGet();
        route.lastTier = by;
        final String outcome = "[" + name(by) + " chose " + describe(request, choice.actionIds()) + ".]";
        for (Tier t : List.of(Tier.REVIEWER, Tier.STRATEGIST)) {
            if (t == by) {
                continue;
            }
            final StringBuilder sb = route.unseen.get(t);
            if (!saw.contains(t)) {
                sb.append(request.prompt()).append("\n\n");
            }
            sb.append(outcome).append("\n\n---\n\n");
        }
        return choice;
    }

    private void reset(String sessionKey, Route route) {
        route.unseen.values().forEach(sb -> sb.setLength(0));
        route.lastTier = null;
        route.planned = false;
        route.planJustMade = false;
        reviewer.endSession(sessionKey);
        strategist.endSession(sessionKey);
    }

    private static String pending(Route route, Tier tier) {
        final StringBuilder sb = route.unseen.get(tier);
        return sb.length() == 0 ? "" : "# EARLIER DECISIONS OF THIS SESSION, ANSWERED BY ANOTHER MODEL\n\n" + sb
                + "# NOW YOUR DECISION\n\n";
    }

    private static String withNote(String prompt, String note) {
        return note == null || note.isBlank() ? prompt : prompt + "\n\n" + note;
    }

    private static String snapshot(AgentRequest request) {
        final String s = request.context().snapshot() == null ? null : request.context().snapshot().get();
        return s == null || s.isBlank() ? request.prompt() : s;
    }

    private static String describe(AgentRequest request, List<Integer> ids) {
        if (ids.isEmpty()) {
            return "nothing";
        }
        final List<String> parts = new ArrayList<>();
        for (int id : ids) {
            String d = "[" + id + "]";
            for (GameAction a : request.options()) {
                if (a.id() == id) {
                    d = a.toPromptLine();
                    break;
                }
            }
            parts.add(d);
        }
        return String.join("; ", parts);
    }

    private static String name(Tier t) {
        return switch (t) {
            case DECIDER -> "The fast model";
            case REVIEWER -> "The reviewer";
            case STRATEGIST -> "The strategist";
        };
    }

    private void count(Tier tier, ClaudeTier model) {
        final ClaudeTier.Usage u = model.lastUsage();
        stats.inputTokens.get(tier).addAndGet(u.input());
        stats.outputTokens.get(tier).addAndGet(u.output());
        stats.cacheReadTokens.get(tier).addAndGet(u.cacheRead());
        stats.cacheWriteTokens.get(tier).addAndGet(u.cacheWrite());
    }

    @Override
    public String summarize(SummaryRequest request) {
        final StringBuilder prompt = new StringBuilder();
        if (request.priorSummary() != null && !request.priorSummary().isBlank()) {
            prompt.append("Earlier summary (keep what is still relevant):\n").append(request.priorSummary()).append("\n\n");
        }
        prompt.append(request.kind() == SummaryRequest.Kind.TURN ? "Notes about the turn just finished:\n"
                : "Notes about what you did at instant speed during the opponents' turns:\n");
        prompt.append(request.transcript() == null ? "" : request.transcript());
        final long at = System.currentTimeMillis();
        final String out = reviewer.complete(SUMMARY_INSTRUCTIONS, prompt.toString(), settings.timeout(Tier.REVIEWER));
        count(Tier.REVIEWER, reviewer);
        logCall(request.playerName() + "-T", Tier.REVIEWER, settings.reviewerModel, at, reviewer.lastUsage(),
                "purpose", "summary of " + (request.kind() == SummaryRequest.Kind.TURN ? "the turn" : "the opponents' turns"),
                "shown", prompt.toString(), "summary", out);
        stats.summaries.incrementAndGet();
        return out;
    }

    /** Plans come from the strategist, with no session history: each is made from a self-contained situation. */
    @Override
    public String plan(PlanRequest request) {
        final String prompt = planPrompt(request);
        final String purpose = purposeOf(request);
        final String out;
        final long at = System.currentTimeMillis();
        try {
            out = strategist.complete(planInstructions(request), prompt, settings.timeout(Tier.STRATEGIST));
        } catch (RuntimeException e) {
            stats.failures.get(Tier.STRATEGIST).incrementAndGet();
            logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, null,
                    "purpose", purpose, "outcome", "failed", "error", String.valueOf(e));
            throw e;
        }
        count(Tier.STRATEGIST, strategist);
        logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, strategist.lastUsage(),
                "purpose", purpose, "shown", prompt, "plan", out);
        stats.plans.incrementAndGet();
        return out;
    }

    /**
     * A plan made at a decision: the strategist has the decision and its options in front of it while it plans, so it
     * answers the decision in the same call. A plan asked for without a decision is made as {@link #plan} makes it.
     */
    @Override
    public PlanAnswer planAndDecide(PlanRequest request) {
        if (request.decision() == null) {
            return new PlanAnswer(plan(request), null);
        }
        if (settings.planContinues && request.decision().sessionKey() != null) {
            return planInConversation(request);
        }
        final String prompt = planPrompt(request) + " Then answer the decision the situation ends with.";
        final String purpose = purposeOf(request);
        final com.google.gson.JsonObject out;
        final long at = System.currentTimeMillis();
        try {
            out = strategist.completeJson(planInstructions(request) + PLAN_DECIDES_RULES, prompt, ClaudeTier.planAnswerSchema(),
                    settings.timeout(Tier.STRATEGIST));
        } catch (RuntimeException e) {
            stats.failures.get(Tier.STRATEGIST).incrementAndGet();
            logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, null,
                    "purpose", purpose, "outcome", "failed", "error", String.valueOf(e));
            throw e;
        }
        final String plan = out.has("plan") && out.get("plan").isJsonPrimitive() ? out.get("plan").getAsString().trim() : "";
        final ClaudeTier.Reply reply = ClaudeTier.parse(out.toString());
        count(Tier.STRATEGIST, strategist);
        logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, strategist.lastUsage(),
                "purpose", purpose, "shown", prompt, "plan", plan, "ids", reply.ids(), "reason", reply.reason());
        stats.plans.incrementAndGet();
        return new PlanAnswer(plan, AgentChoice.of(reply.ids(), reply.reason()));
    }

    /**
     * The plan as a turn of the strategist's conversation for the session of the decision it is made at: the
     * instructions for the plan come with the prompt, and the request and the whole reply stay in the conversation, so
     * that the later decisions of the session are answered with the plan's reasoning in view.
     */
    private PlanAnswer planInConversation(PlanRequest request) {
        final String key = request.decision().sessionKey();
        final Route route = routes.computeIfAbsent(key, k -> new Route());
        synchronized (route) {
            if (request.decision().newSession()) {
                reset(key, route);
            }
            final String purpose = purposeOf(request);
            final String text = pending(route, Tier.STRATEGIST) + "# A PLAN IS ASKED FOR\n\n" + planInstructions(request)
                    + PLAN_DECIDES_RULES + "\n" + planPrompt(request) + " Then answer the decision the situation ends with.";
            final ClaudeTier.Reply reply;
            final long at = System.currentTimeMillis();
            try {
                reply = strategist.decide(key, text, settings.timeout(Tier.STRATEGIST));
            } catch (RuntimeException e) {
                stats.failures.get(Tier.STRATEGIST).incrementAndGet();
                logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, null,
                        "purpose", purpose, "outcome", "failed", "error", String.valueOf(e), "conversation", key);
                throw e;
            }
            route.unseen.get(Tier.STRATEGIST).setLength(0);
            route.planned = true;
            route.planJustMade = true;
            count(Tier.STRATEGIST, strategist);
            logCall(request.playerName() + "-T", Tier.STRATEGIST, settings.strategistModel, at, strategist.lastUsage(),
                    "purpose", purpose, "shown", text, "plan", reply.plan(), "ids", reply.ids(), "reason", reply.reason(),
                    "conversation", key);
            stats.plans.incrementAndGet();
            return new PlanAnswer(reply.plan(), AgentChoice.of(reply.ids(), reply.reason()));
        }
    }

    /**
     * The seat played the strategist's answer that came with a plan. A plan made as a call of its own keeps no
     * conversation, so neither Claude tier has seen this decision: its prompt and what was chosen go ahead of each
     * tier's next prompt. A plan made in the strategist's conversation is there with its answer already.
     */
    @Override
    public void noteDecided(AgentRequest request, AgentChoice choice) {
        final Route route = routes.computeIfAbsent(request.sessionKey(), k -> new Route());
        synchronized (route) {
            final boolean inConversation = route.planJustMade;
            if (request.newSession() && !inConversation) {
                reset(request.sessionKey(), route);
            }
            route.planJustMade = false;
            route.lastTier = Tier.STRATEGIST;
            final String outcome = "[" + name(Tier.STRATEGIST) + " chose " + describe(request, choice.actionIds())
                    + " when it made the plan.]";
            for (Tier t : List.of(Tier.REVIEWER, Tier.STRATEGIST)) {
                if (t == Tier.STRATEGIST && inConversation) {
                    continue;
                }
                route.unseen.get(t).append(request.prompt()).append("\n\n").append(outcome).append("\n\n---\n\n");
            }
            stats.answered.get(Tier.STRATEGIST).incrementAndGet();
            logCall(request.sessionKey(), Tier.STRATEGIST, settings.strategistModel, System.currentTimeMillis(), null,
                    "outcome", "answered with its plan", "ids", choice.actionIds(), "reason", choice.reasoning());
        }
    }

    private static String purposeOf(PlanRequest request) {
        return request.kind().name().toLowerCase(Locale.ROOT) + " plan";
    }

    private static String planInstructions(PlanRequest request) {
        return switch (request.kind()) {
            case GAME -> GAME_PLAN_INSTRUCTIONS;
            case TURN -> TURN_PLAN_INSTRUCTIONS;
            case RESPONSE -> RESPONSE_PLAN_INSTRUCTIONS;
        };
    }

    private static String planPrompt(PlanRequest request) {
        final StringBuilder prompt = new StringBuilder();
        if (request.kind() != PlanRequest.Kind.GAME) {
            prompt.append("# GAME PLAN\n").append(blankAs(request.priorPlan(), "(none)")).append("\n\n");
        }
        prompt.append(request.situation() == null ? "" : request.situation());
        prompt.append(switch (request.kind()) {
            case GAME -> "\n\nWrite the game plan.";
            case TURN -> "\n\nWrite the plan for turn " + request.turn() + ".";
            case RESPONSE -> "\n\nWrite the plan for the rest of this turn (turn " + request.turn() + ", another player's).";
        });
        return prompt.toString();
    }

    private static String blankAs(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    @Override
    public void endSession(String sessionKey) {
        routes.remove(sessionKey);
        reviewer.endSession(sessionKey);
        strategist.endSession(sessionKey);
    }

    @Override
    public void close() {
        Logger.info("tiered agent statistics:\n{}", stats);
        if (ownedClient != null) {
            ownedClient.close();
        }
    }
}
