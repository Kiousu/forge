package forge.llm.tier;

import static org.testng.Assert.assertEquals;

import java.util.Map;

import org.testng.annotations.Test;

public class TierSettingsTest {

    private static TierSettings from(Map<String, String> env) {
        return TierSettings.from(env::get);
    }

    /** An OpenRouter key sent to TypeSafe's own service is rejected: such a key says where Jev must be asked. */
    @Test
    public void anOpenRouterKeyForJevSendsJevThroughOpenRouter() {
        final TierSettings s = from(Map.of("JEV_API_KEY", "sk-or-v1-0123"));
        assertEquals(s.jevApiKey, "sk-or-v1-0123");
        assertEquals(s.jevBaseUrl, TierSettings.JevProvider.OPENROUTER.baseUrl);
        assertEquals(s.jevPath, TierSettings.JevProvider.OPENROUTER.path);
        assertEquals(s.jevModel, TierSettings.JevProvider.OPENROUTER.model);
    }

    @Test
    public void anyOtherJevKeyGoesToTypeSafeItself() {
        for (String name : new String[] {"JEV_API_KEY", "TYPESAFE_API_KEY"}) {
            final TierSettings s = from(Map.of(name, "ts-0123"));
            assertEquals(s.jevApiKey, "ts-0123");
            assertEquals(s.jevBaseUrl, TierSettings.JevProvider.TYPESAFE.baseUrl);
            assertEquals(s.jevModel, TierSettings.JevProvider.TYPESAFE.model);
        }
    }

    /**
     * The strategist plans whole turns: it runs at xhigh effort, which needs a large output limit (thinking counts
     * toward it) and time to think.
     */
    @Test
    public void theStrategistThinksHardAndHasRoomAndTimeForIt() {
        final TierSettings s = new TierSettings();
        assertEquals(s.strategistEffort, "xhigh");
        assertEquals(s.strategistMaxTokens, 64_000L);
        assertEquals(s.strategistTimeout, java.time.Duration.ofSeconds(300));
    }

    /**
     * One decision may wait for each model in turn: the limit around a decision is longer than their deadlines
     * together, or it would cut a model off before that model's own deadline.
     */
    @Test
    public void theLimitAroundADecisionOutlastsTheModelsDeadlinesTogether() {
        final TierSettings s = new TierSettings();
        final long together = s.jevTimeout.plus(s.reviewerTimeout).plus(s.strategistTimeout).toSeconds();
        final int around = new forge.llm.control.LlmPlayerConfig().decisionTimeoutSeconds;
        org.testng.Assert.assertTrue(around > together, around + " s around a decision, " + together + " s for the models");
    }

    /**
     * Most answers to an opponent's spell are a plain pass: the reviewer takes them first and passes up the ones that
     * need the strategist.
     */
    @Test
    public void anOpponentsSpellOnTheStackGoesToTheReviewerFirst() {
        assertEquals(new TierSettings().opponentStackTier, Tier.REVIEWER);
    }

    /** An OpenRouter key set for other uses does not switch Jev on by itself. */
    @Test
    public void anOpenRouterKeyOfItsOwnDoesNotTurnJevOn() {
        final TierSettings s = from(Map.of("OPENROUTER_API_KEY", "sk-or-v1-0123"));
        assertEquals(s.jevUsable(), false);
        assertEquals(s.jevBaseUrl, TierSettings.JevProvider.TYPESAFE.baseUrl);
    }
}
