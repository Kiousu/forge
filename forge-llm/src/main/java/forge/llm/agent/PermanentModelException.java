package forge.llm.agent;

/**
 * A model call failed in a way that trying the same call again cannot fix: the key was rejected, the model does not
 * exist, the server refuses the request as it is, or the reply was cut off at the output limit. The controller does
 * not wait and try again; it asks the person running the game at once.
 */
public final class PermanentModelException extends RuntimeException {
    public PermanentModelException(String message, Throwable cause) {
        super(message, cause);
    }
}
