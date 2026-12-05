package forge.gamemodes.match;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.player.actions.PlayerAction;
import forge.gamemodes.match.MacroMenu.Entry;
import forge.interfaces.IMacroSystem;

/** Which macro entries a match menu offers for the state of the recorder, and what each one asks of it. */
public class MacroMenuShould {
    private FakeMacros macros;

    @BeforeMethod
    public void makeRecorder() {
        macros = new FakeMacros();
    }

    // ------------------------------------------------------------------------------------------ what is offered

    @Test
    public void offerOnlyRecordWhenNothingIsRecorded() {
        assertThat(MacroMenu.entriesFor(macros)).containsExactly(Entry.RECORD);
    }

    @Test
    public void offerOnlyStopWhileRecording() {
        macros.recording = true;
        macros.replaying = true; // not a state the recorder gets into, but Play must not be offered then
        macros.hasActions = true;

        assertThat(MacroMenu.entriesFor(macros)).containsExactly(Entry.STOP_RECORDING);
    }

    @Test
    public void offerRecordAndPlayOnceAMacroExists() {
        macros.hasActions = true;

        assertThat(MacroMenu.entriesFor(macros)).containsExactly(Entry.RECORD, Entry.PLAY);
    }

    @Test
    public void offerOnlyStopWhileAMacroPlays() {
        macros.hasActions = true;
        macros.replaying = true;

        assertThat(MacroMenu.entriesFor(macros)).containsExactly(Entry.STOP_PLAYBACK);
    }

    // watching a match without a player of one's own: there is no recorder
    @Test
    public void offerNothingWithoutARecorder() {
        assertThat(MacroMenu.entriesFor(null)).isEmpty();
    }

    // ------------------------------------------------------------------------------------------ what an entry does

    @Test
    public void startAndStopRecordingThroughTheSameCall() {
        Entry.RECORD.run(macros);
        Entry.STOP_RECORDING.run(macros);

        assertThat(macros.calls).containsExactly("setRememberedActions", "setRememberedActions");
    }

    @Test
    public void askForTheRepeatCountWhenPlaying() {
        Entry.PLAY.run(macros);

        assertThat(macros.calls).containsExactly("repeatRememberedActions");
    }

    @Test
    public void cancelThePlayback() {
        Entry.STOP_PLAYBACK.run(macros);

        assertThat(macros.calls).containsExactly("cancelCurrentMacro");
    }

    @Test
    public void nameItsLabels() {
        assertThat(Entry.RECORD.labelKey()).isEqualTo("lblMacroRecordStartTooltip");
        assertThat(Entry.STOP_RECORDING.labelKey()).isEqualTo("lblMacroRecordStopTooltip");
        assertThat(Entry.PLAY.labelKey()).isEqualTo("lblMacroPlayTooltip");
        assertThat(Entry.STOP_PLAYBACK.labelKey()).isEqualTo("lblMacroStopPlayback");
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** A recorder whose state the test sets, and which notes what is asked of it. */
    private static final class FakeMacros implements IMacroSystem {
        private boolean recording;
        private boolean replaying;
        private boolean hasActions;
        private final List<String> calls = new ArrayList<>();

        @Override public boolean isRecording() { return recording; }
        @Override public boolean isReplaying() { return replaying; }
        @Override public boolean hasRememberedActions() { return hasActions; }
        @Override public void setRememberedActions() { calls.add("setRememberedActions"); }
        @Override public void repeatRememberedActions() { calls.add("repeatRememberedActions"); }
        @Override public void nextRememberedAction() { calls.add("nextRememberedAction"); }
        @Override public void cancelCurrentMacro() { calls.add("cancelCurrentMacro"); }
        @Override public void addRememberedAction(final PlayerAction action) { }
        @Override public String playbackText() { return null; }
    }
}
