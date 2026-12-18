package forge.gamemodes.match;

public enum LobbySlotType {
    LOCAL,
    AI,
    OPEN,
    REMOTE,
    /** A computer seat played by a language model (offered only when a {@link LlmPlayerProvider} is on the classpath). */
    LLM;

    /** True for seats the computer plays: the built-in AI and the LLM. */
    public boolean isComputer() {
        return this == AI || this == LLM;
    }
}
