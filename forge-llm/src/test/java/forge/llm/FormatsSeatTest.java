package forge.llm;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.llm.action.GameAction;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.DecisionKind;
import forge.llm.agent.PlanRequest;
import forge.llm.control.LobbyPlayerLlm;
import forge.llm.run.GameLauncher;
import forge.model.FModel;
import forge.util.MyRandom;

/**
 * The model seat in every format Forge's lobby offers: free-for-all and team games, the Commander family, Planechase,
 * Archenemy, Vanguard, Momir and Two-Headed Giant. One game per format is played by stand-in agents in every seat,
 * set up the way the lobby sets it up, and the tests read what the seats were shown and asked.
 */
public class FormatsSeatTest {
    private static final String PRECONS = "../forge-gui/res/quest/precons/";
    private static final String COMMANDER_PRECONS = "../forge-gui/res/quest/commanderprecons/";
    private static final int TIMEOUT_SECONDS = 150;

    @BeforeClass
    public void initializeForge() {
        ForgeForTests.initialize();
    }

    /** Plays anything it is offered, at random, and keeps what it was asked. */
    private static final class Recorder implements DecisionAgent {
        private final DecisionAgent delegate;
        final List<AgentRequest> requests = Collections.synchronizedList(new ArrayList<>());

        Recorder(long seed) {
            delegate = new ChaosAgent(seed);
        }

        @Override
        public AgentChoice decide(AgentRequest request) {
            requests.add(request);
            return delegate.decide(request);
        }

        @Override
        public String plan(PlanRequest request) {
            return "PLAN";
        }

        List<String> prompts() {
            synchronized (requests) {
                return requests.stream().map(AgentRequest::prompt).toList();
            }
        }
    }

    private enum Decks { CONSTRUCTED, COMMANDER, OATHBREAKER, MOMIR, MOJHOSTO }

    /** A format as the lobby offers it: its variants, the team of each seat and which seat is the archenemy (-1: none). */
    private record Format(String name, Set<GameType> variants, int[] teams, int archenemy, Decks decks, String header) {
    }

    /** Built on first use: the game types need Forge to be initialized. */
    private static List<Format> formats;

    private static List<Format> formats() {
        if (formats == null) {
            formats = allFormats();
        }
        return formats;
    }

    private static List<Format> allFormats() {
        return List.of(
            new Format("free-for-all", EnumSet.noneOf(GameType.class), new int[] {0, 1, 2, 3}, -1, Decks.CONSTRUCTED, "Constructed"),
            new Format("teams", EnumSet.noneOf(GameType.class), new int[] {0, 0, 1, 1}, -1, Decks.CONSTRUCTED, "Constructed"),
            new Format("teams-alternating", EnumSet.noneOf(GameType.class), new int[] {0, 1, 0, 1}, -1, Decks.CONSTRUCTED, "Constructed"),
            new Format("commander", EnumSet.of(GameType.Commander), new int[] {0, 1, 2, 3}, -1, Decks.COMMANDER, "Commander"),
            new Format("oathbreaker", EnumSet.of(GameType.Oathbreaker), new int[] {0, 1}, -1, Decks.OATHBREAKER, "Oathbreaker"),
            new Format("tiny-leaders", EnumSet.of(GameType.TinyLeaders), new int[] {0, 1}, -1, Decks.COMMANDER, "Tiny Leaders"),
            new Format("brawl", EnumSet.of(GameType.Brawl), new int[] {0, 1}, -1, Decks.COMMANDER, "Brawl"),
            new Format("duel-commander", EnumSet.of(GameType.DuelCommander), new int[] {0, 1}, -1, Decks.COMMANDER, "Duel Commander"),
            new Format("planechase", EnumSet.of(GameType.Planechase), new int[] {0, 1}, -1, Decks.CONSTRUCTED, "Planechase"),
            new Format("planechase-commander", EnumSet.of(GameType.Planechase, GameType.Commander), new int[] {0, 1, 2}, -1,
                    Decks.COMMANDER, "Commander, Planechase"),
            new Format("archenemy", EnumSet.of(GameType.Archenemy), new int[] {0, 1, 1}, 0, Decks.CONSTRUCTED, "Archenemy"),
            new Format("archenemy-second-seat", EnumSet.of(GameType.Archenemy), new int[] {1, 0, 1}, 1, Decks.CONSTRUCTED, "Archenemy"),
            new Format("archenemy-rumble", EnumSet.of(GameType.ArchenemyRumble), new int[] {0, 1, 2}, -1, Decks.CONSTRUCTED, "Archenemy Rumble"),
            new Format("vanguard", EnumSet.of(GameType.Vanguard), new int[] {0, 1}, -1, Decks.CONSTRUCTED, "Vanguard"),
            new Format("momir", EnumSet.of(GameType.MomirBasic), new int[] {0, 1}, -1, Decks.MOMIR, "Momir Basic"),
            new Format("mojhosto", EnumSet.of(GameType.MoJhoSto), new int[] {0, 1}, -1, Decks.MOJHOSTO, "MoJhoSto"),
            new Format("two-headed-giant", EnumSet.of(GameType.TwoHeadedGiant), new int[] {0, 0, 1, 1}, -1, Decks.CONSTRUCTED, "Two-Headed Giant"),
            new Format("two-headed-giant-commander", EnumSet.of(GameType.TwoHeadedGiant, GameType.Commander), new int[] {0, 0, 1, 1}, -1,
                    Decks.COMMANDER, "Commander, Two-Headed Giant"));
    }

    private record Played(Format format, GameLauncher.Result result, Map<String, Recorder> agents, Map<String, LobbyPlayerLlm> seats) {
        Game game() {
            return result.game();
        }

        /** Every prompt of every seat. */
        List<String> prompts() {
            final List<String> all = new ArrayList<>();
            agents.values().forEach(a -> all.addAll(a.prompts()));
            return all;
        }

        /** The first prompt of the seat: the whole game as it is told at the start. */
        String firstPrompt(String seat) {
            return agents.get(seat).prompts().get(0);
        }
    }

    private static final Map<String, Played> PLAYED = new LinkedHashMap<>();

    private static Played played(String name) {
        return PLAYED.computeIfAbsent(name, n -> play(formats().stream().filter(f -> f.name().equals(n)).findFirst().orElseThrow()));
    }

    private static PaperCard card(String name) {
        final PaperCard c = FModel.getMagicDb().getCommonCards().getCard(name);
        assertTrue(c != null, "no card " + name);
        return c;
    }

    private static Deck deck(String commander, String signature, String land, String... spells) {
        final Deck d = new Deck("test");
        for (int i = 0; i < 24; i++) {
            d.getMain().add(card(land));
        }
        for (int i = 0; i < 36; i++) {
            d.getMain().add(card(spells[i % spells.length]));
        }
        d.getOrCreate(DeckSection.Commander).add(card(commander));
        d.getOrCreate(DeckSection.Commander).add(card(signature));
        return d;
    }

    private static List<Deck> files(String dir, String... names) {
        final List<Deck> out = new ArrayList<>();
        for (String n : names) {
            final Deck d = DeckSerializer.fromFile(new File(dir + n));
            assertTrue(d != null, n);
            out.add(d);
        }
        return out;
    }

    private static List<Deck> decks(Decks kind) {
        return switch (kind) {
            case CONSTRUCTED -> files(PRECONS, "Aerodoom.dck", "Air Forces.dck", "Bait and Bludgeon.dck", "Spirit Gale.dck");
            case COMMANDER -> files(COMMANDER_PRECONS, "Abzan Armor [TDC] [2025].dck", "Adaptive Enchantment [C18] [2018].dck",
                    "Ahoy Mateys [LCC] [2023].dck", "Animated Army [BLC] [2024].dck");
            case OATHBREAKER -> List.of(
                    deck("Jace Beleren", "Opt", "Island", "Wind Drake", "Coral Merfolk", "Opt", "Essence Scatter"),
                    deck("Chandra Nalaar", "Shock", "Mountain", "Goblin Piker", "Hill Giant", "Shock", "Raging Goblin"));
            case MOMIR -> List.of(GameType.MomirBasic.autoGenerateDeck(null), GameType.MomirBasic.autoGenerateDeck(null));
            case MOJHOSTO -> List.of(GameType.MoJhoSto.autoGenerateDeck(null), GameType.MoJhoSto.autoGenerateDeck(null));
        };
    }

    /** Cards of Forge's variant pool (planes, schemes, avatars), the same ones every run. */
    private static List<PaperCard> variantCards(Predicate<PaperCard> filter, int n, long seed) {
        final List<PaperCard> all = new ArrayList<>();
        for (PaperCard c : FModel.getMagicDb().getVariantCards().getAllCards()) {
            if (filter.test(c)) {
                all.add(c);
            }
        }
        all.sort((a, b) -> a.getName().compareTo(b.getName()));
        Collections.shuffle(all, new Random(seed));
        return new ArrayList<>(all.subList(0, Math.min(n, all.size())));
    }

    /** The registered players of a format, as {@code GameLobby} builds them. */
    private static List<RegisteredPlayer> register(Format format, Map<String, ? extends DecisionAgent> agents,
                                                  Map<String, LobbyPlayerLlm> seats, long seed) {
        final List<Deck> decks = decks(format.decks());
        final Set<GameType> variants = format.variants();
        final List<RegisteredPlayer> players = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, ? extends DecisionAgent> seat : agents.entrySet()) {
            final Deck deck = decks.get(i % decks.size());
            final boolean archenemy = format.archenemy() == i;
            List<PaperCard> schemes = null;
            List<PaperCard> planes = null;
            if (variants.contains(GameType.ArchenemyRumble) || variants.contains(GameType.Archenemy) && archenemy) {
                schemes = variantCards(c -> c.getRules().getType().isScheme(), 20, seed + i);
            }
            if (variants.contains(GameType.Planechase)) {
                planes = variantCards(c -> c.getRules().getType().isPlane() || c.getRules().getType().isPhenomenon(), 10, seed + i);
            }
            CardPool avatar = deck.get(DeckSection.Avatar);
            if (variants.contains(GameType.Vanguard)) {
                avatar = new CardPool();
                // an avatar that changes the hand size, so the number of cards in a hand is not the usual seven
                avatar.add(variantCards(c -> c.getRules().getType().isVanguard() && c.getRules().getHand() != 0, 1, seed + i).get(0));
            }
            final RegisteredPlayer rp = variants.isEmpty() ? new RegisteredPlayer(deck)
                    : RegisteredPlayer.forVariants(format.teams().length, variants, deck, schemes, archenemy, planes, avatar);
            rp.setTeamNumber(format.teams()[i]);
            final LobbyPlayerLlm llm = new LobbyPlayerLlm(seat.getKey(), seat.getValue(), LlmGameIntegrationTest.testConfig());
            seats.put(seat.getKey(), llm);
            players.add(rp.setPlayer(llm));
            i++;
        }
        return players;
    }

    private static GameRules rules(Format format) {
        final GameRules rules = new GameRules(GameType.Constructed);
        rules.setAppliedVariants(format.variants().isEmpty() ? EnumSet.of(GameType.Constructed) : format.variants());
        return rules;
    }

    private static Played play(Format format) {
        final long seed = 20261223L;
        MyRandom.setRandom(new Random(seed));
        final Map<String, Recorder> agents = new LinkedHashMap<>();
        for (int i = 0; i < format.teams().length; i++) {
            agents.put("P" + (i + 1), new Recorder(seed * 31 + i));
        }
        final Map<String, LobbyPlayerLlm> seats = new LinkedHashMap<>();
        final List<RegisteredPlayer> players = register(format, agents, seats, seed);
        final GameRules rules = rules(format);
        return new Played(format, GameLauncher.play(new Match(rules, players, "Test"), TIMEOUT_SECONDS), agents, seats);
    }

    // ---- every format ----------------------------------------------------------------------------------------

    @Test
    public void aGameInEveryFormatRunsToItsEndWithModelSeatsOnly() {
        for (Format f : formats()) {
            final Played p = played(f.name());
            assertFalse(p.result().timedOut(), f.name() + " hit the " + TIMEOUT_SECONDS + " s limit: a seat probably wedged it");
            assertTrue(p.game().isGameOver(), f.name());
            p.agents().forEach((seat, agent) -> assertFalse(agent.requests.isEmpty(), f.name() + ": " + seat + " was never asked"));
        }
    }

    @Test
    public void theSeatIsToldEveryVariantOfTheGameItPlays() {
        for (Format f : formats()) {
            final String first = played(f.name()).firstPrompt("P1");
            assertTrue(first.contains("Format: " + f.header() + "."), f.name() + ": " + first.substring(0, Math.min(300, first.length())));
        }
    }

    /** A question about an ability says what the ability does: a scheme's, an avatar's and a token's as well as a spell's. */
    @Test
    public void noQuestionNamesAnAbilityWithoutSayingWhatItDoes() {
        final Pattern blank = Pattern.compile("ability: ?[).:]|is optional: +Use it");
        for (Format f : formats()) {
            for (String prompt : played(f.name()).prompts()) {
                final int at = prompt.indexOf("# DECISION\n");
                final String decision = at < 0 ? prompt : prompt.substring(at, Math.min(prompt.length(), at + 600));
                final java.util.regex.Matcher m = blank.matcher(decision);
                assertFalse(m.find(), f.name() + ": a question about an ability with no description:\n" + decision);
            }
        }
    }

    /** In a team that does not share its turns, a teammate's turn is a teammate's: nothing calls it an opponent's. */
    @Test
    public void aTeammatesTurnIsNeverCalledAnOpponents() {
        final Asked agent = new Asked();
        final Table t = table(new Format("teams", EnumSet.noneOf(GameType.class), new int[] {0, 0, 1, 1}, -1, Decks.CONSTRUCTED, "Constructed"), agent);
        final Player p1 = t.game().getPlayers().get(0);
        final Player p2 = t.game().getPlayers().get(1);
        put(p1, ZoneType.Battlefield, "Mountain");
        put(p1, ZoneType.Hand, "Shock");
        t.game().getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, p2);

        p1.getController().chooseSpellAbilityToPlay();

        assertEquals(agent.asked.size(), 1, "P1 can cast Shock in its teammate's end step and is asked");
        final String prompt = agent.asked.get(0).prompt();
        assertTrue(prompt.contains("It is your TEAMMATE's turn"), prompt);
        assertTrue(prompt.contains("Your teammate P2's turn: you have priority"), prompt.substring(prompt.indexOf("# DECISION")));
        assertFalse(prompt.contains("An opponent's turn") || prompt.contains("OPPONENT'S TURN") || prompt.contains("this opponent's turn"),
                "a teammate's turn is called an opponent's:\n" + prompt);
        assertTrue(prompt.contains("YOUR PLAN FOR THE REST OF THIS TURN OF YOUR TEAMMATE") || prompt.contains("Plan for this turn of your teammate"),
                "the plan made in a teammate's turn is not named for it:\n" + prompt);
    }

    // ---- the Commander family ---------------------------------------------------------------------------------

    /** Forge counts commander damage in Commander only: Oathbreaker, Tiny Leaders, Brawl and Duel Commander have no such rule. */
    @Test
    public void commanderDamageIsARuleOnlyWhereTheGameCountsIt() {
        assertTrue(played("commander").firstPrompt("P1").contains("21 combat damage from a single commander"));
        for (String name : List.of("oathbreaker", "tiny-leaders", "brawl", "duel-commander")) {
            final String first = played(name).firstPrompt("P1");
            assertTrue(first.contains("you may cast your commander from the command zone"), name + ": the command zone rules are missing");
            assertFalse(first.contains("combat damage from a single commander"), name + " has no commander damage, and the seat is told it has");
            assertTrue(first.contains("no commander damage"), name);
        }
    }

    /**
     * Where a commander may go back to the command zone from differs by format, as Forge plays them: Tiny Leaders
     * covers the graveyard and exile only, so a leader put into its owner's hand or library stays there.
     */
    @Test
    public void theRuleForReturningACommanderIsTheFormatsOwn() {
        for (String name : List.of("commander", "brawl", "duel-commander", "oathbreaker")) {
            assertTrue(played(name).firstPrompt("P1").contains("would go to your hand, library, graveyard or exile"), name);
        }
        final String tiny = played("tiny-leaders").firstPrompt("P1");
        assertTrue(tiny.contains("would go to the graveyard or exile"), tiny.substring(0, 700));
        assertTrue(tiny.contains("not from your hand or library"), tiny.substring(0, 700));
    }

    /**
     * Two-Headed Giant with Commander, as Wizards' format page has it and Forge plays it: commander damage counts against
     * the team, whichever of its players it was dealt to.
     */
    @Test
    public void commanderDamageInTwoHeadedGiantIsTheTeams() {
        final String first = played("two-headed-giant-commander").firstPrompt("P1");
        assertTrue(first.contains("a team loses when a single commander has dealt 21 combat damage to its players together"), first.substring(0, 1500));
        assertFalse(first.contains("a player who has taken 21 combat damage"), first.substring(0, 1500));
    }

    @Test
    public void aDuelCommanderSeatSeesItsCommander() {
        final String first = played("duel-commander").firstPrompt("P1");
        assertTrue(Pattern.compile("Commander: .+ - in Command, cast 0 times").matcher(first).find(), first);
    }

    /** An Oathbreaker deck's instant or sorcery in the command zone is its signature spell, with its own rule. */
    @Test
    public void theSignatureSpellOfAnOathbreakerIsNotCalledACommander() {
        final String first = played("oathbreaker").firstPrompt("P1");
        assertTrue(first.contains("Oathbreaker: Jace Beleren"), first);
        assertTrue(first.contains("Signature spell: Opt"), first);
        assertFalse(first.contains("Commander: Opt"), first);
        assertTrue(first.contains("only while your Oathbreaker is on the battlefield"), first);
    }

    // ---- Planechase -------------------------------------------------------------------------------------------

    @Test
    public void aPlanechaseSeatIsToldTheRulesAndWhichPlaneIsActive() {
        final Played p = played("planechase");
        assertTrue(p.firstPrompt("P1").contains("Planechase rules:"), p.firstPrompt("P1"));
        final Pattern active = Pattern.compile("Active plane \\(in effect for every player[^\\n]*\\): [^\\n]+ \\(#\\d+\\)");
        assertTrue(p.prompts().stream().anyMatch(s -> active.matcher(s).find()), "no prompt names the active plane as the active plane");
    }

    /** Rolling the planar die is an action that uses no stack and may change nothing: it was still played. */
    @Test
    public void rollingThePlanarDieIsAnActionThatWasPlayed() {
        final Played p = played("planechase");
        final long rolls = p.agents().values().stream().flatMap(a -> a.prompts().stream())
                .filter(s -> s.contains("Planar dice result:")).count();
        assertTrue(rolls > 0, "the die was never rolled");
        assertTrue(p.prompts().stream().anyMatch(s -> s.contains("Planar Dice") && s.contains("[cost: {X}, and X is 0 now]")),
                "the roll's cost is not given as a number");
        p.seats().forEach((seat, llm) -> assertEquals(llm.stats().failedExecutions.get(), 0, seat + ": " + llm.stats()));
    }

    // ---- Archenemy --------------------------------------------------------------------------------------------

    @Test
    public void anArchenemySeatIsToldTheRulesAndWhoTheArchenemyIs() {
        final String archenemy = played("archenemy").firstPrompt("P1");
        assertTrue(archenemy.contains("Archenemy rules:"), archenemy);
        assertTrue(archenemy.contains("You are the archenemy"), archenemy);
        final String team = played("archenemy").firstPrompt("P2");
        assertTrue(team.contains("P1 is the archenemy"), team);
        assertTrue(team.contains("Teammate: P3."), team);
        assertTrue(played("archenemy-second-seat").firstPrompt("P1").contains("P2 is the archenemy"));
        final String rumble = played("archenemy-rumble").firstPrompt("P1");
        assertTrue(rumble.contains("Archenemy Rumble rules:") && rumble.contains("every player has a scheme deck"), rumble);
    }

    // ---- Vanguard ---------------------------------------------------------------------------------------------

    @Test
    public void aVanguardSeatIsToldTheRulesAndItsRealHandSize() {
        final Played p = played("vanguard");
        final String first = p.firstPrompt("P1");
        assertTrue(first.contains("Vanguard rules:"), first);
        final int hand = p.game().getPlayers().get(0).getStartingHandSize();
        assertTrue(hand != 7, "the test's avatar should change the hand size");
        assertTrue(first.contains("Keep it, or mulligan"), "the first question is the mulligan: " + first.substring(first.indexOf("# DECISION")));
        assertFalse(first.contains("a new hand of seven"), "the hand in this game is " + hand + " cards");
        assertTrue(first.contains("a new hand of " + hand), first.substring(first.indexOf("# DECISION")));
    }

    // ---- positions set up by hand -----------------------------------------------------------------------------

    /** Keeps what it is asked. Attack questions are answered from a list of picks, one per question; everything else is passed. */
    private static final class Asked implements DecisionAgent {
        final List<AgentRequest> asked = new ArrayList<>();
        final List<Predicate<String>> picks = new ArrayList<>();

        @Override
        public AgentChoice decide(AgentRequest request) {
            asked.add(request);
            if (request.kind() == DecisionKind.CHOICE && request.minPicks() == 0) {
                return AgentChoice.of(List.of(), "test: nothing");
            }
            if (request.kind() != DecisionKind.ATTACK) {
                return AgentChoice.pass("test");
            }
            final Predicate<String> pick = picks.get(Math.min(asked.size(), picks.size()) - 1);
            final List<Integer> ids = new ArrayList<>();
            for (GameAction option : request.options()) {
                if (pick.test(option.describe())) {
                    ids.add(option.id());
                }
            }
            return AgentChoice.of(ids, "test");
        }

        @Override
        public String plan(PlanRequest request) {
            return "PLAN";
        }
    }

    private record Table(Game game, Map<String, LobbyPlayerLlm> seats) {
    }

    /** A game of the format that has not started: its first seat is {@code agent}'s, and positions are set up by hand. */
    private static Table table(Format format, DecisionAgent agent) {
        final Map<String, DecisionAgent> agents = new LinkedHashMap<>();
        for (int i = 0; i < format.teams().length; i++) {
            agents.put("P" + (i + 1), i == 0 ? agent : new Asked());
        }
        final Map<String, LobbyPlayerLlm> seats = new LinkedHashMap<>();
        final List<RegisteredPlayer> players = register(format, agents, seats, 1);
        final GameRules rules = rules(format);
        final Game game = new Game(players, rules, new Match(rules, players, "Test"));
        game.setAge(GameStage.Play);
        for (Player p : game.getPlayers()) {
            p.updateOpponentsForView();
        }
        return new Table(game, seats);
    }

    private static Card put(Player owner, ZoneType zone, String name) {
        final Card c = Card.fromPaperCard(card(name), owner);
        c.setGameTimestamp(owner.getGame().getNextTimestamp());
        owner.getZone(zone).add(c);
        c.setSickness(false);
        return c;
    }

    /**
     * "Target creature an opponent controls attacks you this turn if able": the creature owes its attack to one player.
     * The option that meets that is the one marked for it, and an attack on another player is refused with the reason.
     */
    @Test
    public void aCreatureThatMustAttackOnePlayerIsMarkedForThatPlayerAndARefusalSaysWhy() {
        final Asked agent = new Asked();
        final Table t = table(new Format("three", EnumSet.noneOf(GameType.class), new int[] {0, 1, 2}, -1, Decks.CONSTRUCTED, "Constructed"), agent);
        final Game game = t.game();
        final Player p1 = game.getPlayers().get(0);
        final Player p2 = game.getPlayers().get(1);
        final Card bear = put(p1, ZoneType.Battlefield, "Grizzly Bears");
        final SpellAbility lure = put(p2, ZoneType.Battlefield, "Alluring Siren").getSpellAbilities().stream()
                .filter(SpellAbility::isActivatedAbility).findFirst().orElseThrow();
        lure.setActivatingPlayer(p2);
        lure.getTargets().add(bear);
        lure.resolve();
        game.getAction().checkStaticAbilities();
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, p1);
        agent.picks.add(option -> option.contains("-> player P3"));
        agent.picks.add(option -> option.contains("-> player P2"));
        final Combat combat = new Combat(p1);

        p1.getController().declareAttackers(p1, combat);

        final List<String> options = agent.asked.get(0).options().stream().map(GameAction::describe).toList();
        final String owed = options.stream().filter(o -> o.contains("-> player P2")).findFirst().orElseThrow();
        final String other = options.stream().filter(o -> o.contains("-> player P3")).findFirst().orElseThrow();
        assertTrue(owed.contains("[this creature must attack player P2 this turn if it can]"), owed);
        assertTrue(other.contains("it must attack player P2"), "an attack on P3 does not meet what the creature must do: " + other);
        assertEquals(agent.asked.size(), 2, "the attack on P3 is refused and asked again");
        assertTrue(agent.asked.get(1).prompt().contains("Grizzly Bears (#" + bear.getId() + ") must attack player P2 this turn if it can"),
                "the refusal does not say whom the creature must attack: " + agent.asked.get(1).prompt());
        assertEquals(combat.getDefenderByAttacker(bear), p2);
        assertEquals(t.seats().get("P1").stats().defaults.get(), 0);
    }

    /** "You may search for a card": choosing none is the seat's answer, not a decision the model failed to make. */
    @Test
    public void choosingNothingWhereThatIsAllowedIsAnAnswerAndNotADefault() {
        final Asked agent = new Asked();
        final Table t = table(new Format("two", EnumSet.noneOf(GameType.class), new int[] {0, 1}, -1, Decks.CONSTRUCTED, "Constructed"), agent);
        final Player p1 = t.game().getPlayers().get(0);
        t.game().getPhaseHandler().devModeSet(PhaseType.MAIN1, p1);
        p1.getController().chooseSpellAbilityToPlay(); // nothing to do: the seat is on the game's thread from here
        final Card forest = put(p1, ZoneType.Library, "Forest");
        final forge.game.card.CardCollection found = new forge.game.card.CardCollection(forest);

        final Card chosen = p1.getController().chooseSingleCardForZoneChange(ZoneType.Battlefield, List.of(ZoneType.Library), null,
                found, null, "Select a card from your library", true, p1);

        assertEquals(agent.asked.stream().filter(r -> r.kind() == DecisionKind.CHOICE).count(), 1, "the seat is asked which card");
        assertEquals(chosen, null);
        assertEquals(t.seats().get("P1").stats().defaults.get(), 0, "choosing no card was counted as a decision the model did not make");
    }
}
