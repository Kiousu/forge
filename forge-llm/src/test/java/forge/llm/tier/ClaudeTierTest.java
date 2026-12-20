package forge.llm.tier;

import static org.testng.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.testng.annotations.Test;

import com.anthropic.core.JsonValue;

public class ClaudeTierTest {

    private static List<String> names(JsonValue object) {
        final Object fields = object.asObject().orElseThrow();
        final List<String> out = new ArrayList<>();
        for (Object name : ((Map<?, ?>) fields).keySet()) {
            out.add(String.valueOf(name));
        }
        return out;
    }

    /**
     * The model writes the fields of its answer in the order the format lists them. With the ids first it commits to
     * a choice before it has reasoned, and the reason can then argue for another one (a one-land hand kept with the
     * words "so I should mulligan"). The reason is asked for first.
     */
    @Test
    public void theAnswerFormatAsksForTheReasonBeforeTheChoice() {
        JsonValue withEscalation = ClaudeTier.answerSchema(true)._additionalProperties().get("properties");
        assertEquals(names(withEscalation), List.of("reason", "ids", "escalate"));
        JsonValue plain = ClaudeTier.answerSchema(false)._additionalProperties().get("properties");
        assertEquals(names(plain), List.of("reason", "ids"));
    }
}
