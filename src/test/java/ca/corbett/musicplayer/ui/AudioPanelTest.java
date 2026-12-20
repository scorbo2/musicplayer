package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.AudioData;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the staleness decision that gates settings-driven waveform regeneration (Issue #123).
 * <p>
 * {@link AudioPanel#isRenderStillCurrent} is the single source of truth for "has anything
 * superseded this render?", and it is deliberately a pure function so it can be exercised here
 * without constructing an {@link AudioPanel} (whose constructor pulls in the whole Swing UI and
 * {@code AppConfig}) or touching the real rasterizer. The async delivery, coalescing and EDT
 * callback behaviour that this predicate feeds into are covered by {@link WaveformRendererTest}.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class AudioPanelTest {

    // -----------------------------------------------------------------------
    // isRenderStillCurrent: the happy path
    // -----------------------------------------------------------------------

    @Test
    void isRenderStillCurrent_sameTrackAndGeneration_shouldReturnTrue() throws IOException {
        // GIVEN a render submitted for the track that is still on display, under the latest
        // reload generation:
        AudioData displayed = newAudioData();
        AudioData submitted = displayed;
        long generation = 7L;

        // WHEN we ask whether that render is still current:
        boolean current = AudioPanel.isRenderStillCurrent(displayed, generation, submitted, generation);

        // THEN it should be - nothing has superseded it:
        assertTrue(current, "A render for the displayed track at the latest generation is still current");
    }

    // -----------------------------------------------------------------------
    // isRenderStillCurrent: superseded by a track change
    // -----------------------------------------------------------------------

    @Test
    void isRenderStillCurrent_trackReplaced_shouldReturnFalse() throws IOException {
        // GIVEN a render submitted for one track, while a different track is now on display:
        AudioData displayed = newAudioData();
        AudioData submitted = newAudioData(); // a distinct AudioData instance
        long generation = 3L;

        // WHEN we ask whether that render is still current:
        boolean current = AudioPanel.isRenderStillCurrent(displayed, generation, submitted, generation);

        // THEN it should be dropped - the user has moved on to another track:
        assertFalse(current, "A render for a track that is no longer displayed must be discarded");
    }

    @Test
    void isRenderStillCurrent_panelCleared_shouldReturnFalse() throws IOException {
        // GIVEN a render submitted for a track, but the panel has since been cleared (no track on
        // display):
        AudioData displayed = null;
        AudioData submitted = newAudioData();
        long generation = 5L;

        // WHEN we ask whether that render is still current:
        boolean current = AudioPanel.isRenderStillCurrent(displayed, generation, submitted, generation);

        // THEN it should be dropped - there is nothing on screen to apply it to:
        assertFalse(current, "A render cannot be applied once the panel has been cleared");
    }

    // -----------------------------------------------------------------------
    // isRenderStillCurrent: superseded by a newer settings reload
    // -----------------------------------------------------------------------

    @Test
    void isRenderStillCurrent_generationAdvanced_shouldReturnFalse() throws IOException {
        // GIVEN a render submitted under an older reload generation, while a newer settings change
        // has since bumped the generation:
        AudioData track = newAudioData();
        long submittedGeneration = 4L;
        long currentGeneration = 5L;

        // WHEN we ask whether that render is still current:
        boolean current = AudioPanel.isRenderStillCurrent(track, currentGeneration, track, submittedGeneration);

        // THEN it should be dropped - a newer render will show the latest settings, so applying this
        // one would only flash stale settings on screen:
        assertFalse(current, "A render superseded by a newer settings reload must be discarded");
    }

    @Test
    void isRenderStillCurrent_trackReplacedAndGenerationAdvanced_shouldReturnFalse() throws IOException {
        // GIVEN a render that has been superseded on both axes (new track and newer generation):
        AudioData displayed = newAudioData();
        AudioData submitted = newAudioData();

        // WHEN we ask whether that render is still current:
        boolean current = AudioPanel.isRenderStillCurrent(displayed, 9L, submitted, 8L);

        // THEN it should be dropped:
        assertFalse(current, "A render superseded by both a track change and a newer reload is not current");
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Builds a distinct {@link AudioData} for reference-identity comparisons. The predicate only
     * ever compares AudioData by reference, so the contents are irrelevant; a short, valid WAV is
     * all the constructor needs (mirroring the approach in {@link WaveformRendererTest}).
     */
    private static AudioData newAudioData() throws IOException {
        return new AudioData(createShortWavFile());
    }

    private static File createShortWavFile() throws IOException {
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, false);
        byte[] silence = new byte[44100 * 2]; // one second of 16-bit mono silence
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(silence), format, silence.length / 2);

        File file = File.createTempFile("musicplayer-audiopanel-test", ".wav");
        file.deleteOnExit();
        try {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, file);
        }
        finally {
            stream.close();
        }

        return file;
    }
}