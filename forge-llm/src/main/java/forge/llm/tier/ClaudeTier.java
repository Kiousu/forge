package forge.llm.tier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlock;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * One Claude model playing one tier. It keeps a conversation per session key, appending each request and the
 * model's whole reply (thinking included) so the history only ever grows at the end, and asks for a JSON answer:
 * the chosen ids, a one-line reason and, for a tier that may pass decisions up, whether to escalate.
 */
public final class ClaudeTier {

    /** The model's answer to one decision. */
    public record Reply(List<Integer> ids, boolean escalate, String reason) { }

    /** Token use of one call. */
    public record Usage(long input, long output, long cacheRead, long cacheWrite) { }

    /** The model declined to answer. */
    public static final class RefusedException extends RuntimeException {
        public RefusedException(String message) {
            super(message);
        }
    }

    /** The model's answer could not be read. */
    public static class BadAnswerException extends RuntimeException {
        public BadAnswerException(String message) {
            super(message);
        }
    }

    /** The reply was cut off at the output limit: the same request would be cut off again. */
    public static final class OutOfTokensException extends BadAnswerException {
        public OutOfTokensException(String message) {
            super(message);
        }
    }

    /** How long to wait when no deadline applies. */
    private static final Duration NO_DEADLINE = Duration.ofMinutes(30);

    private final AnthropicClient client;
    private final String model;
    private final BetaOutputConfig.Effort effort;
    private final long maxTokens;
    private final boolean fallbacks;
    private final boolean canEscalate;
    private final String systemPrompt;
    private final Map<String, List<BetaMessageParam>> sessions = new ConcurrentHashMap<>();
    private volatile Usage lastUsage = new Usage(0, 0, 0, 0);

    public ClaudeTier(AnthropicClient client, String model, String effort, long maxTokens, boolean fallbacks,
                      boolean canEscalate, String systemPrompt) {
        this.client = client;
        this.model = model;
        this.effort = BetaOutputConfig.Effort.of(effort);
        this.maxTokens = maxTokens;
        this.fallbacks = fallbacks;
        this.canEscalate = canEscalate;
        this.systemPrompt = systemPrompt;
    }

    public String model() {
        return model;
    }

    public Usage lastUsage() {
        return lastUsage;
    }

    /**
     * Sends {@code text} as the next user turn of session {@code sessionKey}. The history keeps the turn only if the
     * model answered it, so a failed call can be retried with the same text.
     */
    public Reply decide(String sessionKey, String text, Duration timeout) {
        final List<BetaMessageParam> history = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        synchronized (history) {
            final List<BetaMessageParam> messages = new ArrayList<>(history);
            messages.add(BetaMessageParam.ofUser(text));
            final MessageCreateParams.Builder params = base(systemPrompt)
                    .messages(messages)
                    .outputConfig(BetaOutputConfig.builder()
                            .effort(effort)
                            .format(BetaJsonOutputFormat.builder().schema(answerSchema(canEscalate)).build())
                            .build());
            final BetaMessage response = send(params, timeout);
            final Reply reply = parse(text(response));
            history.add(BetaMessageParam.ofUser(text));
            history.add(response.toParam());
            return reply;
        }
    }

    /** A one-off request with no conversation and a plain-text answer. */
    public String complete(String instructions, String text, Duration timeout) {
        final MessageCreateParams.Builder params = base(instructions)
                .addMessage(BetaMessageParam.ofUser(text))
                .outputConfig(BetaOutputConfig.builder().effort(effort).build());
        final String out = text(send(params, timeout)).trim();
        if (out.isEmpty()) {
            throw new BadAnswerException(model + " returned an empty answer");
        }
        return out;
    }

    /** A one-off request with no conversation and an answer that is a JSON object of {@code schema}. */
    public JsonObject completeJson(String instructions, String text, BetaJsonOutputFormat.Schema schema, Duration timeout) {
        final MessageCreateParams.Builder params = base(instructions)
                .addMessage(BetaMessageParam.ofUser(text))
                .outputConfig(BetaOutputConfig.builder().effort(effort)
                        .format(BetaJsonOutputFormat.builder().schema(schema).build()).build());
        final String out = text(send(params, timeout)).trim();
        try {
            return JsonParser.parseString(out).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new BadAnswerException("the answer is not a JSON object: " + abbreviate(out));
        }
    }

    public void endSession(String sessionKey) {
        sessions.remove(sessionKey);
    }

    /** Messages held for a session, for tests and diagnostics. */
    int historySize(String sessionKey) {
        final List<BetaMessageParam> h = sessions.get(sessionKey);
        return h == null ? 0 : h.size();
    }

    private MessageCreateParams.Builder base(String system) {
        final MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .systemOfBetaTextBlockParams(List.of(BetaTextBlockParam.builder().text(system)
                        .cacheControl(BetaCacheControlEphemeral.builder().build()).build()))
                .cacheControl(BetaCacheControlEphemeral.builder().build());
        if (fallbacks) {
            b.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault();
        }
        return b;
    }

    private BetaMessage send(MessageCreateParams.Builder params, Duration timeout) {
        final RequestOptions options = RequestOptions.builder().timeout(timeout == null ? NO_DEADLINE : timeout).build();
        final BetaMessage response = client.beta().messages().create(params.build(), options);
        final com.anthropic.models.beta.messages.BetaUsage u = response.usage();
        lastUsage = new Usage(u.inputTokens(), u.outputTokens(), u.cacheReadInputTokens().orElse(0L),
                u.cacheCreationInputTokens().orElse(0L));
        final BetaStopReason stop = response.stopReason().orElse(null);
        if (BetaStopReason.REFUSAL.equals(stop)) {
            throw new RefusedException(model + " declined the request");
        }
        if (BetaStopReason.MAX_TOKENS.equals(stop)) {
            throw new OutOfTokensException(model + " ran out of output tokens");
        }
        return response;
    }

    private static String text(BetaMessage response) {
        final StringBuilder sb = new StringBuilder();
        response.content().forEach(block -> block.text().map(BetaTextBlock::text).ifPresent(sb::append));
        return sb.toString();
    }

    static Reply parse(String text) {
        final JsonObject o;
        try {
            o = JsonParser.parseString(text.trim()).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new BadAnswerException("the answer is not a JSON object: " + abbreviate(text));
        }
        final List<Integer> ids = new ArrayList<>();
        if (o.has("ids") && o.get("ids").isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray("ids")) {
                ids.add(e.getAsInt());
            }
        }
        final boolean escalate = o.has("escalate") && o.get("escalate").isJsonPrimitive() && o.get("escalate").getAsBoolean();
        final String reason = o.has("reason") && o.get("reason").isJsonPrimitive() ? o.get("reason").getAsString() : "";
        return new Reply(ids, escalate, reason);
    }

    /**
     * The answer format. The reason comes before the ids: the model writes the fields in this order, and with the ids
     * first it committed to a choice before reasoning and then argued for another one (in replays of logged positions
     * it kept a one-land hand 10 times of 10 while its reason said to mulligan; with the reason first, 0 of 10).
     */
    static BetaJsonOutputFormat.Schema answerSchema(boolean canEscalate) {
        final JsonObject props = new JsonObject();
        final JsonObject reason = new JsonObject();
        reason.addProperty("type", "string");
        reason.addProperty("description", "one short sentence: why");
        props.add("reason", reason);
        final JsonObject ids = new JsonObject();
        ids.addProperty("type", "array");
        final JsonObject item = new JsonObject();
        item.addProperty("type", "integer");
        ids.add("items", item);
        ids.addProperty("description", "the ids of the options you choose");
        props.add("ids", ids);
        final JsonArray required = new JsonArray();
        required.add("reason");
        required.add("ids");
        if (canEscalate) {
            final JsonObject esc = new JsonObject();
            esc.addProperty("type", "boolean");
            esc.addProperty("description", "true to pass this decision to a stronger player instead of answering");
            props.add("escalate", esc);
            required.add("escalate");
        }
        return objectSchema(props, required);
    }

    /**
     * The format of a plan that comes with the answer to the decision it is made at: the plan, then the reason for
     * the choice, then the ids, so that the choice is written last, after the thinking it rests on.
     */
    static BetaJsonOutputFormat.Schema planAnswerSchema() {
        final JsonObject props = new JsonObject();
        final JsonObject plan = new JsonObject();
        plan.addProperty("type", "string");
        plan.addProperty("description", "the plan, as plain text");
        props.add("plan", plan);
        final JsonObject reason = new JsonObject();
        reason.addProperty("type", "string");
        reason.addProperty("description", "one short sentence: why you choose what you choose at the decision in front of the player");
        props.add("reason", reason);
        final JsonObject ids = new JsonObject();
        ids.addProperty("type", "array");
        final JsonObject item = new JsonObject();
        item.addProperty("type", "integer");
        ids.add("items", item);
        ids.addProperty("description", "the ids of the options you choose at that decision");
        props.add("ids", ids);
        final JsonArray required = new JsonArray();
        required.add("plan");
        required.add("reason");
        required.add("ids");
        return objectSchema(props, required);
    }

    private static BetaJsonOutputFormat.Schema objectSchema(JsonObject props, JsonArray required) {
        return BetaJsonOutputFormat.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("properties", toJsonValue(props))
                .putAdditionalProperty("required", toJsonValue(required))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build();
    }

    private static JsonValue toJsonValue(JsonElement e) {
        return JsonValue.from(new com.google.gson.Gson().fromJson(e, Object.class));
    }

    private static String abbreviate(String s) {
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
