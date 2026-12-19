package forge.llm.tier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import forge.llm.action.AttackAction;
import forge.llm.action.BlockAction;
import forge.llm.action.GameAction;
import forge.llm.action.PriorityActionEnumerator;
import forge.llm.agent.AgentChoice;
import forge.llm.agent.AgentRequest;

/**
 * Turns a decision into questions for the decision model and its answers back into a choice:
 * <ul>
 * <li>priority: one choice among all actions (passing included);</li>
 * <li>attacks: for each creature, a choice between staying home and each defender it may attack;</li>
 * <li>blocks: for each creature, a choice between not blocking and each attacker it may block;</li>
 * <li>a choice of one: one choice among the options; a choice of several: a yes/no per option, taking the yeses,
 *     then adding the likeliest or dropping the least likely to meet the count.</li>
 * </ul>
 * The decision's confidence is the lowest confidence among its answers.
 */
public final class JevDecider {
    /** The most criteria one choice question may hold. */
    static final int MAX_CRITERIA = 255;

    /** The decision model's answer and how sure it was. */
    /** @param costUsd what the provider reported the call cost, NaN if it did not say */
    public record Decision(AgentChoice choice, double confidence, long inputTokens, double costUsd) {
        public Decision(AgentChoice choice, double confidence, long inputTokens) {
            this(choice, confidence, inputTokens, Double.NaN);
        }
    }

    /** The decision cannot be put to the decision model in its question types. */
    public static final class Unexpressible extends RuntimeException {
        public Unexpressible(String message) {
            super(message);
        }
    }

    private final JevClient client;

    /** What the model was last sent (state and questions), for the game log; null before the first call. */
    public String lastRequestBody() {
        return client.lastRequestBody();
    }

    public JevDecider(JevClient client) {
        this.client = client;
    }

    public Decision decide(AgentRequest request, String state, Duration timeout) {
        final String headline = request.context().headline() == null || request.context().headline().isBlank()
                ? "Choose the best option." : request.context().headline();
        return switch (request.kind()) {
            case PRIORITY -> single(request, state, headline, false, timeout);
            case ATTACK -> attacks(request, state, timeout);
            case BLOCK -> blocks(request, state, timeout);
            case CHOICE -> request.maxPicks() <= 1
                    ? single(request, state, headline, request.minPicks() == 0, timeout)
                    : several(request, state, headline, timeout);
        };
    }

    // ---- one pick ----

    private Decision single(AgentRequest request, String state, String headline, boolean allowNone, Duration timeout) {
        final Map<String, String> criteria = new LinkedHashMap<>();
        if (allowNone) {
            criteria.put("none", "Choose nothing.");
        }
        for (GameAction a : request.options()) {
            criteria.put(key(a.id()), a.describe());
        }
        checkSize(criteria);
        final String instructions = "You are the player described as 'You' in the state, playing to win this game of "
                + "Magic: The Gathering. " + headline + " Pick the option that best serves your plan.";
        final JevClient.Result r = client.ask(state, Map.of("q", JevClient.Question.choice(instructions, criteria)), timeout);
        final JevClient.Answer a = r.answers().get("q");
        final List<Integer> ids = "none".equals(a.choice()) ? List.of() : List.of(idOf(a.choice(), request));
        return new Decision(AgentChoice.of(ids, ""), a.confidence(), r.inputTokens(), r.costUsd());
    }

    // ---- attacks ----

    private Decision attacks(AgentRequest request, String state, Duration timeout) {
        final Map<Integer, List<AttackAction>> byAttacker = new LinkedHashMap<>();
        for (GameAction a : request.options()) {
            if (!(a instanceof AttackAction atk)) {
                throw new Unexpressible("an attack option is not an attack: " + a.describe());
            }
            byAttacker.computeIfAbsent(atk.attacker().getId(), k -> new ArrayList<>()).add(atk);
        }
        final Map<String, JevClient.Question> questions = new LinkedHashMap<>();
        final Map<String, Map<String, Integer>> keyToId = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<AttackAction>> e : byAttacker.entrySet()) {
            final Map<String, String> criteria = new LinkedHashMap<>();
            final Map<String, Integer> ids = new LinkedHashMap<>();
            criteria.put("none", "Do not attack with it.");
            for (AttackAction a : e.getValue()) {
                criteria.put(key(a.id()), a.describe());
                ids.put(key(a.id()), a.id());
            }
            checkSize(criteria);
            final String q = "c" + e.getKey();
            questions.put(q, JevClient.Question.choice("You are the player described as 'You' in the state, declaring "
                    + "attackers in Magic: The Gathering. Should " + PriorityActionEnumerator.cardLabel(e.getValue().get(0).attacker())
                    + " attack this combat, and whom? Other creatures are decided "
                    + "separately; assume you attack sensibly with them.", criteria));
            keyToId.put(q, ids);
        }
        return combine(questions, keyToId, state, timeout);
    }

    // ---- blocks ----

    private Decision blocks(AgentRequest request, String state, Duration timeout) {
        final Map<Integer, List<BlockAction>> byBlocker = new LinkedHashMap<>();
        for (GameAction a : request.options()) {
            if (!(a instanceof BlockAction blk)) {
                throw new Unexpressible("a block option is not a block: " + a.describe());
            }
            byBlocker.computeIfAbsent(blk.blocker().getId(), k -> new ArrayList<>()).add(blk);
        }
        final Map<String, JevClient.Question> questions = new LinkedHashMap<>();
        final Map<String, Map<String, Integer>> keyToId = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<BlockAction>> e : byBlocker.entrySet()) {
            final Map<String, String> criteria = new LinkedHashMap<>();
            final Map<String, Integer> ids = new LinkedHashMap<>();
            criteria.put("none", "Do not block with it.");
            for (BlockAction b : e.getValue()) {
                criteria.put(key(b.id()), b.describe());
                ids.put(key(b.id()), b.id());
            }
            checkSize(criteria);
            final String q = "c" + e.getKey();
            questions.put(q, JevClient.Question.choice("You are the player described as 'You' in the state, declaring "
                    + "blockers in Magic: The Gathering. Should " + PriorityActionEnumerator.cardLabel(e.getValue().get(0).blocker())
                    + " block, and which attacker? Other "
                    + "creatures are decided separately; assume you block sensibly with them.", criteria));
            keyToId.put(q, ids);
        }
        return combine(questions, keyToId, state, timeout);
    }

    private Decision combine(Map<String, JevClient.Question> questions, Map<String, Map<String, Integer>> keyToId,
                             String state, Duration timeout) {
        if (questions.isEmpty()) {
            return new Decision(AgentChoice.none(""), 1.0, 0);
        }
        final JevClient.Result r = client.ask(state, questions, timeout);
        final List<Integer> ids = new ArrayList<>();
        double confidence = 1.0;
        for (Map.Entry<String, JevClient.Answer> e : r.answers().entrySet()) {
            final JevClient.Answer a = e.getValue();
            confidence = Math.min(confidence, a.confidence());
            if ("none".equals(a.choice())) {
                continue;
            }
            final Integer id = keyToId.get(e.getKey()).get(a.choice());
            if (id == null) {
                throw new JevClient.JevException("decision model chose an unknown option " + a.choice());
            }
            ids.add(id);
        }
        return new Decision(AgentChoice.of(ids, ""), confidence, r.inputTokens(), r.costUsd());
    }

    // ---- several picks ----

    private Decision several(AgentRequest request, String state, String headline, Duration timeout) {
        if (request.options().size() > MAX_CRITERIA) {
            throw new Unexpressible("too many options for the decision model");
        }
        final Map<String, JevClient.Question> questions = new LinkedHashMap<>();
        for (GameAction a : request.options()) {
            questions.put(key(a.id()), JevClient.Question.noul("You are the player described as 'You' in the state, "
                    + "playing Magic: The Gathering. " + headline + " Should your picks include this one: "
                    + a.describe() + "?"));
        }
        final JevClient.Result r = client.ask(state, questions, timeout);
        final List<Map.Entry<String, JevClient.Answer>> ranked = new ArrayList<>(r.answers().entrySet());
        ranked.sort(Comparator.comparingDouble((Map.Entry<String, JevClient.Answer> e) -> e.getValue().probability()).reversed());
        int count = (int) ranked.stream().filter(e -> e.getValue().probability() > 0.5).count();
        count = Math.max(request.minPicks(), Math.min(request.maxPicks(), count));
        final List<Integer> ids = new ArrayList<>();
        double confidence = 1.0;
        for (Map.Entry<String, JevClient.Answer> e : ranked) {
            confidence = Math.min(confidence, e.getValue().confidence());
        }
        for (int i = 0; i < count; i++) {
            ids.add(idOf(ranked.get(i).getKey(), request));
        }
        return new Decision(AgentChoice.of(ids, ""), confidence, r.inputTokens(), r.costUsd());
    }

    // ---- helpers ----

    private static String key(int id) {
        return "o" + id;
    }

    private static int idOf(String key, AgentRequest request) {
        if (key != null && key.startsWith("o")) {
            try {
                final int id = Integer.parseInt(key.substring(1));
                for (GameAction a : request.options()) {
                    if (a.id() == id) {
                        return id;
                    }
                }
            } catch (NumberFormatException ignored) {
                // falls through
            }
        }
        throw new JevClient.JevException("decision model chose an unknown option " + key);
    }

    private static void checkSize(Map<String, String> criteria) {
        if (criteria.size() > MAX_CRITERIA) {
            throw new Unexpressible("too many options for the decision model");
        }
    }
}
