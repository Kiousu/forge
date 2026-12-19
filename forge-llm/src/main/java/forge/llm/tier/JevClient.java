package forge.llm.tier;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * A plain HTTP client for TypeSafe's decision model (Jev). One request carries one game state and any number of
 * questions; the model answers each question on its own, with probabilities.
 */
public final class JevClient {

    /** A question: {@code noul} (yes/no) or {@code choice} (one of the criteria keys). */
    public record Question(String type, String instructions, Map<String, String> criteria) {
        public static Question choice(String instructions, Map<String, String> options) {
            return new Question("choice", instructions, options);
        }

        public static Question noul(String instructions) {
            return new Question("noul", instructions, null);
        }
    }

    /**
     * One answer. For a choice: {@code choice} and its {@code confidence}. For a noul: {@code probability} that the
     * answer is yes, and a confidence of max(p, 1-p).
     */
    public record Answer(String type, String choice, double probability, double confidence) { }

    /** @param costUsd what the provider says the request cost (OpenRouter's {@code usage.cost}), or NaN if it did not say */
    public record Result(Map<String, Answer> answers, long inputTokens, double costUsd) {
        public Result(Map<String, Answer> answers, long inputTokens) {
            this(answers, inputTokens, Double.NaN);
        }
    }

    public static final class JevException extends RuntimeException {
        public JevException(String message) {
            super(message);
        }

        public JevException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final HttpClient http;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Gson gson = new Gson();
    private volatile String lastBody;

    public JevClient(String baseUrl, String path, String apiKey, String model) {
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
        this.endpoint = URI.create(stripSlash(baseUrl) + path);
        this.apiKey = apiKey;
        this.model = model;
    }

    /** Puts the questions about {@code state} to the model. {@code timeout} null = wait as long as it takes. */
    public Result ask(String state, Map<String, Question> questions, Duration timeout) {
        final JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("state", state);
        final JsonObject qs = new JsonObject();
        for (Map.Entry<String, Question> e : questions.entrySet()) {
            final Question q = e.getValue();
            final JsonObject jq = new JsonObject();
            jq.addProperty("type", q.type());
            jq.addProperty("instructions", q.instructions());
            if (q.criteria() != null) {
                jq.add("criteria", gson.toJsonTree(q.criteria()));
            } else if ("noul".equals(q.type())) {
                // the System One schema (OpenRouter's at least) wants guidance for both answers of a yes/no question
                final JsonObject c = new JsonObject();
                c.addProperty("true", "Yes.");
                c.addProperty("false", "No.");
                jq.add("criteria", c);
            }
            qs.add(e.getKey(), jq);
        }
        body.add("questions", qs);

        lastBody = gson.toJson(body);
        final HttpRequest.Builder req = HttpRequest.newBuilder(endpoint)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body), StandardCharsets.UTF_8));
        if (timeout != null) {
            req.timeout(timeout);
        }
        final HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new JevException("decision model request failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JevException("interrupted while waiting for the decision model", e);
        }
        if (resp.statusCode() / 100 != 2) {
            final String text = resp.body() == null ? "" : resp.body();
            throw new JevException("decision model answered HTTP " + resp.statusCode() + ": "
                    + (text.length() > 300 ? text.substring(0, 300) + "..." : text));
        }
        return parse(resp.body(), questions);
    }

    /** The JSON body of the last request sent: the game state and the questions, exactly as the model received them. */
    public String lastRequestBody() {
        return lastBody;
    }

    static Result parse(String text, Map<String, Question> questions) {
        final JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new JevException("decision model answer is not JSON", e);
        }
        final JsonObject answers = root.has("answers") && root.get("answers").isJsonObject() ? root.getAsJsonObject("answers") : null;
        if (answers == null) {
            throw new JevException("decision model answer has no answers");
        }
        final Map<String, Answer> out = new LinkedHashMap<>();
        for (String key : questions.keySet()) {
            final JsonElement a = answers.get(key);
            if (a == null || !a.isJsonObject()) {
                throw new JevException("decision model did not answer question " + key);
            }
            out.put(key, answer(a.getAsJsonObject(), questions.get(key).type()));
        }
        long inputTokens = 0;
        double cost = Double.NaN;
        if (root.has("usage") && root.get("usage").isJsonObject()) {
            final JsonObject u = root.getAsJsonObject("usage");
            for (String k : new String[] {"input_tokens", "prompt_tokens"}) {
                if (u.has(k) && u.get(k).isJsonPrimitive()) {
                    inputTokens = u.get(k).getAsLong();
                    break;
                }
            }
            if (u.has("cost") && u.get("cost").isJsonPrimitive()) {
                cost = u.get("cost").getAsDouble();
            }
        }
        return new Result(out, inputTokens, cost);
    }

    private static Answer answer(JsonObject a, String type) {
        if ("noul".equals(type)) {
            final double p = number(a, "noul");
            return new Answer(type, null, p, Math.max(p, 1 - p));
        }
        if (!a.has("choice") || a.get("choice").isJsonNull()) {
            throw new JevException("decision model gave no choice");
        }
        final String choice = a.get("choice").getAsString();
        double confidence = a.has("confidence") ? number(a, "confidence") : Double.NaN;
        if (Double.isNaN(confidence) && a.has("probabilities") && a.get("probabilities").isJsonObject()) {
            final JsonElement p = a.getAsJsonObject("probabilities").get(choice);
            confidence = p == null ? Double.NaN : p.getAsDouble();
        }
        if (Double.isNaN(confidence)) {
            throw new JevException("decision model gave no confidence");
        }
        return new Answer(type, choice, confidence, confidence);
    }

    private static double number(JsonObject o, String key) {
        final JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) {
            throw new JevException("decision model answer lacks " + key);
        }
        return e.getAsDouble();
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
