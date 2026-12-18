package forge.llm.run;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.testng.annotations.Test;

public class LlmCompareTest {

    @Test
    public void theDefaultComparesJevFirstWithHaikuOnly() {
        Map<String, Map<String, String>> v = LlmCompare.variants(LlmCompare.DEFAULT_VARIANTS);
        assertEquals(List.copyOf(v.keySet()), List.of("jev-first", "haiku-only"));
        assertEquals(v.get("jev-first"), Map.of("agent", "tiered"));
        assertEquals(v.get("haiku-only"), Map.of("agent", "tiered", "jev", "off"));
    }

    @Test
    public void variantsMayHaveNoOverridesButNeedDistinctNames() {
        assertEquals(LlmCompare.variants("plain:; other : agent = pass ").get("other"), Map.of("agent", "pass"));
        assertTrue(LlmCompare.variants("plain:").get("plain").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> LlmCompare.variants("a:;a:jev=off"));
        assertThrows(IllegalArgumentException.class, () -> LlmCompare.variants("a:jev"));
        assertThrows(IllegalArgumentException.class, () -> LlmCompare.variants(" ; "));
    }

    @Test
    public void theTableShowsRatesCostAndVariantsThatCouldNotRun() {
        String t = LlmCompare.table(List.of(
                new LlmCompare.Result("jev-first", 4, 3, 0, 200, 10, 2.0, null),
                new LlmCompare.Result("odd-model", 2, 1, 1, 50, 0, Double.NaN, null),
                new LlmCompare.Result("haiku-only", 0, 0, 0, 0, 0, 0, "no Anthropic API key")));
        assertTrue(t.contains("75%"), t);
        assertTrue(t.contains("5.0%"), t);
        assertTrue(t.contains("0.500"), t);
        assertTrue(t.contains("unknown"), t);
        assertTrue(t.contains("haiku-only       not run: no Anthropic API key"), t);
    }
}
