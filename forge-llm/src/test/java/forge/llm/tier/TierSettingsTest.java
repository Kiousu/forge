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

    /** An OpenRouter key set for other uses does not switch Jev on by itself. */
    @Test
    public void anOpenRouterKeyOfItsOwnDoesNotTurnJevOn() {
        final TierSettings s = from(Map.of("OPENROUTER_API_KEY", "sk-or-v1-0123"));
        assertEquals(s.jevUsable(), false);
        assertEquals(s.jevBaseUrl, TierSettings.JevProvider.TYPESAFE.baseUrl);
    }
}
