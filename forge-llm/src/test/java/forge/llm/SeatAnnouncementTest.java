package forge.llm;

import static org.testng.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.gui.interfaces.IGuiGame;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;
import forge.llm.agent.DecisionAgent;
import forge.llm.agent.stub.PassOnlyStubAgent;
import forge.llm.control.LlmPlayerConfig;
import forge.llm.control.LobbyPlayerLlm;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;

/**
 * A model seat tells the people at the table when it is asked something, so that their screens can name it while it
 * thinks, whoever holds priority. Forge's code says so around the model call; the model is not asked for it.
 */
public class SeatAnnouncementTest {

    @BeforeClass
    public void initializeForge() {
        ForgeForTests.initialize();
    }

    /** Passes, after noting what the person's screen had been told by the time the model was asked. */
    private static final class Asked implements DecisionAgent {
        final List<Integer> told;
        final List<List<Integer>> toldWhenAsked = new ArrayList<>();
        boolean fails;

        Asked(List<Integer> told) {
            this.told = told;
        }

        @Override
        public AgentChoice decide(AgentRequest request) {
            toldWhenAsked.add(List.copyOf(told));
            if (fails) {
                throw new IllegalStateException("the model is down");
            }
            return new PassOnlyStubAgent().decide(request);
        }
    }

    /** A model seat with something it could do, so it is asked, and a person; the model seat holds priority. */
    private static final class Table {
        final List<Integer> told = new CopyOnWriteArrayList<>();
        final Asked agent = new Asked(told);
        boolean screenFails;
        final IGuiGame personsScreen = screen();
        final Game game;
        final Player model;
        final Player person;

        Table() {
            final LlmPlayerConfig cfg = LlmGameIntegrationTest.testConfig();
            cfg.plans = false;
            final List<RegisteredPlayer> players = new ArrayList<>();
            players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerLlm("model", agent, cfg)));
            players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("person")));
            final GameRules rules = new GameRules(GameType.Constructed);
            game = new Game(players, rules, new Match(rules, players, "Test"));
            model = game.getPlayers().get(0);
            person = game.getPlayers().get(1);
            ((PlayerControllerHuman) person.getController()).setGui(personsScreen);
            game.setAge(GameStage.Play);
            game.getPhaseHandler().devModeSet(PhaseType.MAIN1, model);
            game.getPhaseHandler().onStackResolved();
            for (Player p : game.getPlayers()) {
                for (int i = 0; i < 10; i++) {
                    put(p, ZoneType.Library, "Runeclaw Bear");
                }
                p.updateOpponentsForView();
            }
            put(model, ZoneType.Hand, "Forest"); // a land to play: the seat has a choice, so its model is asked
        }

        /** A screen that notes whom it is told is deciding, and does nothing else. */
        private IGuiGame screen() {
            return (IGuiGame) Proxy.newProxyInstance(IGuiGame.class.getClassLoader(), new Class<?>[] {IGuiGame.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("setDecidingPlayer")) {
                            if (screenFails) {
                                throw new IllegalStateException("the screen is gone");
                            }
                            told.add((Integer) args[0]);
                        }
                        final Class<?> type = method.getReturnType();
                        return type == boolean.class ? Boolean.FALSE : type == int.class ? Integer.valueOf(0) : null;
                    });
        }

        /** The model seat receives priority and answers. */
        void theSeatIsAsked() {
            game.getPhaseHandler().mainLoopStep();
        }
    }

    private static Card put(Player owner, ZoneType zone, String name) {
        final Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), owner);
        card.setGameTimestamp(owner.getGame().getNextTimestamp());
        owner.getZone(zone).add(card);
        return card;
    }

    @Test
    public void aSeatTellsTheScreensBeforeItsModelIsAsked() {
        final Table t = new Table();

        t.theSeatIsAsked();

        assertEquals(t.agent.toldWhenAsked, List.of(List.of(t.model.getId())),
                "when the model was asked, the person's screen had been told that the seat is deciding, and no more");
    }

    @Test
    public void aSeatTakesItBackWhenItHasAnswered() {
        final Table t = new Table();

        t.theSeatIsAsked();

        assertEquals(t.told, List.of(t.model.getId(), -1));
    }

    @Test
    public void aSeatTakesItBackWhenItsModelFails() {
        final Table t = new Table();
        t.agent.fails = true;

        t.theSeatIsAsked();

        assertEquals(t.agent.toldWhenAsked.isEmpty(), false, "the model was asked");
        assertEquals(t.told, List.of(t.model.getId(), -1));
    }

    /** While another player controls a person's turn, the person's player answers through that player's controller. */
    @Test
    public void aSeatAlsoTellsAPersonWhomAnotherPlayerControls() {
        final Table t = new Table();

        t.person.runWithController(t::theSeatIsAsked, t.model.getController());

        assertEquals(t.told, List.of(t.model.getId(), -1));
    }

    @Test
    public void aScreenThatFailsDoesNotCostTheDecision() {
        final Table t = new Table();
        t.screenFails = true;

        t.theSeatIsAsked();

        assertEquals(t.agent.toldWhenAsked.size(), 1, "the model was still asked, once");
    }
}
