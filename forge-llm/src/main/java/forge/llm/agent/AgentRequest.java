package forge.llm.agent;

import java.util.List;

import forge.llm.action.GameAction;

/**
 * One question put to the agent.
 *
 * @param sessionKey stable id of the conversation this belongs to (one per own turn; one per opponent turn
 *                   for responses). A real implementation keeps the model's conversation open per key.
 * @param newSession true on the first request of a session: {@code prompt} then carries the complete
 *                   context (decklist, the notes of the last turn, full log...). Otherwise it is an incremental update.
 * @param prompt     everything the model should read, already rendered as text
 * @param options    the legal choices; the agent answers with their ids. For PRIORITY the pass option
 *                   (id 0) is included.
 * @param minPicks   fewest ids the answer may hold (PRIORITY 1; ATTACK, BLOCK 0; CHOICE as asked)
 * @param maxPicks   most ids the answer may hold
 * @param context    routing information for agents that use several models; {@link DecisionContext#NONE} if unknown
 */
public record AgentRequest(String sessionKey, boolean newSession, DecisionKind kind, String prompt,
                           List<GameAction> options, int minPicks, int maxPicks, DecisionContext context) {

    public AgentRequest {
        context = context == null ? DecisionContext.NONE : context;
    }

    /** A request without routing context. */
    public AgentRequest(String sessionKey, boolean newSession, DecisionKind kind, String prompt,
                        List<GameAction> options, int minPicks, int maxPicks) {
        this(sessionKey, newSession, kind, prompt, options, minPicks, maxPicks, DecisionContext.NONE);
    }

    /** A request with the usual pick counts for its kind: one for PRIORITY, any number for ATTACK and BLOCK. */
    public AgentRequest(String sessionKey, boolean newSession, DecisionKind kind, String prompt, List<GameAction> options) {
        this(sessionKey, newSession, kind, prompt, options,
                kind == DecisionKind.PRIORITY ? 1 : 0,
                kind == DecisionKind.PRIORITY ? 1 : options.size());
    }
}
