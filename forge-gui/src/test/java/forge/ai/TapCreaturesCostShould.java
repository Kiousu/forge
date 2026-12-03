package forge.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.google.common.collect.Lists;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.card.CardRarity;
import forge.card.CardRules;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.util.Lang;
import forge.util.Localizer;

/**
 * The AI and an ability whose cost taps other creatures (The Archimandrite: "Tap three untapped Advisors,
 * Artificers, and/or Monks you control: Draw a card"). Paid in its own turn, the cost leaves those creatures tapped
 * through the opponent's next attack.
 * <p>
 * Built without {@code FModel}, like {@link forge.player.HumanControlledGame}: the cards come from inline scripts. The
 * creature type lists are not loaded then, so the cost here taps any three creatures.
 */
public class TapCreaturesCostShould {
    private static final String ADVISOR = "Tapping Advisor";

    private Game game;
    private Player ai;
    private Player opponent;

    @BeforeMethod
    public void createGame() {
        Localizer.getInstance().initialize("en-US", "res/languages/");
        Lang.createInstance("en-US");
        AiProfileUtil.loadAllProfiles("res/ai");

        final LobbyPlayerAi aiLobby = new LobbyPlayerAi("AI", null);
        aiLobby.setAiProfile("Default");
        final LobbyPlayerAi opponentLobby = new LobbyPlayerAi("Opponent", null);
        opponentLobby.setAiProfile("Default");
        final List<RegisteredPlayer> players = Lists.newArrayList(
                new RegisteredPlayer(new Deck()).setPlayer(opponentLobby),
                new RegisteredPlayer(new Deck()).setPlayer(aiLobby));
        final GameRules rules = new GameRules(GameType.Constructed);
        game = new Game(players, rules, new Match(rules, players, "Test"));
        opponent = game.getPlayers().get(0);
        ai = game.getPlayers().get(1);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, ai);
        game.getPhaseHandler().onStackResolved();
        for (int i = 0; i < 10; i++) {
            put(ai, ZoneType.Library, "Library Card", "Types:Creature Bear", "PT:2/2");
            put(opponent, ZoneType.Library, "Library Card", "Types:Creature Bear", "PT:2/2");
        }
    }

    // ------------------------------------------------------------------------------------------ the duel it was lost in

    // 11 life against 10 power, three creatures left untapped: with them tapped too, nothing blocks
    @Test
    public void keepItsLastBlockersWhenTheNextAttackWouldPutItInDanger() {
        theBoardOfTheLostDuel();

        assertThat(playInItsSecondMainPhase()).isNull();
    }

    @Test
    public void keepItsLastBlockersWithMonteCarloOnAsOnAPhone() {
        theBoardOfTheLostDuel();
        game.AI_FLAT_MONTE_CARLO = true;
        game.AI_FLAT_MONTE_CARLO_LITE = true;
        game.AI_TIMEOUT = 10;

        assertThat(playInItsSecondMainPhase()).isNull();
    }

    // ------------------------------------------------------------------------------------------ a card is still a card

    @Test
    public void tapItsCreaturesForACardWhenNothingCanAttackIt() {
        advisorAndThreeCreatures();

        assertThat(playInItsSecondMainPhase()).isEqualTo(ADVISOR);
    }

    @Test
    public void tapItsCreaturesForACardWhenTheAttackIsNoDanger() {
        advisorAndThreeCreatures();
        attacker(2, 2);

        assertThat(playInItsSecondMainPhase()).isEqualTo(ADVISOR);
    }

    // the flyers kill it whether or not its creatures stay untapped: the card may be the answer
    @Test
    public void tapItsCreaturesForACardWhenBlockingWouldNotSaveItEither() {
        advisorAndThreeCreatures();
        ai.setLife(4, null);
        attacker(3, 3, "K:Flying");
        attacker(3, 3, "K:Flying");

        assertThat(playInItsSecondMainPhase()).isEqualTo(ADVISOR);
    }

    // ------------------------------------------------------------------------------------------ boards

    /** Turn 11 against Disciple of Teferi, before the second activation: three creatures are tapped for the first. */
    private void theBoardOfTheLostDuel() {
        ai.setLife(11, null);
        advisor().setTapped(true);
        creature(1, 1).setTapped(true);
        creature(1, 1).setTapped(true);
        creature(2, 2);
        creature(2, 2).setSickness(true);
        creature(1, 1).setSickness(true);
        attacker(1, 1);
        attacker(4, 4);
        attacker(1, 1);
        attacker(2, 4);
        attacker(2, 4);
    }

    private void advisorAndThreeCreatures() {
        advisor().setTapped(true);
        creature(1, 1);
        creature(1, 1);
        creature(2, 2);
    }

    private Card advisor() {
        return put(ai, ZoneType.Battlefield, ADVISOR, "Types:Creature Human", "PT:0/5",
                "A:AB$ Draw | Cost$ tapXType<3/Creature.YouCtrl/creatures you control>"
                        + " | SpellDescription$ Draw a card.");
    }

    private Card creature(final int power, final int toughness) {
        return put(ai, ZoneType.Battlefield, "Follower", "Types:Creature Human", "PT:" + power + "/" + toughness);
    }

    private Card attacker(final int power, final int toughness, final String... more) {
        final List<String> script = Lists.newArrayList("Types:Creature Beast", "PT:" + power + "/" + toughness);
        script.addAll(List.of(more));
        return put(opponent, ZoneType.Battlefield, "Attacker", script.toArray(new String[0]));
    }

    private Card put(final Player owner, final ZoneType zone, final String name, final String... scriptLines) {
        final List<String> script = Lists.newArrayList("Name:" + name, "ManaCost:1");
        script.addAll(List.of(scriptLines));
        final PaperCard paperCard = new PaperCard(CardRules.fromScript(script), "", CardRarity.Common);
        final Card card = CardFactory.getCard(paperCard, owner, game);
        card.setGameTimestamp(game.getNextTimestamp());
        owner.getZone(zone).add(card);
        card.setSickness(false);
        return card;
    }

    /** @return the name of the card the AI plays or activates, or null when it passes */
    private String playInItsSecondMainPhase() {
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, ai);
        game.getAction().checkStateEffects(true);
        final List<SpellAbility> chosen = ((PlayerControllerAi) ai.getController()).chooseSpellAbilityToPlay();
        return chosen == null || chosen.isEmpty() ? null : chosen.get(0).getHostCard().getName();
    }
}
