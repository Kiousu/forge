package forge.sound;

import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;

/**
 * The sound that tells a player the game is asking them what to do with priority.
 *
 * <p>A screen plays it from its {@code alertUser()}, which the game calls each time it shows that screen's player
 * the priority prompt. A priority that is passed for the player (a yield, a skipped phase) shows no prompt and so
 * makes no sound. In a network game the call reaches each player's own machine, so the sound plays where the
 * player sits and follows that machine's settings.
 */
public final class PriorityAlert {

    private PriorityAlert() {
    }

    /** Plays the sound, if the player has it turned on. A chime still playing is not started a second time. */
    public static void sound() {
        if (FModel.getPreferences().getPrefBoolean(FPref.UI_SOUND_ON_PRIORITY)) {
            SoundSystem.instance.play(SoundEffectType.Priority, SoundEffectType.Priority.isSynced());
        }
    }
}
