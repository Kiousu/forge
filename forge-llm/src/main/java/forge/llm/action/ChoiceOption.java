package forge.llm.action;

/**
 * One option of a CHOICE decision: a target, a mode, a card from a list, a number. The controller asks the
 * agent to pick between {@code minPicks} and {@code maxPicks} of these and maps the ids back to the payloads.
 *
 * @param <T> what picking this option means to the controller (a card, a player, a mode...)
 */
public final class ChoiceOption<T> extends GameAction {
    private final T payload;
    private final String description;
    private final String key;
    private final TargetKind targetKind;
    private final int weight;

    public ChoiceOption(T payload, String description, String key, TargetKind targetKind) {
        this(payload, description, key, targetKind, 0);
    }

    /** @param weight a hint for stub agents (for example, 1 marks the options the built-in AI would pick) */
    public ChoiceOption(T payload, String description, String key, TargetKind targetKind, int weight) {
        this.weight = weight;
        this.payload = payload;
        this.description = description;
        this.key = key;
        this.targetKind = targetKind == null ? TargetKind.NONE : targetKind;
    }

    public T payload() {
        return payload;
    }

    @Override
    public Type type() {
        return Type.CHOICE;
    }

    @Override
    public String describe() {
        return description;
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public int weight() {
        return weight;
    }

    @Override
    public TargetKind targetKind() {
        return targetKind;
    }
}
