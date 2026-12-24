package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.SpectrumAnalyzer;
import ca.corbett.musicplayer.audio.SpectrumTimeline;
import ca.corbett.musicplayer.audio.WaveformPeaks;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the "one decode pass, two outputs" behavior added by Issue #131: a single run of
 * {@link WaveformBuildThread} must fill both the track's {@link WaveformPeaks} and its
 * {@link SpectrumTimeline}, from the same PCM chunks, with no second decode of the file
 * (design doc §3.2).
 * <p>
 * The threads are driven by calling {@link #run()} directly - the same synchronous pattern
 * {@link ca.corbett.musicplayer.audio.SpectrumTimelineBuilderTest} uses - so no scheduling or
 * timing assumptions creep into these tests.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class WaveformBuildThreadTest {

    private static final int BAND_COUNT = SpectrumAnalyzer.DEFAULT_BAND_COUNT;
    private static final float SAMPLE_RATE = 44100f;
    private static final int FRAMES_PER_BUCKET = 512;
    private static final int FRAMES_PER_WINDOW = SpectrumAnalyzer.DEFAULT_FFT_SIZE / 2;

    @Test
    void run_withTimelineRequested_shouldPopulateBothPeaksAndSpectrum() throws IOException {
        // GIVEN a two-second 440 Hz sine track, its peaks, and an empty timeline:
        File sourceFile = createSineWavFile(440f, 2.0);
        WaveformPeaks peaks = new WaveformPeaks(1, SAMPLE_RATE, FRAMES_PER_BUCKET);
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);

        // WHEN we run the decode pass:
        new WaveformBuildThread(sourceFile, peaks, timeline, null, null).run();

        // THEN the waveform side should be complete, exactly as it was before Issue #131:
        assertTrue(peaks.getBucketCount() > 0, "The decode pass should have produced peak buckets");
        assertTrue(peaks.isComplete(), "A full walk of the file should mark the peaks complete");

        // AND the spectrum side should be complete too, from the same pass:
        assertTrue(timeline.getWindowCount() > 0, "The same pass should have produced spectrum windows");
        assertTrue(timeline.isComplete(), "A full walk of the file should mark the timeline complete");

        // AND the spectrum should actually contain the tone's energy, peaking in the band that
        // contains 440 Hz (same tolerance the standalone builder's tests use):
        float[] bands = new float[BAND_COUNT];
        timeline.getSpectrum(bands, 1000);
        assertTrue(timeline.getLevel(1000) > 0f, "A sine tone should produce a non-zero RMS level");
        int peakBand = 0;
        for (int band = 1; band < bands.length; band++) {
            if (bands[band] > bands[peakBand]) {
                peakBand = band;
            }
        }
        assertEquals(expectedBandForFrequency(440f), peakBand, 1,
                     "A 440 Hz tone should peak near its own band");
    }

    @Test
    void run_withoutTimeline_shouldStillBuildPeaksOnly() throws IOException {
        // GIVEN a track with no spectrum timeline requested (the pre-5.0 configuration):
        File sourceFile = createSineWavFile(440f, 1.0);
        WaveformPeaks peaks = new WaveformPeaks(1, SAMPLE_RATE, FRAMES_PER_BUCKET);

        // WHEN we run the decode pass with a null timeline:
        new WaveformBuildThread(sourceFile, peaks, null, null, null).run();

        // THEN the waveform side should be unaffected - the spectrum work is strictly additive:
        assertTrue(peaks.getBucketCount() > 0);
        assertTrue(peaks.isComplete());
    }

    @Test
    void run_withImmediateCancellation_shouldLeaveBothOutputsIncomplete() throws IOException {
        // GIVEN a decode pass whose keepGoing supplier refuses from the start (what a track change
        // or a stop does to an in-flight build):
        File sourceFile = createSineWavFile(440f, 1.0);
        WaveformPeaks peaks = new WaveformPeaks(1, SAMPLE_RATE, FRAMES_PER_BUCKET);
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        AtomicBoolean keepGoing = new AtomicBoolean(false);

        // WHEN we run it:
        new WaveformBuildThread(sourceFile, peaks, timeline, keepGoing::get, null).run();

        // THEN neither output should claim completeness - partial data must never be presented
        // as a finished analysis (design doc §3.8):
        assertFalse(peaks.isComplete());
        assertFalse(timeline.isComplete());
        assertEquals(0, peaks.getBucketCount());
        assertEquals(0, timeline.getWindowCount());
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Writes a 16-bit signed little-endian mono sine tone to a temporary WAV file.
     * {@link WaveformBuildThread} takes a {@link File} (it opens the playback stream itself),
     * so unlike the stream-based builder tests we need real bytes on disk.
     */
    private static File createSineWavFile(float frequencyHz, double seconds) throws IOException {
        int frameCount = (int) (SAMPLE_RATE * seconds);
        byte[] pcm = new byte[frameCount * 2];
        int index = 0;
        for (int frame = 0; frame < frameCount; frame++) {
            double sample = Math.sin(2 * Math.PI * frequencyHz * frame / SAMPLE_RATE);
            short value = (short) Math.round(sample * Short.MAX_VALUE);
            pcm[index++] = (byte) (value & 0xff);        // little-endian: low byte first
            pcm[index++] = (byte) ((value >> 8) & 0xff); // then high byte
        }

        AudioFormat format = new AudioFormat(SAMPLE_RATE, 16, 1, true, false);
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(pcm), format, frameCount);
        File file = File.createTempFile("musicplayer-waveform-build-test", ".wav");
        file.deleteOnExit();
        try {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, file);
        }
        finally {
            stream.close();
        }
        return file;
    }

    /**
     * Returns the band index that should contain the given frequency, derived from the documented
     * log-spaced mapping rather than from the implementation (mirrors the helper in
     * SpectrumTimelineBuilderTest).
     */
    private static int expectedBandForFrequency(float frequencyHz) {
        double binWidth = (double) SAMPLE_RATE / SpectrumAnalyzer.DEFAULT_FFT_SIZE;
        double minFreq = Math.max(binWidth, 20.0);
        double maxFreq = SAMPLE_RATE / 2.0;
        double ratio = maxFreq / minFreq;
        int band = (int) Math.floor(BAND_COUNT * Math.log(frequencyHz / minFreq) / Math.log(ratio));
        return Math.max(0, Math.min(BAND_COUNT - 1, band));
    }
}