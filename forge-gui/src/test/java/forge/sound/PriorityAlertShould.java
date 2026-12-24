package forge.sound;

import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.localinstance.properties.ForgePreferences;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The sound a screen plays when its player is asked what to do with priority.
 */
public class PriorityAlertShould {

    private static final FPref[] TOUCHED = {
            FPref.UI_SOUND_ON_PRIORITY, FPref.UI_ENABLE_SOUNDS, FPref.UI_ALT_SOUND_SYSTEM, FPref.UI_VOL_SOUNDS };

    private IGuiBase previousGuiBase;
    private IGuiBase guiBase;
    private IAudioClip clip;
    private final Map<FPref, String> before = new EnumMap<>(FPref.class);

    @BeforeMethod
    public void aDesktopWithItsSoundsOn() {
        previousGuiBase = GuiBase.getInterface();
        guiBase = Mockito.mock(IGuiBase.class);
        Mockito.when(guiBase.getAssetsDir()).thenReturn(""); // the profile folders are resolved against it
        GuiBase.setInterface(guiBase);

        final ForgePreferences prefs = FModel.getPreferences();
        for (final FPref pref : TOUCHED) {
            before.put(pref, prefs.getPref(pref));
        }
        prefs.setPref(FPref.UI_ENABLE_SOUNDS, true);
        prefs.setPref(FPref.UI_ALT_SOUND_SYSTEM, false);
        prefs.setPref(FPref.UI_VOL_SOUNDS, "100");

        // A clip that has finished playing, as a sound not heard for a while has
        clip = Mockito.mock(IAudioClip.class);
        Mockito.when(clip.isDone()).thenReturn(true);
        Mockito.when(guiBase.createAudioClip("priority")).thenReturn(clip);
        SoundSystem.instance.invalidateSoundCache();
    }

    @AfterMethod
    public void putTheSettingsBack() {
        SoundSystem.instance.invalidateSoundCache();
        final ForgePreferences prefs = FModel.getPreferences();
        before.forEach(prefs::setPref);
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void playThePrioritySoundWhenItsSettingIsOn() {
        FModel.getPreferences().setPref(FPref.UI_SOUND_ON_PRIORITY, true);

        PriorityAlert.sound();

        Mockito.verify(clip).play(1f);
    }

    @Test
    public void staySilentWhenItsSettingIsOff() {
        FModel.getPreferences().setPref(FPref.UI_SOUND_ON_PRIORITY, false);

        PriorityAlert.sound();

        Mockito.verify(guiBase, Mockito.never()).createAudioClip(anyString());
        Mockito.verify(clip, Mockito.never()).play(anyFloat());
    }

    // Two prompts a moment apart, as after a spell of one's own: the second must not start a second chime over the first
    @Test
    public void notStartASecondChimeOverOneStillPlaying() {
        FModel.getPreferences().setPref(FPref.UI_SOUND_ON_PRIORITY, true);
        Mockito.when(clip.isDone()).thenReturn(false);

        PriorityAlert.sound();

        Mockito.verify(clip, Mockito.never()).play(anyFloat());
    }

    // A player who never opens the settings is the one who misses their priority
    @Test
    public void beOnUntilThePlayerTurnsItOff() {
        assertThat(FPref.UI_SOUND_ON_PRIORITY.getDefault()).isEqualTo("true");
    }

    // The game looks a sound up by the name in SoundEffectType; a name with no file behind it plays nothing
    @Test
    public void haveItsSoundFileInTheDefaultSoundSet() {
        final File file = new File("res/sound", SoundEffectType.Priority.getResourceFileName() + ".mp3");

        assertThat(file).as("the priority sound, looked for from %s", new File("").getAbsolutePath()).isFile();
    }
}
