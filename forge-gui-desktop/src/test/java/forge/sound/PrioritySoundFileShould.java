package forge.sound;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.File;

/**
 * The file behind the priority sound, as the desktop reads it.
 */
public class PrioritySoundFileShould {

    // The desktop turns each MP3 into plain samples itself; a file it cannot read leaves the sound silent, with no error
    @Test
    public void beReadableByTheDesktopsOwnDecoder() throws Exception {
        final File file = new File("../forge-gui/res/sound/priority.mp3");

        final byte[] samples = AudioClip.samplesOf(file);

        // Under a second and a half of sound at the mixer's rate, and not silence
        final float seconds = samples.length / (SoftwareMixer.FORMAT.getFrameSize() * SoftwareMixer.FORMAT.getFrameRate());
        Assert.assertTrue(seconds > 0.3f && seconds < 1.5f, "length in seconds: " + seconds);
        int loudest = 0;
        for (final byte sample : samples) {
            loudest = Math.max(loudest, Math.abs(sample));
        }
        Assert.assertTrue(loudest > 16, "loudest byte of the decoded samples: " + loudest);
    }
}
