package forge.llm;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.player.RegisteredPlayer;
import forge.llm.action.GameAction;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.PlanRequest;
import forge.llm.agent.stub.PassOnlyStubAgent;
import forge.llm.control.FailureResolver;
import forge.llm.control.LlmPlayerConfig;
import forge.llm.control.LlmStats;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.log.EventLog;
import forge.llm.run.GameLauncher;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.util.MyRandom;

/**
 * Plays complete games with the real engine: an LLM-controlled seat (driven by stub agents) against the
 * built-in AI. These guard the properties that matter for the integration: the offered actions are really
 * executable, a broken agent can never wedge a game, and the memory lifecycle reaches the agent.
 *
 * Needs the Forge resource files, so it must run with the working directory next to forge-gui.
 */
public class LlmGameIntegrationTest {

    /**
     * A player configuration for tests: a failed model call is tried again without waiting, and with nobody to ask,
     * the fixed default is used (a test of asking the person installs its own resolver).
     */
    static LlmPlayerConfig testConfig() {
        final LlmPlayerConfig cfg = new LlmPlayerConfig();
        cfg.retryBaseDelayMs = 0;
        cfg.failureRetries = 2;
        cfg.onFailure = "default";
        return cfg;
    }
    private static final String PRECONS = "../forge-gui/res/quest/precons/";
    private static final String[][] DECK_PAIRS = {
            {"Aerodoom.dck", "Air Forces.dck"},
            {"Bait and Bludgeon.dck", "Spirit Gale.dck"},
    };
    private static final int TIMEOUT_SECONDS = 180;

    @BeforeClass
    public void initializeForge() {
        ForgeForTests.initialize();
    }

    private record Played(Game game, LlmStats stats, GameLauncher.Result result) {
    }

    private Played play(DecisionAgent agent, LlmPlayerConfig cfg, String[] decks, long seed) {
        MyRandom.setRandom(new java.util.Random(seed));
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + decks[0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + decks[1]));
        assertNotNull(d1, decks[0]);
        assertNotNull(d2, decks[1]);
        LobbyPlayerLlm llm = new LobbyPlayerLlm("LLM", agent, cfg);
        List<RegisteredPlayer> players = List.of(
                new RegisteredPlayer(d1).setPlayer(llm),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)));
        GameLauncher.Result result = GameLauncher.play(GameLauncher.newMatch(players), TIMEOUT_SECONDS);
        assertFalse(result.timedOut(), "game hit the " + TIMEOUT_SECONDS + "s limit - the LLM seat probably wedged it");
        assertTrue(result.game().isGameOver());
        return new Played(result.game(), llm.stats(), result);
    }

    @Test
    public void offeredActionsAreAlwaysExecutableAndNeverNeedTheAiFallback() {
        for (String[] decks : DECK_PAIRS) {
            AuditingAgent agent = new AuditingAgent();
            Played p = play(agent, testConfig(), decks, 7);
            String ctx = decks[0] + " vs " + decks[1] + ": " + p.stats();
            assertTrue(p.stats().consultations.get() > 0, ctx);
            assertEquals(p.stats().failedExecutions.get(), 0, "an offered action failed to execute - " + ctx);
            assertEquals(p.stats().invalidAnswers.get(), 0, ctx);
            assertEquals(p.stats().defaults.get(), 0, ctx);
        }
    }

    /**
     * The heuristic stub never activates abilities or aims at its own permanents; this agent does anything it
     * is offered. Every offered action must really play (engine refusals are detected by checking that
     * something actually changed), whatever the agent picks, across several boards.
     */
    @Test
    public void whateverTheAgentPicksFromTheOfferedActionsTheEnginePlaysIt() {
        for (String[] decks : DECK_PAIRS) {
            for (long seed = 1; seed <= 3; seed++) {
                Played p = play(new ChaosAgent(seed), testConfig(), decks, 100 + seed);
                String ctx = decks[0] + " vs " + decks[1] + " seed " + seed + ": " + p.stats();
                assertTrue(p.stats().consultations.get() > 0, ctx);
                assertEquals(p.stats().failedExecutions.get(), 0, "an offered action could not be played - " + ctx);
                assertEquals(p.stats().invalidAnswers.get(), 0, ctx);
                assertEquals(p.stats().defaults.get(), 0, ctx);
            }
        }
    }

    @Test
    public void agentIsNeverAskedWhenNothingButPassingIsPossible() {
        AuditingAgent agent = new AuditingAgent();
        Played p = play(agent, testConfig(), DECK_PAIRS[0], 11);
        assertTrue(p.stats().autoPassedNoActions.get() > 0, "expected many windows with nothing to do: " + p.stats());
        for (AgentRequest r : agent.requests) {
            if (r.kind() == DecisionKind.PRIORITY) {
                assertTrue(AuditingAgent.hasRealOption(r), "PRIORITY request with only a pass option: " + r.prompt());
                assertEquals(r.options().get(0).type(), GameAction.Type.PASS);
                assertEquals(r.options().get(0).id(), 0);
            } else {
                assertFalse(r.options().isEmpty(), "ATTACK/BLOCK request without options");
            }
        }
    }

    /**
     * A plan is made from everything the seat knows: the whole match log, where the fast model's snapshot keeps to
     * the most recent lines, and the cards left in the seat's library, which the snapshot leaves out.
     */
    @Test
    public void aPlanIsMadeFromTheWholeMatchLogAndTheFastModelsSnapshotFromTheRecentLines() {
        AuditingAgent agent = new AuditingAgent();
        final Played played = play(agent, testConfig(), DECK_PAIRS[0], 3);
        assertTrue(agent.snapshots.stream().allMatch(s -> s.contains("# RECENT EVENTS")), "the snapshot keeps to recent events");
        final String heading = "# MATCH LOG (everything that has happened so far)\n";
        for (PlanRequest r : agent.planRequests) {
            assertTrue(r.situation().contains(heading), r.situation());
            assertFalse(r.situation().contains("# RECENT EVENTS"), r.situation());
            assertFalse(r.situation().contains("earlier log lines omitted"), r.situation());
        }
        final List<PlanRequest> later = agent.planRequests.stream().filter(r -> r.kind() != PlanRequest.Kind.GAME).toList();
        assertFalse(later.isEmpty(), "expected turn plans");
        for (PlanRequest r : later) {
            assertTrue(r.situation().contains("## Cards still in your library"), r.situation());
            assertTrue(r.situation().contains("# DECISION"), "a plan made at a decision still ends with it: " + r.situation());
        }
        // the last plan of the game: its log goes back to the first line, far more than the snapshot's share
        final String last = later.get(later.size() - 1).situation();
        final String log = last.substring(last.indexOf(heading) + heading.length(), last.indexOf("\n# ", last.indexOf(heading) + heading.length()));
        assertTrue(log.lines().count() > forge.llm.prompt.PromptBuilder.COMPACT_LOG_LINES,
                "the game must be long enough for a snapshot's log to be cut: " + log.lines().count() + " lines");
        assertTrue(log.startsWith(forge.llm.state.MatchLogView.since(played.game(), 0).get(0)), log);
    }

    @Test
    public void promptsCarryTheRequiredContextAndSessionsBehaveAsDesigned() {
        AuditingAgent agent = new AuditingAgent();
        play(agent, testConfig(), DECK_PAIRS[0], 3);

        int newSessions = 0;
        boolean sawResponseSession = false;
        boolean sawMemoryInNewSession = false;
        for (AgentRequest r : agent.requests) {
            if (r.newSession()) {
                newSessions++;
                assertTrue(r.prompt().contains("# YOUR DECK") && r.prompt().contains("Main deck ("), "full decklist");
                assertTrue(r.prompt().contains("# MATCH LOG"), "full match log");
                assertTrue(r.prompt().contains("## Your hand"), "hand");
                assertTrue(r.prompt().contains("### OPPONENT"), "opponent board");
                if (r.prompt().contains("[In that turn]\nT")) {
                    sawMemoryInNewSession = true;
                }
            } else if (r.kind() == DecisionKind.PRIORITY || r.prompt().startsWith("# UPDATE")) {
                assertFalse(r.prompt().contains("# YOUR DECK"), "later prompts of a session must not repeat the decklist");
            }
            if (r.sessionKey().endsWith("-resp")) {
                sawResponseSession = true;
            }
        }
        assertTrue(newSessions >= 2, "expected at least two sessions (one per own turn)");
        assertFalse(agent.snapshots.isEmpty(), "every request carries a snapshot");
        for (String snapshot : agent.snapshots) {
            assertTrue(snapshot.contains("# YOUR DECK") && snapshot.contains("# CURRENT STATE") && snapshot.contains("# DECISION"),
                    "a snapshot stands on its own: " + snapshot);
            assertTrue(snapshot.contains("[0] ") || snapshot.contains("[1] "), "a snapshot lists the options");
        }
        assertTrue(agent.requests.stream().allMatch(r -> r.context().turn() > 0 || r.kind() == DecisionKind.CHOICE),
                "requests carry the turn (only mulligans come before turn 1)");
        assertTrue(agent.requests.stream().anyMatch(r -> !r.newSession()), "expected follow-up requests inside a session");
        // Whether the seat gets an instant-speed window on the opponent's turn depends on the draw, so a few
        // more seeds are tried before concluding that response sessions are never opened.
        for (long seed : new long[] {11, 17, 23, 29}) {
            if (sawResponseSession) {
                break;
            }
            AuditingAgent more = new AuditingAgent();
            play(more, testConfig(), DECK_PAIRS[0], seed);
            sawResponseSession = more.requests.stream().anyMatch(r -> r.sessionKey().endsWith("-resp"));
        }
        assertTrue(sawResponseSession, "expected at least one response window on an opponent's turn");
        assertTrue(sawMemoryInNewSession, "the notes of the previous turn must be passed into later turns");
        assertTrue(agent.endedSessions.size() >= newSessions - 1, "sessions are closed when their turn ends");

        // plans: one game plan, then one turn plan per own turn that reached a decision in a main phase or later
        assertEquals(agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.GAME).count(), 1L);
        assertEquals(agent.planRequests.get(0).kind(), PlanRequest.Kind.GAME, "the game plan comes first");
        assertTrue(agent.planRequests.get(0).situation().contains("# YOUR DECK"), "a plan sees the deck");
        final List<PlanRequest> turnPlans = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).toList();
        assertFalse(turnPlans.isEmpty(), "expected turn plans");
        for (int i = 0; i < turnPlans.size(); i++) {
            final int turn = turnPlans.get(i).turn();
            final List<PlanRequest> ofTurn = turnPlans.stream().filter(r -> r.turn() == turn).toList();
            assertTrue(ofTurn.size() <= 2, "at most two plans in turn " + turn);
            assertEquals(ofTurn.size() == 2, ofTurn.get(ofTurn.size() - 1).situation().contains("was made before your draw step"),
                    "a second plan in a turn is the one made again after the draw (turn " + turn + ")");
        }
        assertTrue(turnPlans.stream().allMatch(r -> r.priorPlan().startsWith("PLAN-GAME")), "turn plans see the game plan");
        assertTrue(agent.requests.stream().anyMatch(r -> r.prompt().contains("PLAN-GAME")), "prompts carry the game plan");
        assertTrue(agent.requests.stream().anyMatch(r -> r.prompt().contains("PLAN-TURN")), "prompts carry the turn plan");
        assertTrue(agent.snapshots.stream().anyMatch(s -> s.contains("PLAN-GAME")), "snapshots (what Jev reads) carry the game plan");
    }

    @Test
    public void aThrowingAgentDegradesToTheDefaultsAndTheGameStillFinishes() {
        AtomicInteger calls = new AtomicInteger();
        DecisionAgent broken = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                calls.incrementAndGet();
                throw new IllegalStateException("model unreachable");
            }

        };
        Played p = play(broken, testConfig(), DECK_PAIRS[0], 5);
        assertTrue(calls.get() > 0);
        assertTrue(p.stats().defaults.get() > 0, p.stats().toString());
    }

    /**
     * A failing model is tried again (here 3 times after the first try) and then the person running the game is asked:
     * the first time they say "try again", which gives another round of tries; the second time they make the decision
     * themselves; after that they concede, and the game ends with the LLM seat having lost.
     */
    @Test
    public void aFailingModelIsTriedAgainAndThenThePersonIsAsked() {
        final AtomicInteger calls = new AtomicInteger();
        final DecisionAgent broken = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                calls.incrementAndGet();
                throw new IllegalStateException("model unreachable");
            }

        };
        final List<Integer> callsWhenAsked = new ArrayList<>();
        final LlmPlayerConfig cfg = testConfig();
        cfg.failureRetries = 3;
        cfg.retryBaseDelayMs = 1;
        cfg.retryMaxDelayMs = 4;
        cfg.onFailure = "ask";
        cfg.resolver = (seat, problem, question, options, min, max) -> {
            callsWhenAsked.add(calls.get());
            assertTrue(problem.contains("failed 4 times"), problem);
            return switch (callsWhenAsked.size()) {
                case 1 -> FailureResolver.Resolution.of(FailureResolver.Choice.RETRY);
                case 2 -> new FailureResolver.Resolution(FailureResolver.Choice.PICK,
                        options.subList(0, Math.max(1, min)).stream().map(GameAction::id).toList());
                default -> FailureResolver.Resolution.of(FailureResolver.Choice.CONCEDE);
            };
        };
        final Played p = play(broken, cfg, DECK_PAIRS[0], 5);
        assertEquals(callsWhenAsked.get(0).intValue(), 4, "asked after the first try and 3 more");
        assertEquals(callsWhenAsked.get(1).intValue(), 8, "\"try again\" gave another 4 tries");
        assertTrue(p.stats().decidedByPerson.get() >= 1, p.stats().toString());
        assertEquals(p.stats().conceded.get(), 1, p.stats().toString());
        final forge.game.player.Player llm = p.game().getRegisteredPlayers().stream().filter(pl -> pl.getController() instanceof forge.llm.control.PlayerControllerLlm).findFirst().orElseThrow();
        assertTrue(llm.hasLost(), "the seat conceded");
    }

    /**
     * A failure that trying again cannot fix (a rejected key, a model that does not exist) is not tried again: the
     * person is asked at once.
     */
    @Test
    public void aPermanentModelErrorAsksThePersonAtOnce() {
        final AtomicInteger calls = new AtomicInteger();
        final DecisionAgent rejected = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                calls.incrementAndGet();
                throw new forge.llm.agent.PermanentModelException("401: invalid x-api-key", null);
            }

        };
        final List<Integer> callsWhenAsked = new ArrayList<>();
        final List<String> problems = new ArrayList<>();
        final LlmPlayerConfig cfg = testConfig();
        cfg.failureRetries = 3;
        cfg.onFailure = "ask";
        cfg.resolver = (seat, problem, question, options, min, max) -> {
            callsWhenAsked.add(calls.get());
            problems.add(problem);
            return FailureResolver.Resolution.of(callsWhenAsked.size() == 1 ? FailureResolver.Choice.RETRY : FailureResolver.Choice.CONCEDE);
        };
        final Played p = play(rejected, cfg, DECK_PAIRS[0], 5);
        assertEquals(callsWhenAsked.get(0).intValue(), 1, "asked after the first try, with no tries in between");
        assertEquals(callsWhenAsked.get(1).intValue(), 2, "\"try again\" gave one more try");
        assertTrue(problems.get(0).contains("401: invalid x-api-key"), problems.get(0));
        assertTrue(problems.get(0).contains("Trying again will not help"), problems.get(0));
        assertTrue(p.stats().conceded.get() >= 1, p.stats().toString());
        assertTrue(p.game().getRegisteredPlayers().stream().anyMatch(pl -> pl.getName().equals("LLM") && pl.hasLost()),
                "the seat conceded");
    }

    /**
     * The first call of every session fails once and then goes through. The session has started with that second try:
     * its later decisions are updates, not the whole context again in a session started anew.
     */
    @Test
    public void aSessionWhoseFirstCallFailedOnceIsNotStartedAgain() {
        final AuditingAgent inner = new AuditingAgent();
        final Set<String> failedOnce = new HashSet<>();
        final DecisionAgent flaky = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.newSession() && failedOnce.add(request.sessionKey())) {
                    throw new IllegalStateException("overloaded");
                }
                return inner.decide(request);
            }

            @Override
            public String plan(PlanRequest request) {
                return inner.plan(request);
            }

            @Override
            public void endSession(String sessionKey) {
                inner.endSession(sessionKey);
            }
        };
        final Played p = play(flaky, testConfig(), DECK_PAIRS[0], 3);
        assertEquals(p.stats().defaults.get(), 0, p.stats().toString());
        final java.util.Map<String, Integer> started = new java.util.HashMap<>();
        final java.util.Map<String, Integer> asked = new java.util.HashMap<>();
        for (AgentRequest r : inner.requests) {
            asked.merge(r.sessionKey(), 1, Integer::sum);
            if (r.newSession()) {
                started.merge(r.sessionKey(), 1, Integer::sum);
            }
        }
        assertTrue(asked.values().stream().anyMatch(n -> n >= 2), "expected sessions with several decisions: " + asked);
        for (java.util.Map.Entry<String, Integer> e : started.entrySet()) {
            assertEquals(e.getValue().intValue(), 1, "session " + e.getKey() + " was started more than once");
        }
        for (AgentRequest r : inner.requests) {
            if (!r.newSession() && r.prompt().startsWith("# UPDATE")) {
                assertFalse(r.prompt().contains("# YOUR DECK"), "a later decision of a session repeats the whole context");
            }
        }
    }

    /**
     * An empty answer to "you have priority" can only mean a pass. It is read as one: refusing it had the next
     * model up answer the same pass at many times the price.
     */
    @Test
    public void anEmptyAnswerToAPriorityQuestionIsAPass() {
        final AuditingAgent inner = new AuditingAgent();
        final AtomicInteger emptyPasses = new AtomicInteger();
        final DecisionAgent agent = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                final AgentChoice choice = inner.decide(request);
                if (request.kind() == DecisionKind.PRIORITY && choice.actionIds().equals(List.of(0))) {
                    emptyPasses.incrementAndGet();
                    return AgentChoice.none("Nothing worth doing here, so I pass.");
                }
                return choice;
            }

        };
        Played p = play(agent, testConfig(), DECK_PAIRS[0], 7);
        assertTrue(emptyPasses.get() > 0, "the agent passed with an empty answer at least once");
        assertEquals(p.stats().invalidAnswers.get(), 0, "an empty pass is not refused: " + p.stats());
        assertEquals(p.stats().defaults.get(), 0, p.stats().toString());
        assertTrue(inner.requests.stream().noneMatch(r -> r.prompt().startsWith("# YOUR PREVIOUS ANSWER WAS REJECTED")),
                "and never asked again");
    }

    @Test
    public void garbageAnswersAreRejectedRetriedAndThenReplacedByTheDefaults() {
        DecisionAgent garbage = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                return AgentChoice.of(987654, "nonsense");
            }

        };
        LlmPlayerConfig cfg = testConfig();
        cfg.maxRetries = 2;
        Played p = play(garbage, cfg, DECK_PAIRS[0], 5);
        assertTrue(p.stats().invalidAnswers.get() >= 3, p.stats().toString());
        assertTrue(p.stats().defaults.get() > 0, p.stats().toString());
    }

    /**
     * Opposing AIs that simulate copy the running game, and the copier keeps any lobby player that is a
     * LobbyPlayerAi. A copy is created while the real game is live and must not be handed to the model.
     */
    @Test
    public void aSimulationCopyOfTheLiveGameGetsThePlainAiController() {
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        LobbyPlayerLlm llm = new LobbyPlayerLlm("LLM", new AuditingAgent(), testConfig());
        forge.game.Match match = GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(llm),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1))));

        Game real = match.createGame();
        assertTrue(llmSeat(real).getController() instanceof forge.llm.control.PlayerControllerLlm);

        Game copy = match.createGame(); // while `real` is live: what a simulation copy looks like to the lobby player
        assertFalse(llmSeat(copy).getController() instanceof forge.llm.control.PlayerControllerLlm);
        assertTrue(llmSeat(copy).getController() instanceof forge.ai.PlayerControllerAi);

        real.setGameOver(forge.game.GameEndReason.Draw);
        Game next = match.createGame(); // the next real game of the match
        assertTrue(llmSeat(next).getController() instanceof forge.llm.control.PlayerControllerLlm);
    }

    /** A board for the LLM seat: the named cards on its battlefield, and one card in its hand whose spell is returned. */
    private static forge.game.spellability.SpellAbility spellWithLands(String spell, String... lands) {
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        Game game = GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM", new AuditingAgent(), testConfig())),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)))).createGame();
        game.setAge(forge.game.GameStage.Play);
        forge.game.player.Player me = llmSeat(game);
        for (String land : lands) {
            me.getZone(forge.game.zone.ZoneType.Battlefield).add(
                    forge.game.card.Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(land), me));
        }
        forge.game.card.Card card = forge.game.card.Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(spell), me);
        me.getZone(forge.game.zone.ZoneType.Hand).add(card);
        forge.game.spellability.SpellAbility sa = card.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        return sa;
    }

    /**
     * The largest X the seat is told it can pay counts each land once. A land with two mana abilities (a dual land has
     * one for each of its land types, a pain land one for colorless and one for its colors) still taps for one mana.
     */
    @Test
    public void theLargestXCountsALandWithTwoManaAbilitiesOnce() {
        forge.game.spellability.SpellAbility basics = spellWithLands("Braingeyser", "Island", "Island", "Island", "Island");
        assertEquals(forge.llm.bridge.ManaPlanner.maxX(basics, basics.getActivatingPlayer()), 2, "four Islands pay {U}{U} and X = 2");

        forge.game.spellability.SpellAbility duals = spellWithLands("Braingeyser", "Tundra", "Tundra", "Tundra", "Tundra");
        assertEquals(forge.llm.bridge.ManaPlanner.maxX(duals, duals.getActivatingPlayer()), 2, "four dual lands are four mana, not eight");

        forge.game.spellability.SpellAbility pain = spellWithLands("Braingeyser", "Adarkar Wastes", "Adarkar Wastes", "Island");
        assertEquals(forge.llm.bridge.ManaPlanner.maxX(pain, pain.getActivatingPlayer()), 1, "three lands, one of them a pain land twice");
    }

    /**
     * Cards revealed to the seat and values a player announces are not in the match log: the engine tells each
     * controller. The seat must pass them to the model, in the full prompt, in what the fast model reads, and - only
     * the new ones - in the later prompts of a session.
     */
    @Test
    public void whatIsRevealedToTheSeatReachesTheModel() {
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        AuditingAgent agent = new AuditingAgent();
        Game game = GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM", agent, testConfig())),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)))).createGame();
        game.setAge(forge.game.GameStage.Play);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();

        forge.game.card.Card bolt = forge.game.card.Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Lightning Bolt"), opponent);
        opponent.getZone(forge.game.zone.ZoneType.Hand).add(bolt);
        game.getAction().reveal(new forge.game.card.CardCollection(bolt), opponent);
        game.getAction().notifyOfValue(null, opponent, "The chosen creature type is Goblin", null);

        me.getController().chooseStartingPlayer(true);
        AgentRequest first = agent.requests.get(agent.requests.size() - 1);
        assertTrue(first.newSession());
        assertTrue(first.prompt().contains("Lightning Bolt"), "the revealed card is in the prompt: " + first.prompt());
        assertTrue(first.prompt().contains("AI's hand"), "with whose it is and where: " + first.prompt());
        assertTrue(first.prompt().contains("deals 3 damage"), "with its text: " + first.prompt());
        assertTrue(first.prompt().contains("The chosen creature type is Goblin"), "the announced value is in the prompt");
        assertTrue(first.context().snapshot().get().contains("Lightning Bolt"), "what the fast model reads carries it too");

        forge.game.card.Card counter = forge.game.card.Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Counterspell"), opponent);
        opponent.getZone(forge.game.zone.ZoneType.Hand).add(counter);
        game.getAction().reveal(new forge.game.card.CardCollection(counter), opponent);

        me.getController().chooseStartingPlayer(true);
        AgentRequest second = agent.requests.get(agent.requests.size() - 1);
        assertFalse(second.newSession());
        assertTrue(second.prompt().contains("Counterspell"), "a later prompt carries what was shown since: " + second.prompt());
        assertFalse(second.prompt().contains("Lightning Bolt"), "and does not repeat what the session already has");
    }

    private static String shownTo(forge.game.player.Player me) {
        return ((forge.llm.control.PlayerControllerLlm) me.getController()).shownCards().render(me, false);
    }

    /**
     * The seat keeps a list of the cards each opponent has shown: by name, with the number of different copies and
     * where each was last seen. A card that goes back to a hand is listed there, and is not followed further. The
     * whole list is in the seat's full prompt; what the fast model reads has only the cards no longer in sight.
     */
    @Test
    public void theSeatListsTheCardsAnOpponentHasShownWithTheirCopiesAndWhereTheyAre() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        forge.game.card.Card owl = put(game, opponent, forge.game.zone.ZoneType.Battlefield, "Sage Owl");
        put(game, opponent, forge.game.zone.ZoneType.Battlefield, "Sage Owl");
        put(game, opponent, forge.game.zone.ZoneType.Graveyard, "Lightning Bolt");
        put(game, opponent, forge.game.zone.ZoneType.Hand, "Counterspell");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Grizzly Bears");
        put(game, me, forge.game.zone.ZoneType.Hand, "Island"); // something to decide, so that the seat asks its model

        me.getController().chooseSpellAbilityToPlay();
        String list = shownTo(me);
        assertTrue(list.contains("## AI\n"), list);
        assertTrue(list.contains("- Sage Owl x2: battlefield x2\n"), list);
        assertTrue(list.contains("- Lightning Bolt x1: graveyard\n"), list);
        assertFalse(list.contains("Counterspell"), "a card in the hand was never shown: " + list);
        assertFalse(list.contains("Grizzly Bears"), "the seat's own cards are not on it: " + list);
        final AgentRequest first = agent.requests.get(0);
        assertTrue(first.prompt().contains("# CARDS YOUR OPPONENTS HAVE SHOWN") && first.prompt().contains("- Sage Owl x2: battlefield x2"),
                first.prompt());
        assertFalse(first.context().snapshot().get().contains("NO LONGER IN SIGHT"),
                "the fast model reads the board; with every shown card in sight it gets no list");

        final forge.game.card.Card inHand = game.getAction().moveToHand(owl, null);
        assertEquals(inHand.getId(), owl.getId(), "a card keeps its id when it changes zones");
        me.getController().chooseSpellAbilityToPlay();
        list = shownTo(me);
        assertTrue(list.contains("- Sage Owl x2: battlefield, hand (went there in turn "), list);
        final String fast = ((forge.llm.control.PlayerControllerLlm) me.getController()).shownCards().render(me, true);
        assertTrue(fast.contains("NO LONGER IN SIGHT") && fast.contains("- Sage Owl x1: hand (went there in turn "), fast);
        assertFalse(fast.contains("Lightning Bolt"), "a card in a graveyard is on the board already: " + fast);

        game.getAction().moveToLibrary(inHand, null);
        me.getController().chooseSpellAbilityToPlay();
        list = shownTo(me);
        final String owls = list.lines().filter(l -> l.startsWith("- Sage Owl")).findFirst().orElse("");
        assertTrue(owls.contains("hand (went there in turn ") && !owls.contains("library"),
                "a move from one hidden zone to another is not followed: " + list);
    }

    /**
     * Only what a player at the table has seen is on the list: not a card exiled face down, not a face-down permanent.
     * A card revealed to the seat from a hand is on it.
     */
    @Test
    public void aCardTheSeatWasNeverShownIsNotOnTheListAndARevealedOneIs() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        // as an "exile face down" effect does it: the card is moved, then turned face down
        final forge.game.card.Card exiled = game.getAction().exile(put(game, opponent, forge.game.zone.ZoneType.Hand, "Counterspell"), null, null);
        exiled.turnFaceDown(true);
        put(game, opponent, forge.game.zone.ZoneType.Battlefield, "Sage Owl").turnFaceDown(true);

        me.getController().chooseSpellAbilityToPlay();
        String list = shownTo(me);
        assertFalse(list.contains("Counterspell"), "a card exiled face down was not shown: " + list);
        assertFalse(list.contains("Sage Owl"), "nor a face-down permanent: " + list);

        final forge.game.card.Card bolt = put(game, opponent, forge.game.zone.ZoneType.Hand, "Lightning Bolt");
        game.getAction().reveal(new forge.game.card.CardCollection(bolt), opponent);
        list = shownTo(me);
        assertTrue(list.contains("- Lightning Bolt x1: hand (revealed to you in turn "), list);
    }

    /** A game in progress on the LLM seat's first main phase, with nothing on either battlefield. */
    private static Game gameInTheSeatsMainPhase(DecisionAgent agent) {
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        Game game = GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM", agent, testConfig())),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)))).createGame();
        game.setAge(forge.game.GameStage.Play);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, llmSeat(game));
        return game;
    }

    private static forge.game.card.Card put(Game game, forge.game.player.Player owner, forge.game.zone.ZoneType zone, String name) {
        forge.game.card.Card card = forge.game.card.Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), owner);
        owner.getZone(zone).add(card);
        card.setSickness(false);
        return card;
    }

    private static String lineOf(String text, forge.game.card.Card card) {
        for (String line : text.split("\\R")) {
            if (line.contains("(#" + card.getId() + ")")) {
                return line;
            }
        }
        return "";
    }

    /**
     * What a creature can do right now is on the board and in the combat options: keywords it was printed with and
     * keywords an effect gave it this turn. A blocker chosen without knowing the attacker has double strike and
     * trample is chosen blind.
     */
    @Test
    public void aCreaturesCurrentKeywordsAreShownOnTheBoardAndInTheCombatOptions() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        forge.game.card.Card bears = put(game, opponent, forge.game.zone.ZoneType.Battlefield, "Grizzly Bears");
        bears.addChangedCardKeywords(List.of("Double Strike", "Trample"), null, false, game.getNextTimestamp(), null);
        forge.game.card.Card spider = put(game, me, forge.game.zone.ZoneType.Battlefield, "Giant Spider");

        String board = new forge.llm.state.GameStateRenderer().render(me).board();
        assertTrue(lineOf(board, bears).toLowerCase().contains("double strike"), "a granted keyword: " + lineOf(board, bears));
        assertTrue(lineOf(board, bears).toLowerCase().contains("trample"), lineOf(board, bears));
        assertTrue(lineOf(board, spider).toLowerCase().contains("reach"), "a printed keyword: " + lineOf(board, spider));

        forge.game.combat.Combat combat = new forge.game.combat.Combat(opponent);
        combat.addAttacker(bears, me);
        List<GameAction> blocks = new forge.llm.action.CombatActionEnumerator().blocks(me, combat).actions();
        assertEquals(blocks.size(), 1, String.valueOf(blocks));
        String block = blocks.get(0).describe().toLowerCase();
        assertTrue(block.contains("double strike") && block.contains("trample") && block.contains("reach"), block);

        forge.game.combat.Combat mine = new forge.game.combat.Combat(me);
        String attack = new forge.llm.action.CombatActionEnumerator().attacks(me, mine).actions().get(0).describe().toLowerCase();
        assertTrue(attack.contains("reach"), attack);
    }

    /**
     * Paying for an ability must not tap the permanent the ability is aimed at when other mana can pay: a land about
     * to become a hasty creature is no attacker once it is tapped. The model here offers every source it has, the
     * target among the first, as the fast model did in a real game.
     */
    @Test
    public void payingForAnAbilityLeavesItsTargetUntappedWhenOtherManaCanPay() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        final int[] targetId = new int[1];
        final DecisionAgent everySource = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.prompt().contains("choose the mana to use")) {
                    manaQuestions.add(request);
                    return new AgentChoice(request.options().stream().map(GameAction::id).toList(), "all of it");
                }
                for (GameAction option : request.options()) {
                    if (option.describe().contains("(#" + targetId[0] + ")")) {
                        return AgentChoice.of(option.id(), "the land to earthbend");
                    }
                }
                return AgentChoice.of(request.options().get(0).id(), "");
            }

        };
        Game game = gameInTheSeatsMainPhase(everySource);
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card target = put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        targetId[0] = target.getId();
        for (int i = 0; i < 4; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        }
        forge.game.card.Card city = put(game, me, forge.game.zone.ZoneType.Battlefield, "Ba Sing Se");
        forge.game.spellability.SpellAbility earthbend = city.getSpellAbilities().stream()
                .filter(a -> !a.isManaAbility() && a.usesTargeting()).findFirst().orElseThrow();
        earthbend.setActivatingPlayer(me);

        me.getController().playChosenSpellAbility(earthbend);

        assertFalse(manaQuestions.isEmpty(), "the payment was put to the agent");
        assertTrue(city.isTapped(), "the ability was paid for and used");
        assertFalse(target.isTapped(), "three other Forests could pay: the targeted one stays untapped");
        String targetOption = manaQuestions.get(0).options().stream().map(GameAction::describe)
                .filter(d -> d.contains("(#" + target.getId() + ")")).findFirst().orElse("");
        assertTrue(targetOption.contains("the target of what you are paying for"), "the payment says which source is the target: " + targetOption);
    }

    /**
     * A model's reason says it passes, and the id it sent does something else: it is told so and asked once more,
     * and its second answer stands.
     */
    @Test
    public void anAnswerWhoseReasonSaysPassButWhoseIdActsIsAskedAgain() {
        final AuditingAgent inner = new AuditingAgent();
        final List<AgentRequest> seen = new ArrayList<>();
        final boolean[] slipped = new boolean[1];
        final DecisionAgent slipping = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                seen.add(request);
                if (!slipped[0] && request.kind() == DecisionKind.PRIORITY && AuditingAgent.hasRealOption(request)) {
                    slipped[0] = true;
                    final int acting = request.options().stream().filter(o -> o.type() != GameAction.Type.PASS).findFirst().orElseThrow().id();
                    return AgentChoice.of(acting, "This is my engine, so I'll keep it and pass.");
                }
                return inner.decide(request);
            }

        };
        Played p = play(slipping, testConfig(), DECK_PAIRS[0], 7);
        assertTrue(slipped[0], "the agent got a priority decision with a real option");
        int at = -1;
        for (int i = 0; i < seen.size() && at < 0; i++) {
            if (seen.get(i).prompt().contains("Your reason says that you pass")) {
                at = i;
            }
        }
        assertTrue(at > 0, "the contradiction was put back to the agent");
        assertTrue(seen.get(at).prompt().startsWith("# YOUR PREVIOUS ANSWER WAS REJECTED"), seen.get(at).prompt());
        assertEquals(p.stats().invalidAnswers.get(), 1, "asked again once: " + p.stats());
        assertEquals(p.stats().defaults.get(), 0, p.stats().toString());
    }

    /**
     * While its own spell or trigger is on the stack the seat is asked whether to act first, with a headline that says
     * what is waiting to resolve.
     */
    @Test
    public void theSeatIsAskedBeforeItsOwnSpellResolvesWhenItCouldAct() {
        boolean asked = false;
        for (long seed : new long[] {5, 7, 11, 13}) {
            AuditingAgent agent = new AuditingAgent();
            Played p = play(agent, testConfig(), new String[] {"Azorius Guild Kit.dck", "Boros Guild Kit.dck"}, seed);
            assertEquals(p.stats().failedExecutions.get(), 0, p.stats().toString());
            asked = agent.requests.stream().anyMatch(r -> r.kind() == DecisionKind.PRIORITY
                    && r.prompt().contains("is on top of the stack. Pass (id 0) to let it resolve"));
            if (asked) {
                break;
            }
        }
        assertTrue(asked, "in four games the seat never had its own spell on the stack with something it could do");
    }

    /** What the strategist said about the opponents' turns reaches the decisions made on those turns. */
    @Test
    public void thePlanOfTheLastTurnIsShownOnTheOpponentsTurn() {
        boolean shown = false;
        for (long seed : new long[] {3, 11, 17, 23}) {
            AuditingAgent agent = new AuditingAgent();
            play(agent, testConfig(), DECK_PAIRS[0], seed);
            shown = agent.requests.stream().anyMatch(r -> r.sessionKey().endsWith("-resp") && r.newSession()
                    && r.prompt().contains("## Plan from your last turn") && r.prompt().contains("PLAN-TURN"));
            if (shown) {
                break;
            }
        }
        assertTrue(shown, "no decision on an opponent's turn carried the plan of the seat's last turn");
    }

    /**
     * A spell or ability that has resolved can leave something waiting: an effect that lasts the turn, a trigger that
     * fires later. A person sees those on the table; they are on no card's printed text, so the board has to say them.
     */
    @Test
    public void effectsAndTriggersLeftByResolvedSpellsAreOnTheBoard() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        final forge.llm.state.GameStateRenderer renderer = new forge.llm.state.GameStateRenderer();
        assertFalse(renderer.render(me).board().contains("## In effect"), "nothing waiting, no section");

        // chapter II of The Naked Time: an effect for the rest of the turn, held by a card the board does not list
        forge.game.card.Card saga = put(game, opponent, forge.game.zone.ZoneType.Battlefield, "The Naked Time");
        forge.game.spellability.SpellAbility chapter = forge.game.ability.AbilityFactory.getAbility(saga.getSVar("DBTrigger"), saga);
        chapter.setActivatingPlayer(opponent);
        forge.game.ability.AbilityUtils.resolve(chapter);
        // Doublecast: "When you cast your next instant or sorcery spell this turn, copy that spell."
        forge.game.card.Card doublecast = put(game, me, forge.game.zone.ZoneType.Hand, "Doublecast");
        forge.game.spellability.SpellAbility cast = doublecast.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(cast);

        String board = renderer.render(me).board();
        assertTrue(board.contains("## In effect"), board);
        String waiting = board.substring(board.indexOf("## In effect"));
        assertTrue(waiting.contains("Whenever a creature you control enters this turn, put a +1/+1 counter on it"), waiting);
        assertTrue(waiting.contains("The Naked Time") && waiting.contains(opponent.getName()), "with its source and whose it is: " + waiting);
        assertTrue(waiting.contains("copy that spell"), "a trigger that waits: " + waiting);
    }

    /**
     * A copy of a spell is not a second card: the stack and the list of events say that it is a copy. In a real game
     * a storm copy was shown as a second "cast" of the same name, and the seat's memory said the opponent had played
     * two of the card.
     */
    @Test
    public void aCopyOfASpellIsCalledACopyOnTheStackAndInTheEvents() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        for (int i = 0; i < 3; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        }
        // Doublecast: "When you cast your next instant or sorcery spell this turn, copy that spell."
        forge.game.card.Card doublecast = put(game, me, forge.game.zone.ZoneType.Hand, "Doublecast");
        forge.game.spellability.SpellAbility first = doublecast.getFirstSpellAbility();
        first.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(first);
        forge.game.card.Card divination = put(game, me, forge.game.zone.ZoneType.Hand, "Divination");
        forge.game.spellability.SpellAbility cast = divination.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");
        game.getStack().addAllTriggeredAbilitiesToStack();
        game.getStack().resolveStack(); // the copy trigger resolves: the copy joins the spell on the stack

        String board = new forge.llm.state.GameStateRenderer().render(me).board();
        List<String> stack = board.substring(board.indexOf("## Stack")).lines().filter(l -> l.contains("[controlled by")).toList();
        assertEquals(stack.size(), 2, "the spell and its copy: " + stack);
        assertEquals(stack.stream().filter(l -> l.contains("a copy")).count(), 1L, "one of the two is marked as a copy: " + stack);
        assertTrue(stack.get(0).contains("a copy"), "the copy is on top: " + stack);

        List<String> events = forge.llm.state.MatchLogView.since(game, 0).stream().filter(l -> l.contains("Divination")).toList();
        assertEquals(events.stream().filter(l -> l.contains(" cast Divination")).count(), 1L, "the card was cast once: " + events);
        assertTrue(events.stream().anyMatch(l -> l.contains("copied Divination") && l.contains("no card was cast")), events.toString());
        // the seat's log file writes each entry as it is made, and says the same
        List<String> written = game.getGameLog().getAllEntries().stream().map(e -> forge.llm.state.MatchLogView.text(game, e))
                .filter(l -> l.contains("Divination")).toList();
        assertEquals(written, events);
    }

    /**
     * What the seat decided last turn, and the reason given for each decision, is shown in the next turn as it was
     * written: in the first prompt of the turn, in the snapshot a model without a conversation gets, and in the
     * situation a plan is made from. No model retells it.
     */
    @Test
    public void theNotesOfTheLastTurnAreShownWordForWordAndNoModelRetellsThem() {
        final AuditingAgent agent = new AuditingAgent();
        play(agent, testConfig(), DECK_PAIRS[0], 5);
        final String heading = "## Your previous turn: what you decided and the reason given for each, word for word\n";
        final List<AgentRequest> later = agent.requests.stream()
                .filter(r -> r.newSession() && r.prompt().contains(heading + "[In ")).toList();
        assertFalse(later.isEmpty(), "a later turn's first prompt shows the notes of the turn before");
        final String prompt = later.get(0).prompt();
        final String notes = prompt.substring(prompt.indexOf(heading) + heading.length());
        final String firstNote = notes.lines().filter(l -> l.startsWith("T")).findFirst().orElseThrow();
        assertTrue(firstNote.matches("T\\d+ .+: .+"), "a note as the seat wrote it: " + firstNote);
        assertTrue(prompt.contains("## What you decided in the opponents' turns since then, word for word\n"), prompt);
        assertFalse(prompt.contains("(compressed)"), prompt);
        assertTrue(later.get(0).context().snapshot().get().contains(heading + "[In "), "the snapshot shows them too");
        assertTrue(agent.planRequests.stream().anyMatch(r -> r.situation().contains(heading + "[In ")), "and so does a plan's situation");
    }

    private static boolean offers(List<GameAction> actions, forge.game.card.Card card) {
        return actions.stream().anyMatch(a -> a.describe().contains("(#" + card.getId() + ")"));
    }

    /**
     * Another card can forbid an activation ("activated abilities of artifacts can't be activated"). The engine
     * refuses such an activation when it is tried, so a mana source under such a ban must not be offered as mana.
     */
    @Test
    public void aManaSourceWhoseAbilityIsForbiddenIsNotOfferedAsMana() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        final forge.game.zone.ZoneType field = forge.game.zone.ZoneType.Battlefield;
        forge.game.card.Card mox = put(game, me, field, "Mox Emerald");
        forge.game.card.Card forest = put(game, me, field, "Forest");
        assertTrue(forge.llm.bridge.ManaPlanner.manaAbilities(me).stream().anyMatch(a -> a.getHostCard().equals(mox)), "a Mox makes mana");

        put(game, opponent, field, "Clarion Conqueror");
        game.getAction().checkStaticAbilities();
        List<forge.game.spellability.SpellAbility> usable = forge.llm.bridge.ManaPlanner.manaAbilities(me);
        assertFalse(usable.stream().anyMatch(a -> a.getHostCard().equals(mox)), "the Mox's ability can't be activated now");
        assertTrue(usable.stream().anyMatch(a -> a.getHostCard().equals(forest)), "a land is not under the ban");
    }

    /**
     * Another card can forbid a cast ("each player can't cast more than one spell each turn"). A spell the engine
     * would refuse for that reason is not among the offered actions.
     */
    @Test
    public void aSpellAnotherCardForbidsIsNotOffered() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card first = put(game, me, forge.game.zone.ZoneType.Hand, "Mox Ruby");
        forge.game.card.Card second = put(game, me, forge.game.zone.ZoneType.Hand, "Mox Pearl");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Archon of Emeria");
        game.getAction().checkStaticAbilities();
        final forge.llm.action.PriorityActionEnumerator offered = new forge.llm.action.PriorityActionEnumerator();
        assertTrue(offers(offered.enumerate(me, Set.of()).actions(), second), "the first spell of the turn may be cast");

        forge.game.spellability.SpellAbility cast = first.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        assertTrue(me.getController().playChosenSpellAbility(cast), "the first Mox is cast");
        game.getStack().resolveStack();
        game.getAction().checkStaticAbilities();
        assertFalse(offers(offered.enumerate(me, Set.of()).actions(), second), "a second spell this turn is forbidden by the Archon");
    }

    /** An optional cost the seat has no mana for (a kicker of a color it cannot make) is not offered. */
    @Test
    public void anOptionalCostThatCannotBePaidIsNotOffered() {
        final List<AgentRequest> asked = new ArrayList<>();
        final DecisionAgent everything = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                asked.add(request);
                return new AgentChoice(request.options().stream().map(GameAction::id).toList(), "all of it");
            }

        };
        Game game = gameInTheSeatsMainPhase(everything);
        forge.game.player.Player me = llmSeat(game);
        for (int i = 0; i < 3; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Wastes");
        }
        forge.game.card.Card mage = put(game, me, forge.game.zone.ZoneType.Hand, "Wastescape Battlemage");
        forge.game.spellability.SpellAbility cast = mage.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        List<forge.game.spellability.OptionalCostValue> kickers = forge.game.GameActionUtil.getOptionalCostValues(cast);
        assertEquals(kickers.size(), 2, "kicker {G} and kicker {1}{U}");

        assertTrue(me.getController().chooseOptionalCosts(cast, kickers).isEmpty(), "three Wastes make neither green nor blue");
        assertTrue(asked.isEmpty(), "nothing payable, nothing to ask");

        put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        List<forge.game.spellability.OptionalCostValue> chosen = me.getController().chooseOptionalCosts(cast, kickers);
        assertEquals(asked.size(), 1);
        assertEquals(asked.get(0).options().size(), 1, "only the green kicker can be paid: " + asked.get(0).options());
        assertEquals(chosen.size(), 1);
        assertTrue(chosen.get(0).toString().contains("{G}"), chosen.toString());

        // an optional cost that is not mana: Bargain needs an artifact, enchantment or token to sacrifice
        asked.clear();
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Mountain");
        forge.game.card.Card torch = put(game, me, forge.game.zone.ZoneType.Hand, "Torch the Tower");
        forge.game.spellability.SpellAbility burn = torch.getFirstSpellAbility();
        burn.setActivatingPlayer(me);
        List<forge.game.spellability.OptionalCostValue> bargain = forge.game.GameActionUtil.getOptionalCostValues(burn);
        assertEquals(bargain.size(), 1, "Bargain");
        assertTrue(me.getController().chooseOptionalCosts(burn, bargain).isEmpty(), "nothing to sacrifice");
        assertTrue(asked.isEmpty(), "nothing payable, nothing to ask");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Ornithopter");
        assertEquals(me.getController().chooseOptionalCosts(burn, bargain).size(), 1, "an artifact can be sacrificed");
    }

    /**
     * "Pay this any number of times" comes from the engine with no upper limit. The question must stay small: it is
     * bounded by what the seat can pay, and a number question over a huge range narrows it down in steps.
     */
    @Test
    public void aCostPaidAnyNumberOfTimesIsAskedWithinWhatCanBePaid() {
        final List<AgentRequest> asked = new ArrayList<>();
        final DecisionAgent last = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                asked.add(request);
                return AgentChoice.of(request.options().get(request.options().size() - 1).id(), "the most");
            }

        };
        Game game = gameInTheSeatsMainPhase(last);
        forge.game.player.Player me = llmSeat(game);
        for (int i = 0; i < 4; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        }
        forge.game.card.Card consign = put(game, me, forge.game.zone.ZoneType.Hand, "Consign to Memory");
        forge.game.spellability.SpellAbility cast = consign.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        int times = me.getController().chooseNumberForKeywordCost(cast, new forge.game.cost.Cost("1", false), null, null, Integer.MAX_VALUE);
        assertEquals(times, 3, "{U} for the spell leaves three Islands: Replicate {1} three times at most");
        assertEquals(asked.size(), 1);
        assertEquals(asked.get(0).options().size(), 4, "0, 1, 2 or 3 times");

        asked.clear();
        Integer huge = ((forge.llm.control.PlayerControllerLlm) me.getController()).number("A number", "Choose a number.", 0, Integer.MAX_VALUE);
        assertEquals(huge.intValue(), Integer.MAX_VALUE, "the last option every time ends at the top of the range");
        assertTrue(asked.size() <= 8, "narrowed down in a few steps, not listed: " + asked.size());
        assertTrue(asked.stream().allMatch(r -> r.options().size() <= 41), "no list longer than 41");
    }

    /**
     * A Phyrexian mana symbol can be paid with 2 life. A seat with no mana of that color must be offered the life, or
     * a spell it was offered ("Mutagenic Growth", {G/P}) can never be cast.
     */
    @Test
    public void aPhyrexianManaSymbolCanBePaidWithLife() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        final DecisionAgent agent = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.prompt().contains("choose the mana to use")) {
                    manaQuestions.add(request);
                    return new AgentChoice(request.options().stream().map(GameAction::id).toList(), "all of it");
                }
                return AgentChoice.of(request.options().get(0).id(), "");
            }

        };
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Mountain");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Grizzly Bears");
        forge.game.card.Card growth = put(game, me, forge.game.zone.ZoneType.Hand, "Mutagenic Growth");
        forge.game.spellability.SpellAbility cast = growth.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        final int life = me.getLife();

        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");

        assertEquals(game.getStack().size(), 1, "it is on the stack");
        assertEquals(me.getLife(), life - 2, "paid with 2 life: a Mountain makes no green");
        assertTrue(manaQuestions.get(0).options().stream().anyMatch(o -> o.describe().contains("Pay 2 life")),
                "the life was offered: " + manaQuestions.get(0).options());
    }

    /**
     * Mana left in the pool that only some spells may spend (Mishra's Workshop: artifact spells only) does not count
     * toward a spell that may not spend it, and is not offered as a way to pay for it. Counted, it had the seat offer
     * casts the engine then refused.
     */
    @Test
    public void manaInThePoolThatASpellMayNotSpendIsNeitherCountedNorOffered() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Mishra's Workshop"));
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Mishra's Workshop");
        forge.game.card.Card top = put(game, me, forge.game.zone.ZoneType.Hand, "Sensei's Divining Top");
        forge.game.card.Card mimic = put(game, me, forge.game.zone.ZoneType.Hand, "Eldrazi Mimic");
        forge.game.card.Card stone = put(game, me, forge.game.zone.ZoneType.Hand, "Mind Stone");
        forge.game.card.Card endless = put(game, me, forge.game.zone.ZoneType.Hand, "Endless One");
        forge.game.card.Card ballista = put(game, me, forge.game.zone.ZoneType.Hand, "Walking Ballista");
        forge.game.spellability.SpellAbility cast = top.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        assertTrue(me.getController().playChosenSpellAbility(cast), "the Top is cast with the Workshop");
        game.getStack().resolveStack();
        game.getAction().checkStaticAbilities();
        assertEquals(me.getManaPool().totalMana(), 2, "two of the Workshop's three mana are left in the pool");

        assertTrue(castOffered(me, stone), "an artifact for {2} can be paid with them");
        assertFalse(castOffered(me, mimic), "a creature for {2} cannot: that mana pays for artifact spells only");
        forge.game.spellability.SpellAbility castMimic = mimic.getFirstSpellAbility();
        castMimic.setActivatingPlayer(me);
        assertTrue(forge.llm.bridge.ManaPlanner.options(me, castMimic, forge.llm.bridge.ManaPlanner.costOf(castMimic, me, 0)).isEmpty(),
                "and it is not offered as a way to pay for the creature");
        forge.game.spellability.SpellAbility castEndless = endless.getFirstSpellAbility();
        castEndless.setActivatingPlayer(me);
        assertEquals(forge.llm.bridge.ManaPlanner.maxX(castEndless, me), 0, "X of a creature spell cannot be paid with it");
        forge.game.spellability.SpellAbility castBallista = ballista.getFirstSpellAbility();
        castBallista.setActivatingPlayer(me);
        assertEquals(forge.llm.bridge.ManaPlanner.maxX(castBallista, me), 1, "X of an artifact spell ({X}{X}) can");
    }

    /**
     * A source that takes its colors from another card (Chrome Mox: the colors of the card exiled with it) counts
     * toward a cost and pays it. Left out, it had a seat with Plains, Cavern of Souls and a white Chrome Mox told for
     * four turns that it could not pay {2}{W}.
     */
    @Test
    public void aSourceThatTakesItsColorsFromAnotherCardCountsAndPays() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Chrome Mox"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card mox = put(game, me, forge.game.zone.ZoneType.Battlefield, "Chrome Mox");
        mox.addImprintedCard(put(game, me, forge.game.zone.ZoneType.Exile, "Savannah Lions"));
        forge.game.card.Card lions = put(game, me, forge.game.zone.ZoneType.Hand, "Savannah Lions");
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");

        assertTrue(castOffered(me, lions), "{W} can be paid with a Chrome Mox that holds a white card");
        assertFalse(castOffered(me, bears), "{1}{G} cannot: the Mox makes one white mana");
        forge.game.spellability.SpellAbility cast = lions.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");
        assertTrue(mox.isTapped(), "and the Mox paid for it");
    }

    /** Reflecting Pool makes the colors the seat's other lands could make, and counts for those. */
    @Test
    public void aLandThatReflectsTheSeatsOtherLandsCountsForTheirColors() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Reflecting Pool");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");
        forge.game.card.Card knight = put(game, me, forge.game.zone.ZoneType.Hand, "White Knight");

        assertTrue(castOffered(me, bears), "{1}{G}: the Forest and the Pool");
        assertFalse(castOffered(me, knight), "{W}{W}: the Pool reflects green only");
    }

    /**
     * A commander that was cast before costs {2} more from the command zone, and whether it is offered counts that.
     * Left out, a seat with two lands was offered its two-mana commander at four mana, tapped both lands and had the
     * engine refuse the cast, turn after turn.
     */
    @Test
    public void aCommanderIsOfferedOnlyWhenItsTaxCanBePaidToo() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Forest", "Plains", "Forest", "Plains"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card emmara = put(game, me, forge.game.zone.ZoneType.Command, "Emmara, Soul of the Accord");
        emmara.setCommander(true);
        me.addCommander(emmara);
        me.incCommanderCast(emmara);
        List<forge.game.card.Card> lands = new ArrayList<>();
        lands.add(put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest"));
        lands.add(put(game, me, forge.game.zone.ZoneType.Battlefield, "Plains"));

        assertFalse(castOffered(me, emmara), "{G}{W} and {2} tax is four mana: two lands do not pay it");

        lands.add(put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest"));
        lands.add(put(game, me, forge.game.zone.ZoneType.Battlefield, "Plains"));
        assertTrue(castOffered(me, emmara), "four lands do");
        forge.game.spellability.SpellAbility cast = new forge.llm.action.PriorityActionEnumerator().enumerate(me, Set.of()).actions().stream()
                .filter(a -> a.describe().contains("(#" + emmara.getId() + ")"))
                .map(a -> ((forge.llm.action.PriorityAction) a).spellAbility()).findFirst().orElseThrow();
        assertTrue(me.getController().playChosenSpellAbility(cast), "and the cast goes through");
        assertEquals(lands.stream().filter(forge.game.card.Card::isTapped).count(), 4L, "for four mana");
    }

    /**
     * Mana floating in the pool is shown by color and amount. The prompt once printed the pool object itself
     * ("forge.game.mana.ManaPool@2c7cac3a"), and a model with 34 white mana floating passed on a four-mana artifact
     * because it "had only one untapped Island".
     */
    @Test
    public void manaFloatingInThePoolIsShownByColorAndAmount() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Mishra's Workshop"));
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Mishra's Workshop");
        forge.game.card.Card top = put(game, me, forge.game.zone.ZoneType.Hand, "Sensei's Divining Top");
        forge.game.spellability.SpellAbility cast = top.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        assertTrue(me.getController().playChosenSpellAbility(cast), "the Top is cast with the Workshop");
        game.getStack().resolveStack();

        String mana = forge.llm.state.ManaSummary.describe(me);
        assertTrue(mana.contains("floating in your mana pool: 2 x {C}"), mana);
        assertTrue(mana.contains("lost when this step or phase ends"), mana);
        assertFalse(mana.contains("ManaPool@"), mana);
    }

    /** The question about the order of replacement effects says that the order can change the result. */
    @Test
    public void theQuestionAboutReplacementOrderSaysThatTheOrderMatters() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card constrictor = put(game, me, forge.game.zone.ZoneType.Battlefield, "Winding Constrictor");
        forge.game.card.Card menace = put(game, me, forge.game.zone.ZoneType.Battlefield, "Corpsejack Menace");
        List<forge.game.replacement.ReplacementEffect> effects = new ArrayList<>();
        effects.addAll(constrictor.getReplacementEffects());
        effects.addAll(menace.getReplacementEffects());
        assertTrue(effects.size() >= 2, "both cards have a replacement effect: " + effects);
        int before = agent.requests.size();

        me.getController().chooseSingleReplacementEffect(effects);

        assertTrue(agent.requests.size() > before, "the seat was asked");
        String prompt = agent.requests.get(agent.requests.size() - 1).prompt();
        assertTrue(prompt.contains("The order can change the result"), prompt);
        assertTrue(prompt.contains("work out what each order gives"), prompt);
    }

    /** One stub game between two LLM seats sharing an agent, logged to {@code log}; returns "winner, turn". */
    private static String twoSeatGame(DecisionAgent agent, EventLog log, long seed) {
        MyRandom.setRandom(new java.util.Random(seed));
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        final LlmPlayerConfig cfg1 = testConfig();
        cfg1.log = log;
        final LlmPlayerConfig cfg2 = testConfig();
        cfg2.log = log;
        List<RegisteredPlayer> players = List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM-1", agent, cfg1)),
                new RegisteredPlayer(d2).setPlayer(new LobbyPlayerLlm("LLM-2", agent, cfg2)));
        GameLauncher.Result result = GameLauncher.play(GameLauncher.newMatch(players), TIMEOUT_SECONDS);
        assertTrue(result.game().isGameOver());
        return result.game().getOutcome().getWinningLobbyPlayer().getName() + ", turn " + result.game().getPhaseHandler().getTurn();
    }

    /**
     * A logged game can be played again up to a point and continued from there: with the same seed and the logged
     * answers the game asks the same questions in the same order, so the replay never leaves the log, costs no
     * model call, and the agent that takes over finds the game exactly where the log had it.
     */
    @Test
    public void aLoggedGameIsPlayedAgainUpToAPointAndGoesOnFromThere() throws IOException {
        final EventLog log = EventLog.to(Files.createTempDirectory("llm-replay"));
        final String original = twoSeatGame(new forge.llm.agent.stub.HeuristicStubAgent(), log, 11);
        log.close();
        final List<String> lines = Files.readAllLines(log.folder().resolve("game-1.jsonl"), StandardCharsets.UTF_8);
        final List<Long> requests = new ArrayList<>();
        for (String line : lines) {
            final JsonObject e = JsonParser.parseString(line).getAsJsonObject();
            if ("request".equals(e.get("kind").getAsString())) {
                requests.add(e.get("seq").getAsLong());
            }
        }
        assertTrue(requests.size() > 20, "a game with enough decisions to cut in the middle: " + requests.size());
        final long point = requests.get(requests.size() / 2);

        final AtomicInteger liveDecisions = new AtomicInteger();
        final DecisionAgent stub = new forge.llm.agent.stub.HeuristicStubAgent();
        final DecisionAgent live = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                liveDecisions.incrementAndGet();
                return stub.decide(request);
            }

        };
        final List<String> problems = new ArrayList<>();
        final forge.llm.agent.ReplayAgent replay = new forge.llm.agent.ReplayAgent(lines, point, live, problems::add);
        final int logged = replay.remaining();

        final String again = twoSeatGame(replay, EventLog.OFF, 11);

        assertTrue(problems.isEmpty(), "the game left the log: " + problems);
        assertTrue(replay.handedOver(), "the live agent took over");
        assertEquals(replay.replayed(), logged, "every logged call before the point was answered from the log");
        assertEquals(liveDecisions.get(), requests.size() - requests.size() / 2, "the live agent got exactly the decisions from the point on");
        assertEquals(again, original, "and the same stub ends the game the same way");
    }

    /**
     * Mana of a color picked from the pool pays as much of the cost as it can, in one answer. Spent one mana per
     * answer, a twenty-mana spell paid from a full pool took twenty questions, and the payment was given up after
     * twelve: a seat with 27 blue mana floating could not cast its X spell.
     */
    @Test
    public void manaPickedFromThePoolPaysAsMuchOfTheCostAsItCan() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Spend {U}"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card source = put(game, me, forge.game.zone.ZoneType.Exile, "Island");
        for (int i = 0; i < 18; i++) {
            me.getManaPool().addMana(new forge.game.mana.Mana(forge.card.MagicColor.BLUE, source, null, me));
        }
        forge.game.card.Card draco = put(game, me, forge.game.zone.ZoneType.Hand, "Draco");
        forge.game.spellability.SpellAbility cast = draco.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertTrue(me.getController().playChosenSpellAbility(cast), "the sixteen-mana spell is cast from the pool");

        assertEquals(manaQuestions.size(), 1, "with one answer");
        assertEquals(me.getManaPool().totalMana(), 2, "and what the cost did not need is still floating");
        String option = manaQuestions.get(0).options().get(0).describe();
        assertTrue(option.contains("18 there") && option.contains("as much of the cost as it can"), option);
    }

    /**
     * A value for X that could be 5 or more is marked for the strategist and asked in one question with every number.
     * In a real game the reviewer chose X = 3 and X = 8 for a draw spell with 40 and 50 mana to spend.
     */
    @Test
    public void aLargeChoiceOfXIsMarkedForTheStrategistAndAskedInOneQuestion() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card zenith = put(game, me, forge.game.zone.ZoneType.Hand, "Blue Sun's Zenith");
        forge.game.spellability.SpellAbility cast = zenith.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        for (int i = 0; i < 6; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        }

        me.getController().announceRequirements(cast, 0, Integer.MAX_VALUE, "X");
        AgentRequest small = agent.requests.get(agent.requests.size() - 1);
        assertEquals(small.options().size(), 4, "six Islands pay for X up to 3: " + small.prompt());
        assertFalse(small.context().strategistFirst(), "a small X stays with the fast tiers");

        for (int i = 0; i < 54; i++) {
            put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        }
        int before = agent.requests.size();
        me.getController().announceRequirements(cast, 0, Integer.MAX_VALUE, "X");
        assertEquals(agent.requests.size(), before + 1, "one question, not a range and then a number");
        AgentRequest large = agent.requests.get(agent.requests.size() - 1);
        assertEquals(large.options().size(), 58, "sixty Islands pay for X up to 57, each number an option");
        assertTrue(large.context().strategistFirst(), "X could be 5 or more: for the strategist");
    }

    /**
     * The plan for a turn is made at the first decision of the turn, whichever step that is, and made again at the
     * first decision after the draw if the first one came before it. Made only from the main phase on, it left a
     * seat choosing X for its biggest spell in the upkeep with no plan for the turn.
     */
    @Test
    public void theTurnPlanIsMadeAtTheFirstDecisionOfTheTurnAndAgainAfterTheDraw() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.UPKEEP, me);

        me.getController().chooseSpellAbilityToPlay();
        List<PlanRequest> turnPlans = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).toList();
        assertEquals(turnPlans.size(), 1, "a decision in the upkeep has a plan for the turn");
        assertFalse(turnPlans.get(0).situation().contains("before your draw step"), turnPlans.get(0).situation());

        me.getController().chooseSpellAbilityToPlay();
        assertEquals(agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).count(), 1L, "one plan before the draw");

        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, me);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        me.getController().chooseSpellAbilityToPlay();
        turnPlans = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).toList();
        assertEquals(turnPlans.size(), 2, "and one more at the first decision after the draw");
        assertTrue(turnPlans.get(1).situation().contains("was made before your draw step"), turnPlans.get(1).situation());

        me.getController().chooseSpellAbilityToPlay();
        assertEquals(agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.TURN).count(), 2L, "and no third");
    }

    /**
     * In another player's turn the strategist plans once, at the seat's first decision with something to respond
     * with, and the prompt carries that plan. A seat whose only own turn lay before the opponent's extra turns let a
     * game-winning artifact resolve twice with a counterspell in hand and a plan written before the artifact was shown.
     */
    @Test
    public void theFirstResponseDecisionInAnOpponentsTurnGetsAPlan() {
        AuditingAgent agent = new AuditingAgent();
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.END_OF_TURN, opponent, 4);

        me.getController().chooseSpellAbilityToPlay();
        List<PlanRequest> responsePlans = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.RESPONSE).toList();
        assertEquals(responsePlans.size(), 1, "one plan at the first decision with a response to make");
        assertEquals(responsePlans.get(0).turn(), 4);
        assertTrue(responsePlans.get(0).situation().contains("Opt"), "the strategist sees the decision and its options");
        AgentRequest asked = agent.requests.get(agent.requests.size() - 1);
        assertTrue(asked.prompt().contains("PLAN-RESPONSE-T4"), "the decision is asked with the plan in the prompt: " + asked.prompt());

        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        me.getController().chooseSpellAbilityToPlay();
        assertEquals(agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.RESPONSE).count(), 1L, "one per turn");

        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.END_OF_TURN, opponent, 5);
        me.getController().chooseSpellAbilityToPlay();
        responsePlans = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.RESPONSE).toList();
        assertEquals(responsePlans.size(), 2, "the opponent's next turn, an extra one included, gets its own");
        assertEquals(responsePlans.get(1).turn(), 5);
        assertFalse(agent.planRequests.stream().anyMatch(r -> r.kind() == PlanRequest.Kind.TURN), "and no turn plan: it is not the seat's turn");
    }

    /** An agent whose plan comes with an answer to the decision it was made at: the option whose text holds {@code pick}. */
    private static final class PlanningAgent implements DecisionAgent {
        final String pick;
        final List<AgentRequest> decided = new ArrayList<>();
        final List<AgentRequest> noted = new ArrayList<>();
        final List<PlanRequest> plans = new ArrayList<>();

        PlanningAgent(String pick) {
            this.pick = pick;
        }

        @Override
        public forge.llm.agent.PlanAnswer planAndDecide(PlanRequest request) {
            plans.add(request);
            if (request.decision() == null) {
                return new forge.llm.agent.PlanAnswer("THE PLAN", null);
            }
            final int id = request.decision().options().stream().filter(o -> o.describe().contains(pick)).map(GameAction::id)
                    .findFirst().orElse(99);
            return new forge.llm.agent.PlanAnswer("THE PLAN", AgentChoice.of(id, "the strategist's reason"));
        }

        @Override
        public void noteDecided(AgentRequest request, AgentChoice choice) {
            noted.add(request);
        }

        @Override
        public AgentChoice decide(AgentRequest request) {
            decided.add(request);
            return AgentChoice.pass("the fast answer");
        }

    }

    /**
     * The strategist's plan is made at a decision and comes with its answer to that decision. The seat plays that
     * answer and asks no other model about it; the agent is told, so its conversations stay complete.
     */
    @Test
    public void theAnswerThatComesWithAPlanIsPlayedAndNoOtherModelIsAsked() {
        PlanningAgent agent = new PlanningAgent("Opt");
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        forge.game.card.Card opt = put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.END_OF_TURN, opponent, 4);

        List<forge.game.spellability.SpellAbility> chosen = me.getController().chooseSpellAbilityToPlay();

        PlanRequest response = agent.plans.stream().filter(r -> r.kind() == PlanRequest.Kind.RESPONSE).findFirst().orElseThrow();
        assertNotNull(response.decision(), "the plan is asked for with the decision");
        assertEquals(response.decision().minPicks(), 1);
        assertTrue(chosen != null && chosen.size() == 1 && chosen.get(0).getHostCard().equals(opt), "the strategist's choice is what the seat plays: " + chosen);
        assertTrue(agent.decided.isEmpty(), "no other model is asked about that decision");
        assertEquals(agent.noted.size(), 1, "and the agent is told what was decided");
        assertTrue(agent.noted.get(0).prompt().contains("THE PLAN"), "with the prompt the decision would have had");
        assertEquals(response.decision().sessionKey(), agent.noted.get(0).sessionKey(), "the plan is asked for in the decision's session");
        assertEquals(response.decision().newSession(), agent.noted.get(0).newSession());
    }

    /** An answer that comes with a plan and breaks the rules is refused like any other, and the usual models are asked. */
    @Test
    public void anAnswerThatComesWithAPlanAndIsNotLegalGoesToTheUsualModels() {
        PlanningAgent agent = new PlanningAgent("no option has this text");
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.END_OF_TURN, opponent, 4);

        me.getController().chooseSpellAbilityToPlay();

        LlmStats stats = ((LobbyPlayerLlm) me.getLobbyPlayer()).stats();
        assertEquals(stats.invalidAnswers.get(), 1, "id 99 is refused: " + stats);
        assertEquals(agent.decided.size(), 1, "and the decision is put to the usual models");
        assertTrue(agent.decided.get(0).context().attempt() > 0, "as a second try");
    }

    /** With response plans switched off, another player's turn asks the strategist for nothing. */
    @Test
    public void responsePlansCanBeSwitchedOff() {
        AuditingAgent agent = new AuditingAgent();
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[0][1]));
        LlmPlayerConfig cfg = testConfig();
        cfg.responsePlans = false;
        Game game = GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM", agent, cfg)),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)))).createGame();
        game.setAge(forge.game.GameStage.Play);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        put(game, me, forge.game.zone.ZoneType.Hand, "Opt");
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.END_OF_TURN, opponent, 4);

        me.getController().chooseSpellAbilityToPlay();

        assertFalse(agent.requests.isEmpty(), "the seat was asked");
        assertFalse(agent.planRequests.stream().anyMatch(r -> r.kind() == PlanRequest.Kind.RESPONSE));
    }

    /** A game in the seat's declare-attackers step with a Juggernaut ("attacks each combat if able") and a Grizzly Bears. */
    private static forge.game.card.Card juggernautMustAttack(Game game) {
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        forge.game.card.Card juggernaut = put(game, me, forge.game.zone.ZoneType.Battlefield, "Juggernaut");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Grizzly Bears");
        put(game, opponent, forge.game.zone.ZoneType.Battlefield, "Colossal Dreadmaw");
        game.getAction().checkStaticAbilities();
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, me);
        return juggernaut;
    }

    /**
     * When a creature has to attack, the question says so instead of offering "NONE", and an answer that leaves the
     * creature home is refused with the creature's name.
     */
    @Test
    public void aCreatureThatMustAttackIsNamedInTheQuestionAndInTheRefusal() {
        final List<AgentRequest> attackQuestions = new ArrayList<>();
        final DecisionAgent stayHomeThenObey = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.kind() != DecisionKind.ATTACK) {
                    return AgentChoice.of(request.options().get(0).id(), "");
                }
                attackQuestions.add(request);
                if (attackQuestions.size() == 1) {
                    return new AgentChoice(List.of(), "everything stays home");
                }
                return AgentChoice.of(request.options().stream().filter(o -> o.describe().contains("Juggernaut")).findFirst().orElseThrow().id(),
                        "the Juggernaut attacks");
            }

        };
        Game game = gameInTheSeatsMainPhase(stayHomeThenObey);
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card juggernaut = juggernautMustAttack(game);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);

        me.getController().declareAttackers(me, combat);

        assertEquals(attackQuestions.size(), 2, "the first answer was refused and the question asked again");
        String first = attackQuestions.get(0).prompt();
        assertFalse(first.contains("or NONE to not attack"), "NONE is not a legal answer here: " + first);
        assertTrue(first.contains("NONE is not allowed"), first);
        String second = attackQuestions.get(1).prompt();
        assertTrue(second.contains("Juggernaut (#" + juggernaut.getId() + ") must attack this turn and was left out"), second);
        assertTrue(combat.isAttacking(juggernaut), "the second answer stands");
    }

    /** The stub that stands in for a model attacks with a creature that must attack, however unsafe that looks to it. */
    @Test
    public void theStubAttacksWithACreatureThatMust() {
        Game game = gameInTheSeatsMainPhase(new forge.llm.agent.stub.HeuristicStubAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card juggernaut = juggernautMustAttack(game);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);

        me.getController().declareAttackers(me, combat);

        LlmStats stats = ((LobbyPlayerLlm) me.getLobbyPlayer()).stats();
        assertTrue(combat.isAttacking(juggernaut), "the Juggernaut attacks");
        assertEquals(stats.invalidAnswers.get(), 0, "and the stub's answer was accepted as given: " + stats);
        assertEquals(stats.defaults.get(), 0, stats.toString());
    }

    /**
     * The game plan is asked for once the seat holds its opening hand. The seat that chooses who plays first is asked
     * that before any card is dealt; a plan made then would be written without the hand, as it was in real games.
     */
    @Test
    public void theGamePlanIsWrittenWithTheOpeningHandInView() {
        boolean choseWhoStarts = false;
        for (long seed : new long[] {5, 11, 13, 17, 23, 29}) {
            AuditingAgent agent = new AuditingAgent();
            play(agent, testConfig(), DECK_PAIRS[0], seed);
            choseWhoStarts |= agent.requests.stream().anyMatch(r -> r.prompt().contains("You choose who plays first"));
            PlanRequest gamePlan = agent.planRequests.stream().filter(r -> r.kind() == PlanRequest.Kind.GAME).findFirst().orElseThrow();
            assertTrue(gamePlan.situation().contains("## Your hand"), gamePlan.situation());
            assertFalse(gamePlan.situation().contains("## Your hand\n(empty)"),
                    "seed " + seed + ": the game plan was asked for before the hand was dealt:\n" + gamePlan.situation());
        }
        assertTrue(choseWhoStarts, "in none of these games did the seat choose who starts: the test saw nothing");
    }

    /**
     * After a mulligan Forge has the cards put on the bottom at once and only then asks whether to keep what is left.
     * The question for the bottom cards must say so, not "You kept the hand".
     */
    @Test
    public void theQuestionForTheBottomCardsDoesNotSayTheHandWasKept() {
        final AuditingAgent inner = new AuditingAgent();
        final List<AgentRequest> seen = new ArrayList<>();
        final boolean[] mulliganed = new boolean[1];
        final DecisionAgent oneMulligan = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                seen.add(request);
                if (!mulliganed[0] && request.prompt().contains("Keep it, or mulligan")) {
                    mulliganed[0] = true;
                    return AgentChoice.of(request.options().stream().filter(o -> o.describe().contains("Mulligan")).findFirst().orElseThrow().id(),
                            "one mulligan for the test");
                }
                return inner.decide(request);
            }

        };
        play(oneMulligan, testConfig(), DECK_PAIRS[0], 5);

        int bottom = -1;
        for (int i = 0; i < seen.size(); i++) {
            if (seen.get(i).prompt().contains("to put on the bottom of your library")) {
                bottom = i;
                break;
            }
        }
        assertTrue(bottom >= 0, "a mulligan was taken, so cards go to the bottom");
        String prompt = seen.get(bottom).prompt();
        assertFalse(prompt.contains("You kept the hand"), prompt);
        assertTrue(prompt.contains("You took a mulligan"), prompt);
        assertTrue(seen.subList(bottom + 1, seen.size()).stream().anyMatch(r -> r.prompt().contains("Keep it, or mulligan")),
                "the keep-or-mulligan question comes after the bottom cards, as the prompt says");
    }

    /**
     * What is decided before the first turn (a companion, who plays first, a mulligan, the cards to put back) is decided
     * once and shapes the whole game, so it is marked for the strategist. In a real game the reviewer turned down a
     * companion the deck qualified for, having misread the deck's mana values.
     */
    @Test
    public void decisionsBeforeTheFirstTurnAreMarkedForTheStrategist() {
        final AuditingAgent inner = new AuditingAgent();
        final List<AgentRequest> seen = new ArrayList<>();
        final DecisionAgent recording = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                seen.add(request);
                return inner.decide(request);
            }

        };
        play(recording, testConfig(), DECK_PAIRS[0], 5);

        final List<AgentRequest> before = seen.stream().filter(r -> r.context().turn() == 0).toList();
        final List<AgentRequest> after = seen.stream().filter(r -> r.context().turn() > 0).toList();
        assertFalse(before.isEmpty(), "the seat is asked something before the first turn");
        assertTrue(before.stream().allMatch(r -> r.context().strategistFirst()),
                "every decision before the first turn goes to the strategist: " + before.stream().map(r -> r.context().headline()).toList());
        assertFalse(after.isEmpty());
        assertTrue(after.stream().noneMatch(r -> r.context().strategistFirst()), "and the turns themselves are routed as before");
    }

    /** An agent that answers a mana payment with the sources named, in that order, and anything else with its first option. */
    private static DecisionAgent payingWith(List<AgentRequest> manaQuestions, String... sourcesInOrder) {
        return new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.prompt().contains("choose the mana to use")) {
                    manaQuestions.add(request);
                    final List<Integer> ids = new ArrayList<>();
                    for (String name : sourcesInOrder) {
                        request.options().stream().filter(o -> o.describe().startsWith(name) && !ids.contains(o.id()))
                                .findFirst().ifPresent(o -> ids.add(o.id()));
                    }
                    return new AgentChoice(ids, "these, in this order");
                }
                return AgentChoice.of(request.options().get(0).id(), "");
            }

        };
    }

    /**
     * Every source the model picks is used when it can pay part of the cost. A model that pays {2}{C} with Grim
     * Monolith and Mox Emerald wants green mana spent (Void Mirror counters a spell no colored mana was spent on); the
     * Monolith's three colorless must not pay the whole cost and leave the Mox untapped, as happened in a real game.
     */
    @Test
    public void everyPickedSourceIsUsedWhenItCanPayPartOfTheCost() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Grim Monolith", "Mox Emerald"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card monolith = put(game, me, forge.game.zone.ZoneType.Battlefield, "Grim Monolith");
        forge.game.card.Card emerald = put(game, me, forge.game.zone.ZoneType.Battlefield, "Mox Emerald");
        forge.game.card.Card jet = put(game, me, forge.game.zone.ZoneType.Battlefield, "Mox Jet");
        forge.game.card.Card raker = put(game, me, forge.game.zone.ZoneType.Hand, "Glaring Fleshraker");
        forge.game.spellability.SpellAbility cast = raker.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");

        assertTrue(monolith.isTapped(), "the Monolith pays the colorless symbol");
        assertTrue(emerald.isTapped(), "the Mox was picked and can pay generic mana: it is used");
        assertFalse(jet.isTapped(), "a source that was not picked is left alone");
        String monolithOption = manaQuestions.get(0).options().stream().map(GameAction::describe)
                .filter(d -> d.startsWith("Grim Monolith")).findFirst().orElse("");
        assertTrue(monolithOption.contains("makes 3 x {C}"), "the option says how much the source makes: " + monolithOption);
        assertTrue(manaQuestions.get(0).prompt().contains("A source that makes several mana at once is used last"),
                "the payment says in which order the sources are used: " + manaQuestions.get(0).prompt());
    }

    /**
     * A model that names every source it has loses nothing by it: sources are used until the cost is paid and the rest
     * stay untapped.
     */
    @Test
    public void sourcesBeyondTheCostStayUntapped() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(payingWith(manaQuestions, "Forest", "Mountain", "Mountain", "Mountain"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card forest = put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        List<forge.game.card.Card> mountains = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            mountains.add(put(game, me, forge.game.zone.ZoneType.Battlefield, "Mountain"));
        }
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");
        forge.game.spellability.SpellAbility cast = bears.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");

        assertTrue(forest.isTapped(), "the Forest pays the green symbol");
        assertEquals(mountains.stream().filter(forge.game.card.Card::isTapped).count(), 1L, "one Mountain pays {1}, two stay untapped");
    }

    /** An agent that gives each mana payment the next of {@code answers} (the last one again after that): "" picks nothing. */
    private static DecisionAgent answeringPayments(List<AgentRequest> manaQuestions, String... answers) {
        return new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.prompt().contains("choose the mana to use")) {
                    final String answer = answers[Math.min(manaQuestions.size(), answers.length - 1)];
                    manaQuestions.add(request);
                    final List<Integer> ids = new ArrayList<>();
                    if (!answer.isEmpty()) {
                        request.options().stream().filter(o -> o.describe().startsWith(answer)).findFirst().ifPresent(o -> ids.add(o.id()));
                    }
                    return new AgentChoice(ids, "paying with the Forest");
                }
                return AgentChoice.of(request.options().get(0).id(), "");
            }

        };
    }

    /**
     * An answer that picks nothing does not give the payment up. In a real game the reviewer chose to exile a
     * Griselbrand, answered the payment with a reason that named a land and no id, and the spell was dropped. Giving a
     * payment up is an option of its own, and an empty answer is asked again like any other answer that picks too few.
     */
    @Test
    public void aPaymentAnsweredWithNothingIsAskedAgainAndNotGivenUp() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(answeringPayments(manaQuestions, "", "Forest"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card forest = put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");
        forge.game.spellability.SpellAbility cast = bears.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast after the payment was asked again");

        assertTrue(forest.isTapped(), "the Forest named in the second answer pays");
        assertTrue(manaQuestions.size() >= 2, "the empty answer was not taken as giving up: asked " + manaQuestions.size() + " time(s)");
        final AgentRequest first = manaQuestions.get(0);
        assertEquals(first.minPicks(), 1, "a payment needs at least one pick");
        assertTrue(first.options().stream().anyMatch(o -> o.describe().startsWith("Give this payment up")),
                "giving up is an option of its own: " + first.options().stream().map(GameAction::describe).toList());
        assertFalse(first.prompt().contains("Picking nothing cancels"), first.prompt());
    }

    /** Picked beside a way to pay, the option to give up is left aside: an answer that names sources means to pay. */
    @Test
    public void givingUpPickedBesideAWayToPayStillPays() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        final DecisionAgent everyOption = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.prompt().contains("choose the mana to use")) {
                    manaQuestions.add(request);
                    return new AgentChoice(request.options().stream().map(GameAction::id).toList(), "all of it");
                }
                return AgentChoice.of(request.options().get(0).id(), "");
            }

        };
        Game game = gameInTheSeatsMainPhase(everyOption);
        forge.game.player.Player me = llmSeat(game);
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");
        forge.game.spellability.SpellAbility cast = bears.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertTrue(me.getController().playChosenSpellAbility(cast), "the spell is cast");
        assertTrue(manaQuestions.get(0).options().stream().anyMatch(o -> o.describe().startsWith("Give this payment up")),
                "the answer held the option to give up: " + manaQuestions.get(0).options().stream().map(GameAction::describe).toList());
    }

    /** The option to give a payment up drops the spell and taps nothing. */
    @Test
    public void aPaymentCanBeGivenUpWithItsOwnOption() {
        final List<AgentRequest> manaQuestions = new ArrayList<>();
        Game game = gameInTheSeatsMainPhase(answeringPayments(manaQuestions, "Give this payment up"));
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card forest = put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        forge.game.card.Card second = put(game, me, forge.game.zone.ZoneType.Battlefield, "Forest");
        forge.game.card.Card bears = put(game, me, forge.game.zone.ZoneType.Hand, "Grizzly Bears");
        forge.game.spellability.SpellAbility cast = bears.getFirstSpellAbility();
        cast.setActivatingPlayer(me);

        assertFalse(me.getController().playChosenSpellAbility(cast), "the spell is not cast");

        assertEquals(manaQuestions.size(), 1, "one answer gives the payment up");
        assertTrue(manaQuestions.get(0).options().stream().anyMatch(o -> o.describe().startsWith("Give this payment up")), "by its own option");
        assertFalse(forest.isTapped() || second.isTapped(), "and nothing is tapped");
        assertTrue(bears.isInZone(forge.game.zone.ZoneType.Hand), "the card is back in hand");
    }

    /**
     * An ability whose cost taps its own source cannot be paid for with that source's mana. In a real game Cephalid
     * Coliseum's "{U}, {T}, sacrifice" was offered with the Coliseum as the seat's only untapped blue source, and the
     * engine refused the activation.
     */
    @Test
    public void anAbilityThatTapsItsSourceIsNotPaidForWithThatSourcesMana() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.card.Card coliseum = put(game, me, forge.game.zone.ZoneType.Battlefield, "Cephalid Coliseum");
        for (int i = 0; i < 7; i++) {
            put(game, me, forge.game.zone.ZoneType.Graveyard, "Swamp"); // threshold
        }
        assertFalse(castOffered(me, coliseum), "the Coliseum is the only source of {U}, and the cost taps it");
        put(game, me, forge.game.zone.ZoneType.Battlefield, "Island");
        assertTrue(castOffered(me, coliseum), "with an Island for the {U} the ability is offered");
    }

    private static boolean castOffered(forge.game.player.Player me, forge.game.card.Card card) {
        me.getGame().getAction().checkStaticAbilities();
        return offers(new forge.llm.action.PriorityActionEnumerator().enumerate(me, Set.of()).actions(), card);
    }

    /**
     * Whether a spell is offered rests on an estimate of the mana the seat can make and of what the spell costs.
     * Three ways that estimate was too generous, each of which had the engine refuse an offered cast.
     */
    @Test
    public void aSpellTheSeatCannotPayForIsNotOffered() {
        final forge.game.zone.ZoneType field = forge.game.zone.ZoneType.Battlefield;
        final forge.game.zone.ZoneType hand = forge.game.zone.ZoneType.Hand;

        // a land that makes one mana for each artifact makes none without an artifact
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        put(game, me, field, "Tolarian Academy");
        forge.game.card.Card key = put(game, me, hand, "Manifold Key");
        assertFalse(castOffered(me, key), "Tolarian Academy with no artifact makes no mana");
        put(game, me, field, "Ornithopter");
        assertTrue(castOffered(me, key), "with one artifact it makes {U}");

        // a card cannot pay for itself with the mana ability it has in hand
        game = gameInTheSeatsMainPhase(new AuditingAgent());
        me = llmSeat(game);
        put(game, me, field, "Forest");
        forge.game.card.Card guide = put(game, me, hand, "Elvish Spirit Guide");
        put(game, me, hand, "Elvish Spirit Guide");
        assertFalse(castOffered(me, guide), "a Forest and the other Guide are two mana for a spell that costs three");
        put(game, me, field, "Forest");
        assertTrue(castOffered(me, guide), "two Forests and the other Guide pay {2}{G}");

        // a cost another card raises
        game = gameInTheSeatsMainPhase(new AuditingAgent());
        me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(llmSeat(p.getGame()))).findFirst().orElseThrow();
        put(game, opponent, field, "Thorn of Amethyst");
        for (int i = 0; i < 3; i++) {
            put(game, me, field, "Island");
        }
        forge.game.card.Card divination = put(game, me, hand, "Divination");
        assertFalse(castOffered(me, divination), "{2}{U} costs {3}{U} under Thorn of Amethyst: three Islands are not enough");
        put(game, me, field, "Island");
        assertTrue(castOffered(me, divination), "four Islands pay it");
    }

    /**
     * A source that costs mana itself counts only when that cost can be paid: Fetid Heath turns {W/B} into two mana,
     * and with nothing but Mountains beside it there is no white or black mana to start it with. In a game the seat
     * was offered a {2}{B} spell on a Fetid Heath and two Mountains, and the engine refused the cast.
     */
    @Test
    public void aSourceWhoseOwnCostCannotBePaidMakesNoMana() {
        final forge.game.zone.ZoneType field = forge.game.zone.ZoneType.Battlefield;
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        put(game, me, field, "Fetid Heath");
        put(game, me, field, "Mountain");
        put(game, me, field, "Mountain");
        forge.game.card.Card yahenni = put(game, me, forge.game.zone.ZoneType.Hand, "Yahenni, Undying Partisan");
        assertFalse(castOffered(me, yahenni), "red mana cannot pay the Heath's {W/B}, so nothing makes the {B} of {2}{B}");

        game = gameInTheSeatsMainPhase(new AuditingAgent());
        me = llmSeat(game);
        put(game, me, field, "Fetid Heath");
        put(game, me, field, "Plains");
        put(game, me, field, "Mountain");
        yahenni = put(game, me, forge.game.zone.ZoneType.Hand, "Yahenni, Undying Partisan");
        assertTrue(castOffered(me, yahenni), "the Plains pays the Heath's cost, the Heath makes {B}{B}, the Mountain the rest");
    }

    /** The opponent attacks the LLM seat with the named creatures; the seat has the named creatures to block with. */
    private record Attack(Game game, forge.game.player.Player me, forge.game.combat.Combat combat,
                          List<forge.game.card.Card> attackers, List<forge.game.card.Card> blockers) {
    }

    private static Attack attackOnTheSeat(DecisionAgent agent, int life, List<String> attackers, List<String> blockers) {
        Game game = gameInTheSeatsMainPhase(agent);
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        me.setLife(life, null);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS, opponent);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(opponent);
        List<forge.game.card.Card> attacking = new ArrayList<>();
        for (String name : attackers) {
            forge.game.card.Card c = put(game, opponent, forge.game.zone.ZoneType.Battlefield, name);
            combat.addAttacker(c, me);
            attacking.add(c);
        }
        List<forge.game.card.Card> blocking = new ArrayList<>();
        for (String name : blockers) {
            blocking.add(put(game, me, forge.game.zone.ZoneType.Battlefield, name));
        }
        return new Attack(game, me, combat, attacking, blocking);
    }

    /**
     * The block question carries the arithmetic the game itself would do: what the attack deals if nothing blocks, and
     * for each possible block which of the two creatures dies. A model that works this out in its head gets it wrong
     * now and then (a 1/1 "survives" 1 damage).
     */
    @Test
    public void theBlockQuestionSaysWhatTheAttackDealsAndWhoDiesInEachBlock() {
        final AuditingAgent agent = new AuditingAgent();
        final Attack a = attackOnTheSeat(agent, 20, List.of("Grizzly Bears"), List.of("Llanowar Elves", "Giant Spider"));

        a.me().getController().declareBlockers(a.me(), a.combat());

        final AgentRequest asked = agent.requests.stream().filter(r -> r.kind() == DecisionKind.BLOCK).findFirst().orElseThrow();
        assertTrue(asked.prompt().contains("If you block nothing, the attackers deal 2 combat damage to you: your life goes from 20 to 18."),
                asked.prompt());
        String elves = "";
        String spider = "";
        for (GameAction option : asked.options()) {
            if (option.describe().contains("(#" + a.blockers().get(0).getId() + ")")) {
                elves = option.describe();
            } else if (option.describe().contains("(#" + a.blockers().get(1).getId() + ")")) {
                spider = option.describe();
            }
        }
        assertTrue(elves.contains("your blocker dies, the attacker survives"), "a 1/1 in front of a 2/2: " + elves);
        assertTrue(spider.contains("your blocker survives, the attacker dies"), "a 2/4 in front of a 2/2: " + spider);
    }

    /** The arithmetic behind the block question, keyword by keyword. */
    @Test
    public void combatArithmeticCountsFirstStrikeDoubleStrikeDeathtouchTrampleAndIndestructible() {
        Game game = gameInTheSeatsMainPhase(new AuditingAgent());
        forge.game.player.Player me = llmSeat(game);
        forge.game.player.Player opponent = game.getPlayers().stream().filter(p -> !p.equals(me)).findFirst().orElseThrow();
        final forge.game.zone.ZoneType field = forge.game.zone.ZoneType.Battlefield;
        forge.game.card.Card bears = put(game, opponent, field, "Grizzly Bears");
        forge.game.card.Card wurm = put(game, opponent, field, "Craw Wurm");
        forge.game.card.Card knight = put(game, opponent, field, "White Knight");
        forge.game.card.Card elves = put(game, me, field, "Llanowar Elves");
        forge.game.card.Card rats = put(game, me, field, "Typhoid Rats");
        forge.game.card.Card myr = put(game, me, field, "Darksteel Myr");
        forge.game.card.Card myBears = put(game, me, field, "Grizzly Bears");

        assertEquals(forge.llm.action.CombatMath.duel(bears, elves), new forge.llm.action.CombatMath.Duel(true, false), "2/2 into 1/1");
        assertEquals(forge.llm.action.CombatMath.duel(wurm, rats), new forge.llm.action.CombatMath.Duel(true, true), "deathtouch kills the 6/4");
        assertEquals(forge.llm.action.CombatMath.duel(knight, myBears), new forge.llm.action.CombatMath.Duel(true, false),
                "first strike kills the 2/2 before it deals damage");
        assertEquals(forge.llm.action.CombatMath.duel(wurm, myr), new forge.llm.action.CombatMath.Duel(false, false), "indestructible");

        // a 2/2 with double strike and trample, blocked by a 1/1: 1 tramples over in the first step, all 2 in the second
        bears.addChangedCardKeywords(List.of("Double Strike", "Trample"), null, false, game.getNextTimestamp(), null);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(opponent);
        combat.addAttacker(bears, me);
        combat.addAttacker(wurm, me);
        assertEquals(forge.llm.action.CombatMath.damageTo(me, combat), 4 + 6, "unblocked: the double striker deals 2 twice");
        combat.addBlocker(bears, elves);
        assertEquals(forge.llm.action.CombatMath.damageTo(me, combat), 3 + 6, "blocked by a 1/1 it still tramples for 1, then 2");
        combat.addBlocker(wurm, myr);
        assertEquals(forge.llm.action.CombatMath.damageTo(me, combat), 3, "a blocked attacker without trample deals nothing to the player");
    }

    private static DecisionAgent noBlocksFirstThenTheFirstBlock(List<AgentRequest> blockQuestions) {
        return new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (request.kind() != DecisionKind.BLOCK) {
                    return AgentChoice.of(request.options().get(0).id(), "");
                }
                blockQuestions.add(request);
                return blockQuestions.size() == 1 ? AgentChoice.none("Blocking is the only way to live, so I block.")
                        : AgentChoice.of(request.options().get(0).id(), "block it");
            }

        };
    }

    /**
     * The block question gives the figures, and the decision is the model's: an answer that loses the game stands,
     * also when a block would have saved the seat. Forge supplies the rules, the state and the arithmetic; it does not
     * judge the play.
     */
    @Test
    public void aBlockAnswerStandsEvenWhenItLosesTheGame() {
        final List<AgentRequest> blockQuestions = new ArrayList<>();
        final Attack a = attackOnTheSeat(noBlocksFirstThenTheFirstBlock(blockQuestions), 2, List.of("Grizzly Bears"), List.of("Giant Spider"));

        a.me().getController().declareBlockers(a.me(), a.combat());

        assertEquals(blockQuestions.size(), 1, "asked once");
        assertTrue(blockQuestions.get(0).prompt().contains("your life goes from 2 to 0, and you lose the game"), "the figures were given: "
                + blockQuestions.get(0).prompt());
        assertTrue(a.combat().getBlockers(a.attackers().get(0)).isEmpty(), "no blocks, as the model answered");
    }

    private static forge.game.player.Player llmSeat(Game game) {
        return game.getPlayers().stream().filter(p -> p.getName().equals("LLM")).findFirst().orElseThrow();
    }

    /**
     * A model with a small context window overflows as a turn grows: the agent says so, the controller throws the
     * conversation away and carries on in a fresh session with a compact full prompt.
     */
    @Test
    public void anOverflowingConversationIsRestartedWithACompactPromptAndTheGameCarriesOn() {
        AuditingAgent inner = new AuditingAgent();
        DecisionAgent overflowing = new DecisionAgent() {
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (!request.newSession()) {
                    throw new forge.llm.agent.ContextOverflowException("conversation too long");
                }
                return inner.decide(request);
            }

        };
        Played p = play(overflowing, testConfig(), DECK_PAIRS[0], 17);

        assertTrue(p.stats().contextRestarts.get() > 0, p.stats().toString());
        assertEquals(p.stats().defaults.get(), 0, "restarting is not a failure: " + p.stats());
        assertEquals(p.stats().failedExecutions.get(), 0, p.stats().toString());
        boolean sawCompact = false;
        for (AgentRequest r : inner.requests) {
            assertTrue(r.newSession(), "after the restart every request that got through was a full prompt");
            if (r.prompt().contains("only the most recent events")) {
                sawCompact = true;
                assertFalse(r.prompt().contains("## Cards still in your library"), "compact prompts drop the library listing");
                assertTrue(r.prompt().contains("# YOUR DECK"), "but keep the decklist");
            }
        }
        assertTrue(sawCompact, "restarted sessions must use the compact prompt");
    }

    /**
     * Commander: 40 life, a command zone, commander damage and tax, and several opponents - the table the Forge GUI
     * sets up for a multiplayer Commander game. Two seats are LLM-driven (stub agents), two are the built-in AI.
     */
    @Test
    public void aFourPlayerCommanderGameWithTwoLlmSeatsRunsToCompletionAndShowsCommanderInformation() {
        MyRandom.setRandom(new java.util.Random(21));
        List<forge.llm.run.Seat.Kind> kinds = List.of(forge.llm.run.Seat.Kind.LLM, forge.llm.run.Seat.Kind.AI,
                forge.llm.run.Seat.Kind.LLM, forge.llm.run.Seat.Kind.AI);
        List<forge.llm.run.Seat> seats = forge.llm.run.MatchSetup.seats(forge.llm.run.RunOptions.parse(new String[0]),
                forge.llm.run.Format.COMMANDER, kinds);
        AuditingAgent first = new AuditingAgent();
        AuditingAgent second = new AuditingAgent();
        forge.llm.run.MatchSetup.Table table = forge.llm.run.MatchSetup.table(forge.llm.run.Format.COMMANDER, seats,
                seat -> seat == seats.get(0) ? first : second, LlmGameIntegrationTest::testConfig);

        GameLauncher.Result result = GameLauncher.play(GameLauncher.newMatch(table.players(), forge.llm.run.Format.COMMANDER), 420);

        assertFalse(result.timedOut(), "the game hit the time limit");
        assertTrue(result.game().isGameOver());
        for (forge.llm.control.LobbyPlayerLlm llm : table.llmSeats()) {
            LlmStats stats = llm.stats();
            assertTrue(stats.consultations.get() > 0, llm.getName() + " " + stats);
            assertEquals(stats.failedExecutions.get(), 0, "an offered action failed - " + llm.getName() + " " + stats);
            assertEquals(stats.invalidAnswers.get(), 0, llm.getName() + " " + stats);
            assertEquals(stats.defaults.get(), 0, llm.getName() + " " + stats);
        }

        AgentRequest opening = first.requests.stream().filter(AgentRequest::newSession).findFirst().orElseThrow();
        assertTrue(opening.prompt().contains("Format: Commander"), "the format is named");
        assertTrue(opening.prompt().contains("Commander rules:"), "rules reminder for the model");
        assertTrue(opening.prompt().contains("There are 3 opponents"), "multiplayer hint");
        assertTrue(opening.prompt().contains("life 40"), "Commander starting life");
        assertEquals(opening.prompt().split("### OPPONENT", -1).length - 1, 3, "every opponent is shown");
        assertTrue(opening.prompt().contains("Commander: "), "each player's commander is listed with its zone and cast count");
        assertTrue(opening.prompt().contains("Commander:\n"), "the decklist has a commander section");

        // with several opponents an attacker can pick whom to attack: some attack request offered more than one defender
        int mostDefenders = 0;
        for (AgentRequest r : first.requests) {
            if (r.kind() == DecisionKind.ATTACK) {
                long defenders = r.options().stream().map(GameAction::describe).map(d -> d.substring(d.indexOf("-> ")))
                        .distinct().count();
                mostDefenders = (int) Math.max(mostDefenders, defenders);
            }
        }
        boolean everAttacked = first.requests.stream().anyMatch(r -> r.kind() == DecisionKind.ATTACK);
        assertTrue(!everAttacked || mostDefenders >= 2, "attack requests offered at most " + mostDefenders + " defender(s)");
    }

    /** The random-action agent at a Commander table: command-zone casts, commander tax and several defenders. */
    @Test
    public void whateverTheAgentPicksInACommanderGameTheEnginePlaysIt() {
        for (long seed = 31; seed <= 31; seed++) {
            final long chaosSeed = seed;
            MyRandom.setRandom(new java.util.Random(seed));
            List<forge.llm.run.Seat> seats = forge.llm.run.MatchSetup.seats(forge.llm.run.RunOptions.parse(new String[0]),
                    forge.llm.run.Format.COMMANDER, List.of(forge.llm.run.Seat.Kind.LLM, forge.llm.run.Seat.Kind.AI, forge.llm.run.Seat.Kind.AI));
            forge.llm.run.MatchSetup.Table table = forge.llm.run.MatchSetup.table(forge.llm.run.Format.COMMANDER, seats,
                    seat -> new ChaosAgent(chaosSeed), () -> {
                        LlmPlayerConfig cfg = testConfig();
                        cfg.maxConsultationsPerTurn = 12; // a random player dithers; keep the game moving
                        return cfg;
                    });

            GameLauncher.Result result = GameLauncher.play(GameLauncher.newMatch(table.players(), forge.llm.run.Format.COMMANDER), 90);

            LlmStats stats = table.llmSeats().get(0).stats();
            assertTrue(stats.consultations.get() > 0, "seed " + seed + ": " + stats);
            assertEquals(stats.failedExecutions.get(), 0, "an offered action could not be played (seed " + seed + "): " + stats);
            // A random agent can still be told "no" - e.g. one blocker for an attacker that needs two - and then the
            // built-in AI decides: invalid answers and fallbacks are legitimate here. A Commander game with a passive
            // player can also simply go on for a long time, so the game need not finish; what must never happen is an
            // offered action that cannot be played, or a game that stops making progress.
            assertTrue(result.game().getPhaseHandler().getTurn() >= 8 || !result.timedOut(),
                    "seed " + seed + ": the game only reached turn " + result.game().getPhaseHandler().getTurn() + " - it looks stuck");
        }
    }

    @Test
    public void aPassOnlyAgentCanNeverWedgeTheGame() {
        Played p = play(new PassOnlyStubAgent(), testConfig(), DECK_PAIRS[1], 9);
        assertEquals(p.stats().failedExecutions.get(), 0);
    }

    /** A time limit of 0 is no limit: the game is played to its end. */
    @Test
    public void aGameWithNoTimeLimitIsPlayedToItsEnd() {
        MyRandom.setRandom(new java.util.Random(9));
        Deck d1 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[1][0]));
        Deck d2 = DeckSerializer.fromFile(new File(PRECONS + DECK_PAIRS[1][1]));
        GameLauncher.Result result = GameLauncher.play(GameLauncher.newMatch(List.of(
                new RegisteredPlayer(d1).setPlayer(new LobbyPlayerLlm("LLM", new PassOnlyStubAgent(), testConfig())),
                new RegisteredPlayer(d2).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1)))), 0);
        assertFalse(result.timedOut(), "no limit was set");
        assertNotNull(result.game().getOutcome());
        assertFalse(result.game().getOutcome().isDraw(), "the game was played out");
    }

    @Test
    public void theConsultationBudgetCapsModelCalls() {
        AuditingAgent agent = new AuditingAgent();
        LlmPlayerConfig cfg = testConfig();
        cfg.maxConsultationsPerTurn = 2;
        Played p = play(agent, cfg, DECK_PAIRS[1], 13);
        // at most 2 consultations per turn, and at most one turn per player-turn-number
        int turns = p.game().getPhaseHandler().getTurn();
        assertTrue(p.stats().consultations.get() <= 2 * turns, p.stats() + " over " + turns + " turns");
        assertTrue(p.stats().autoPassedByGate.get() > 0, "the budget should have gated some windows: " + p.stats());
    }

    /**
     * The opening hand, mana payment and the engine's other questions go to the agent: the mulligan is asked before
     * turn 1, mana is paid source by source with one way that pays marked, and the stub's answers are accepted.
     */
    @Test
    public void mulligansManaAndOtherChoicesGoToTheAgent() {
        AuditingAgent agent = new AuditingAgent();
        Played p = play(agent, testConfig(), DECK_PAIRS[0], 5);
        String ctx = p.stats().toString();
        assertTrue(agent.requests.stream().anyMatch(r -> r.kind() == DecisionKind.CHOICE && r.context().turn() == 0
                && r.prompt().contains("Keep")), "the opening hand is put to the agent - " + ctx);
        List<AgentRequest> mana = agent.requests.stream()
                .filter(r -> r.kind() == DecisionKind.CHOICE && r.prompt().contains("choose the mana to use")).toList();
        assertFalse(mana.isEmpty(), "spells were paid for by the agent - " + ctx);
        assertTrue(mana.stream().anyMatch(r -> r.prompt().contains("One way that pays")), "a way to pay is marked");
        assertTrue(p.stats().manaPayments.get() > 0, ctx);
        assertTrue(p.stats().choices.get() > 0, ctx);
        assertEquals(p.stats().invalidAnswers.get(), 0, ctx);
        assertEquals(p.stats().defaults.get(), 0, ctx);
    }

    /**
     * Mana sources that cost mana themselves (here two Azorius Signets) are offered when paying, and paying with one
     * asks for its own {1} in a payment of its own.
     */
    @Test
    public void signetsAreOfferedAndPaidFor() {
        AuditingAgent agent = new AuditingAgent();
        Played p = play(agent, testConfig(), new String[] {"Azorius Guild Kit.dck", "Boros Guild Kit.dck"}, 5);
        String ctx = p.stats().toString();
        assertTrue(agent.requests.stream().anyMatch(r -> r.prompt().contains("choose the mana to use")
                && r.options().stream().anyMatch(o -> o.describe().startsWith("Azorius Signet"))), "a Signet was offered - " + ctx);
        assertTrue(agent.requests.stream().anyMatch(r -> r.prompt().contains("Pay {1} for Azorius Signet")),
                "using a Signet asked for its own {1} - " + ctx);
        assertEquals(p.stats().failedExecutions.get(), 0, "no cast failed for want of mana - " + ctx);
        assertEquals(p.stats().invalidAnswers.get(), 0, ctx);
        assertEquals(p.stats().defaults.get(), 0, ctx);
    }

    /** The comparison plays the same games for every variant and reports each one's totals. */
    @Test
    public void theComparisonPlaysEachVariantOnTheSameGames() {
        java.util.Map<String, String> opts = new java.util.HashMap<>();
        opts.put("variants", "stub:agent=heuristic;passer:agent=pass;broken:agent=nonsense");
        opts.put("games", "1");
        opts.put("seed", "4");
        opts.put("deck1", PRECONS + DECK_PAIRS[0][0]);
        opts.put("deck2", PRECONS + DECK_PAIRS[0][1]);
        opts.put("timeout", String.valueOf(TIMEOUT_SECONDS));
        opts.put("on-failure", "default");
        opts.put("retry-delay", "0");
        List<forge.llm.run.LlmCompare.Result> results = forge.llm.run.LlmCompare.compare(forge.llm.run.RunOptions.of(opts));
        assertEquals(results.size(), 3);
        assertEquals(results.get(0).name(), "stub");
        assertEquals(results.get(1).name(), "passer");
        for (forge.llm.run.LlmCompare.Result r : results.subList(0, 2)) {
            assertNull(r.error(), r.toString());
            assertEquals(r.games(), 1);
            assertTrue(r.llmWins() + r.draws() <= 1, r.toString());
            assertEquals(r.timedOut(), 0, r.toString());
            assertEquals(r.costPerGame(), 0.0, "stub agents cost nothing");
        }
        assertTrue(results.get(0).consultations() > 0, results.get(0).toString());
        assertNotNull(results.get(2).error(), "an agent that cannot be made is reported, not thrown");
        String table = forge.llm.run.LlmCompare.table(results);
        assertTrue(table.contains("stub") && table.contains("passer") && table.contains("broken"), table);
        assertTrue(table.contains("not run"), table);
    }

    /**
     * With a log folder set, each game gets a structured file and a readable one: Forge's own game events, every
     * question the controller put to the agent and its answer, passes, plays and failed model calls, in order.
     */
    @Test
    public void aGameLogRecordsTheGameTheQuestionsAndTheAnswersInOrder() throws IOException {
        final AuditingAgent auditing = new AuditingAgent();
        final AtomicInteger calls = new AtomicInteger();
        final DecisionAgent flaky = new DecisionAgent() { // the first call fails twice, which the log should show
            @Override
            public AgentChoice decide(AgentRequest request) {
                if (calls.incrementAndGet() <= 2) {
                    throw new IllegalStateException("model unreachable");
                }
                return auditing.decide(request);
            }

        };
        final Path dir = Files.createTempDirectory("llm-log");
        final EventLog log = EventLog.to(dir);
        final LlmPlayerConfig cfg = testConfig();
        cfg.log = log;
        play(flaky, cfg, DECK_PAIRS[0], 7);
        log.close();

        final Path jsonl = log.folder().resolve("game-1.jsonl");
        final Path text = log.folder().resolve("game-1.log");
        assertTrue(Files.exists(jsonl), String.valueOf(log.folder()));
        assertTrue(Files.size(text) > 0);
        final List<String> lines = Files.readAllLines(jsonl, StandardCharsets.UTF_8);
        final Set<String> kinds = new HashSet<>();
        long lastSeq = 0;
        for (String line : lines) {
            final JsonObject e = JsonParser.parseString(line).getAsJsonObject();
            assertEquals(e.get("seq").getAsLong(), lastSeq + 1, line);
            lastSeq = e.get("seq").getAsLong();
            kinds.add(e.get("kind").getAsString());
            if ("request".equals(e.get("kind").getAsString())) {
                assertTrue(e.has("prompt") && e.has("options") && e.has("decision"), line);
                assertEquals(e.get("seat").getAsString(), "LLM");
            }
        }
        for (String k : List.of("game-start", "game", "request", "answer", "model-error", "played", "auto-pass", "game-end")) {
            assertTrue(kinds.contains(k), k + " missing from " + kinds);
        }
        assertTrue(lines.get(0).contains("\"game-start\""));
        assertTrue(lines.get(lines.size() - 1).contains("\"game-end\""));
    }
}
