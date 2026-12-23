package forge.llm.control;

import java.util.EnumSet;
import java.util.Set;

import forge.game.phase.PhaseType;

/** Tunables for one LLM-controlled player. Defaults are sensible for an MVP; all fields are mutable. */
public final class LlmPlayerConfig {

    /** Hard cap on agent consultations in one turn (anyone's); beyond it the player passes (the fixed defaults). */
    public int maxConsultationsPerTurn = 80;

    /**
     * A value for X in a mana cost is chosen by the strongest model alone when X could be this much or more (0: never).
     * Agents with one model ignore it.
     */
    public int strategistXFrom = 5;

    /** How many times an invalid answer is sent back to the agent, with the problem spelled out, before the person is asked. */
    public int maxRetries = 1;

    /**
     * How many times a failed model call (an error, a timeout, an unreachable model) is tried again before the person
     * running the game is asked what to do. The waits between tries double from {@link #retryBaseDelayMs}, up to
     * {@link #retryMaxDelayMs}.
     */
    public int failureRetries = 10;
    public long retryBaseDelayMs = 1000;
    public long retryMaxDelayMs = 60_000;

    /**
     * Who decides when the model cannot: "ask" (the person running the game, in Forge's window or on the terminal;
     * the seat concedes if nobody can be asked), "default" (the fixed rules-legal default) or "concede".
     */
    public String onFailure = "ask";

    /** Where every step and model call of the game is logged ({@link forge.llm.log.EventLog#OFF} for nowhere). */
    public transient forge.llm.log.EventLog log = forge.llm.log.EventLog.OFF;

    /** Set by launchers that have a window to ask in; null means "work it out from {@link #onFailure}". */
    public transient FailureResolver resolver;

    /** The resolver to use: the one set, or one for {@link #onFailure}. */
    public FailureResolver resolver() {
        if (resolver != null && "ask".equals(onFailure)) {
            return resolver;
        }
        return switch (onFailure) {
            case "default" -> FailureResolver.USE_DEFAULT;
            case "concede" -> FailureResolver.CONCEDE;
            default -> System.console() != null ? new ConsoleFailureResolver(System.console()) : FailureResolver.CONCEDE;
        };
    }

    /**
     * Wall-clock limit for one agent call (a decision or a plan). A call that exceeds it is abandoned and
     * treated as an agent failure, so a hung model can never hang the game. 0 = no limit. It must be longer than
     * the deadlines of the tiers together (3 s, 20 s and 300 s), or it would cut a model off before its own deadline.
     */
    public int decisionTimeoutSeconds = 360;

    /**
     * When the top of the stack is the player's own spell/ability, do not ask the agent whether to act before it
     * resolves - just let it resolve. Off by default: acting in response to one's own trigger is sometimes the play
     * (an ability that needs the creature's power as it is before a doubling resolves), and with this on the model is
     * never given the chance. On saves a model call after every spell cast that leaves something the seat could do.
     */
    public boolean autoPassOnOwnStackItem = false;

    /** On an opponent's turn, consult the agent whenever something of the opponent's is on the stack. */
    public boolean respondToOpponentStackItems = true;

    /**
     * On an opponent's turn with an empty stack, the only steps worth waking the agent for (and only if it
     * has a legal instant-speed action there). The beginning of combat is one: it is the last moment to act on a
     * creature before it is declared as an attacker.
     */
    public Set<PhaseType> opponentTurnWindows = EnumSet.of(
            PhaseType.COMBAT_BEGIN, PhaseType.COMBAT_DECLARE_ATTACKERS, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.END_OF_TURN);

    /** On the player's own turn, steps in which the agent is consulted when it has a legal action. Default: all. */
    public Set<PhaseType> ownTurnWindows = EnumSet.allOf(PhaseType.class);

    /**
     * Ask the agent for a game plan at the first decision with cards in hand and a turn plan at the first decision of
     * each own turn (again after the draw step if that decision came before it). Agents that make no plans (the stubs) answer with nothing, at no cost.
     */
    public boolean plans = true;

    /**
     * In another player's turn, ask the strategist for a plan for the rest of that turn at the seat's first priority
     * decision with something to respond with. One strategist call per such turn; none where the seat can only pass.
     * Off with {@link #plans}.
     */
    public boolean responsePlans = true;

    /**
     * A plan is made at a decision. With this on, the strategist answers that decision in the same call and the seat
     * plays its answer without asking another model; off, the plan is advice only and the decision takes the usual route.
     */
    public boolean planDecides = true;

    /** Longest match log (in lines) shown in a full prompt; 0 = unlimited. */
    public int maxLogLines = 0;

}
