package forge.gamemodes.match;

import java.util.List;
import java.util.function.Consumer;

import forge.interfaces.IMacroSystem;

/** The macro entries a match menu offers for the state of the recorder, and what each one asks of it. */
public final class MacroMenu {
    private MacroMenu() { }

    public enum Entry {
        RECORD("lblMacroRecordStartTooltip", IMacroSystem::setRememberedActions),
        /** Stopping a recording goes on to ask how many times to repeat it. */
        STOP_RECORDING("lblMacroRecordStopTooltip", IMacroSystem::setRememberedActions),
        PLAY("lblMacroPlayTooltip", IMacroSystem::repeatRememberedActions),
        STOP_PLAYBACK("lblMacroStopPlayback", IMacroSystem::cancelCurrentMacro);

        private final String labelKey;
        private final Consumer<IMacroSystem> action;

        Entry(final String labelKey, final Consumer<IMacroSystem> action) {
            this.labelKey = labelKey;
            this.action = action;
        }

        public String labelKey() {
            return labelKey;
        }

        /** May open a dialog and wait for its answer: not for the thread that draws the interface. */
        public void run(final IMacroSystem macros) {
            action.accept(macros);
        }
    }

    /** @return the entries to show, in order; none when there is no recorder */
    public static List<Entry> entriesFor(final IMacroSystem macros) {
        if (macros == null) {
            return List.of();
        }
        if (macros.isRecording()) {
            return List.of(Entry.STOP_RECORDING);
        }
        if (macros.isReplaying()) {
            return List.of(Entry.STOP_PLAYBACK);
        }
        return macros.hasRememberedActions() ? List.of(Entry.RECORD, Entry.PLAY) : List.of(Entry.RECORD);
    }
}
