package forge.llm.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import forge.llm.action.GameAction;

/**
 * Plays a logged game again up to a point, then lets the real agent go on from there.
 *
 * <p>A game started with the same seed, seats and decks asks the same questions in the same order as long as it gets
 * the same answers. This agent gives the answers, plans and summaries a game log ({@code game-N.jsonl}) holds, for
 * every call logged before a chosen event number, without asking any model; from that call on the live agent plays.
 * Every decision is checked against the log first (same session, same options): a game that has left the logged one
 * is reported, and the live agent takes over at once.</p>
 */
public final class ReplayAgent implements DecisionAgent {
    private enum Type { DECIDE, PLAN, SUMMARY }

    /** One logged call of the agent, in the order the calls were made. */
    private static final class Logged {
        private final long seq;
        private final Type type;
        private final String who;    // DECIDE: the session key; PLAN and SUMMARY: the player's name
        private final String detail; // DECIDE: the option lines; PLAN and SUMMARY: the purpose as logged
        private List<Integer> ids;
        private String text;
        private boolean failed;

        private Logged(long seq, Type type, String who, String detail) {
            this.seq = seq;
            this.type = type;
            this.who = who;
            this.detail = detail;
        }
    }

    private final Deque<Logged> queue = new ArrayDeque<>();
    private final DecisionAgent live;
    private final Consumer<String> onDivergence;
    private boolean handedOver;
    private int replayed;
    private int unlogged;

    /** Reads the calls logged before event {@code beforeSeq} from a game log file. */
    public static ReplayAgent fromLog(Path jsonl, long beforeSeq, DecisionAgent live, Consumer<String> onDivergence) throws IOException {
        return new ReplayAgent(Files.readAllLines(jsonl, StandardCharsets.UTF_8), beforeSeq, live, onDivergence);
    }

    /**
     * @param lines        the lines of a game log, one JSON object each; a last line cut off mid-write ends the log
     * @param beforeSeq    calls logged with a lower event number are replayed
     * @param live         the agent that plays from there on
     * @param onDivergence told when the game no longer matches the log
     */
    public ReplayAgent(List<String> lines, long beforeSeq, DecisionAgent live, Consumer<String> onDivergence) {
        this.live = live;
        this.onDivergence = onDivergence;
        final List<Logged> calls = new ArrayList<>();
        final Map<String, Logged> unanswered = new HashMap<>(); // per seat: its request that has no answer yet
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            final JsonObject e;
            try {
                e = JsonParser.parseString(line).getAsJsonObject();
            } catch (JsonParseException | IllegalStateException cutOff) {
                break;
            }
            final long seq = e.has("seq") ? e.get("seq").getAsLong() : -1;
            final String kind = text(e, "kind");
            final String seat = text(e, "seat");
            if ("request".equals(kind)) {
                unanswered.remove(seat);
                if (seq < beforeSeq) {
                    final Logged call = new Logged(seq, Type.DECIDE, text(e, "session"), text(e, "options"));
                    calls.add(call);
                    unanswered.put(seat, call);
                }
            } else if ("answer".equals(kind) || "refused".equals(kind)) {
                final Logged call = unanswered.remove(seat);
                if (call != null) {
                    call.ids = ids(e.get("ids"));
                    call.text = text(e, "reasoning");
                }
            } else if ("model-call".equals(kind) && seq < beforeSeq) {
                final String purpose = text(e, "purpose");
                if (purpose.endsWith(" plan")) {
                    final Logged call = new Logged(seq, Type.PLAN, seat, purpose);
                    call.text = text(e, "plan");
                    call.failed = "failed".equals(text(e, "outcome"));
                    calls.add(call);
                } else if (purpose.startsWith("summary of")) {
                    final Logged call = new Logged(seq, Type.SUMMARY, seat, purpose);
                    call.text = text(e, "summary");
                    calls.add(call);
                }
            }
        }
        for (Logged call : calls) {
            if (call.type == Type.DECIDE && call.ids == null) {
                break; // a question the log holds no answer to: the replay ends before it
            }
            queue.add(call);
        }
    }

    private static String text(JsonObject e, String key) {
        final JsonElement v = e.get(key);
        return v == null || v.isJsonNull() ? "" : v.isJsonPrimitive() ? v.getAsString() : v.toString();
    }

    private static List<Integer> ids(JsonElement v) {
        final List<Integer> out = new ArrayList<>();
        if (v == null || v.isJsonNull()) {
            return out;
        }
        if (v.isJsonArray()) {
            v.getAsJsonArray().forEach(id -> out.add(id.getAsInt()));
            return out;
        }
        for (String part : v.getAsString().replace("[", "").replace("]", "").split(",")) {
            if (!part.isBlank()) {
                out.add(Integer.parseInt(part.trim()));
            }
        }
        return out;
    }

    /** True once the live agent plays. */
    public boolean handedOver() {
        return handedOver;
    }

    /** How many logged calls were answered from the log. */
    public int replayed() {
        return replayed;
    }

    /** How many logged calls are still to be replayed. */
    public int remaining() {
        return queue.size();
    }

    @Override
    public AgentChoice decide(AgentRequest request) {
        final StringBuilder options = new StringBuilder();
        for (GameAction a : request.options()) {
            options.append(options.length() == 0 ? "" : "\n").append('[').append(a.id()).append("] ").append(a.describe());
        }
        final Logged call = next(Type.DECIDE, request.sessionKey(), options.toString(), false, "a decision in session "
                + request.sessionKey() + " with the options\n" + options);
        return call == null ? live.decide(request) : new AgentChoice(List.copyOf(call.ids), call.text);
    }

    @Override
    public String summarize(SummaryRequest request) {
        final Logged call = next(Type.SUMMARY, request.playerName(),
                "summary of " + (request.kind() == SummaryRequest.Kind.TURN ? "the turn" : "the opponents' turns"), true,
                "a summary for " + request.playerName());
        return call == null ? live.summarize(request) : call.text;
    }

    @Override
    public String plan(PlanRequest request) {
        final String kind = request.kind().name().toLowerCase(java.util.Locale.ROOT);
        final Logged call = next(Type.PLAN, request.playerName(), kind + " plan", true, "a " + kind + " plan for " + request.playerName());
        if (call == null) {
            return live.plan(request);
        }
        if (call.failed) {
            throw new IllegalStateException("this plan could not be made in the logged game");
        }
        return call.text;
    }

    /**
     * While the log is replayed a plan brings no answer: the decision it was made at is in the log as a decision of
     * its own, and is answered from there.
     */
    @Override
    public PlanAnswer planAndDecide(PlanRequest request) {
        return handedOver ? live.planAndDecide(request) : new PlanAnswer(plan(request), null);
    }

    @Override
    public void noteDecided(AgentRequest request, AgentChoice choice) {
        if (handedOver) {
            live.noteDecided(request, choice);
        }
    }

    @Override
    public void endSession(String sessionKey) {
        if (handedOver) {
            live.endSession(sessionKey);
        }
    }

    /**
     * The logged call this call is, taken off the queue; null if the live agent is to answer.
     *
     * @param mayBeUnlogged a plan or summary the log holds no record of (a stub agent's, or a summary whose model call
     *                      failed) is answered by the live agent without ending the replay
     */
    private synchronized Logged next(Type type, String who, String detail, boolean mayBeUnlogged, String asked) {
        if (handedOver) {
            return null;
        }
        final Logged head = queue.peek();
        if (head == null) {
            handOver();
            return null;
        }
        if (mayBeUnlogged && head.type != type) {
            unlogged++;
            return null;
        }
        if (head.type != type || !head.who.equals(who) || !head.detail.equals(detail)) {
            handOver();
            onDivergence.accept("the game asked for " + asked + "\nbut the log's next call (seq " + head.seq + ") is "
                    + head.type.name().toLowerCase(java.util.Locale.ROOT) + " for " + head.who + ":\n" + head.detail);
            return null;
        }
        queue.poll();
        replayed++;
        return head;
    }

    private void handOver() {
        handedOver = true;
        queue.clear();
        System.out.println("Replay: " + replayed + " logged calls answered from the log"
                + (unlogged == 0 ? "" : " (" + unlogged + " plans or summaries the log has no record of were made anew)")
                + "; the agent plays from here.");
    }
}
