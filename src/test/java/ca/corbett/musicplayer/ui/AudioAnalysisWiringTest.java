package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.AudioData;
import ca.corbett.musicplayer.audio.SpectrumAnalyzer;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the live {@link AudioAnalysis} wiring added by Issue #131, end to end at the unit level:
 * a synthetic track is decoded by the real decode pass, wrapped the same way {@link AudioPanel}
 * wraps it, published through a {@link VisualizerContext}, and then read the way a visualizer
 * would - including the pause/stop transitions and the track-change stale-data rejection.
 * <p>
 * This is deliberately built from the production classes rather than mocks: the acceptance
 * criterion it defends is that {@code context.getAudio()} returns real, position-synced data
 * during (synthetic) playback, and that no data leaks across a track change. The staleness
 * guarantee rides on the existing requestId/generation mechanism in {@link AudioPanel} plus the
 * per-track analysis objects published here - a frame from a previous track can only ever see the
 * previous track's neutralized analysis, never the new track's data bleeding backwards.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class AudioAnalysisWiringTest {

    private static final float SAMPLE_RATE = 44100f;
    private static final int BAND_COUNT = SpectrumAnalyzer.DEFAULT_BAND_COUNT;

    @Test
    void contextAudio_withDecodedTrackAndPlayingState_shouldReportAvailableSynchronizedBands() throws IOException {
        // GIVEN a track that has been fully decoded by a single decode pass (peaks + spectrum):
        File sourceFile = createSineWavFile(440f, 2.0);
        AudioData audioData = new AudioData(sourceFile);
        new WaveformBuildThread(sourceFile,
                                audioData.getWaveformPeaks(),
                                audioData.getSpectrumTimeline(),
                                null,
                                null).run();

        // WHEN we publish the visualizer-facing views the way AudioPanel does on play - a fresh
        // analysis per track, seeded with the start position, then moved into PLAYING:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(audioData.getSpectrumTimeline());
        WaveformPeaksAccess waveform = new WaveformPeaksAccess(audioData.getWaveformPeaks());
        analysis.updatePosition(500);
        analysis.setPlaybackState(PlaybackState.PLAYING);
        VisualizerContext context = newContext(analysis, waveform);

        // THEN the context's audio should report real availability:
        assertTrue(context.getAudio().isAvailable(),
                   "A decoded track in PLAYING state should offer real analysis data");
        assertEquals(BAND_COUNT, context.getAudio().getBandCount());

        // AND the spectrum should be normalized, populated, and position-synced:
        float[] bands = new float[BAND_COUNT];
        context.getAudio().getSpectrum(bands);
        for (float value : bands) {
            assertTrue(value >= 0f && value <= 1f, "Band energies must stay normalized to 0..1");
        }
        assertTrue(context.getAudio().getLevel() > 0f, "A sine tone should produce a non-zero level");
        long position = context.getAudio().getPositionMillis();
        assertTrue(position >= 500 && position <= 600,
                   "Position should start at the seeded offset and interpolate from there, but was: " + position);
        assertEquals(PlaybackState.PLAYING, context.getAudio().getPlaybackState());

        // AND the waveform view should expose the peaks from the same decode pass:
        assertTrue(context.getWaveform().getBucketCount() > 0);
        assertTrue(context.getWaveform().isComplete());
    }

    @Test
    void contextAudio_withPausedState_shouldFreezePositionAtCommittedValue() throws IOException {
        // GIVEN a playing, decoded track:
        SpectrumAudioAnalysis analysis = newPlayingAnalysis();
        VisualizerContext context = newContext(analysis, new WaveformPeaksAccess(null));

        // WHEN playback pauses (AudioPanel.pause() does exactly this):
        analysis.setPlaybackState(PlaybackState.PAUSED);
        long committedPosition = analysis.getPositionMillis();

        // THEN repeated reads should report the same frozen position - a visualizer keeps
        // rendering the spectrum as it was when playback stopped, rather than drifting:
        assertEquals(committedPosition, analysis.getPositionMillis());
        assertEquals(PlaybackState.PAUSED, analysis.getPlaybackState());
    }

    @Test
    void contextAudio_withStoppedState_shouldReportNeutralValues() throws IOException {
        // GIVEN a playing, decoded track:
        SpectrumAudioAnalysis analysis = newPlayingAnalysis();
        VisualizerContext context = newContext(analysis, new WaveformPeaksAccess(null));
        assertTrue(context.getAudio().isAvailable());

        // WHEN playback stops (AudioPanel.stop() does exactly this):
        analysis.setPlaybackState(PlaybackState.STOPPED);

        // THEN every read should fall back to the defined neutral semantics - zeros, zero
        // position, unavailable - and never a stale frame from before the stop:
        assertFalse(context.getAudio().isAvailable());
        assertEquals(0L, context.getAudio().getPositionMillis());
        assertEquals(PlaybackState.STOPPED, context.getAudio().getPlaybackState());
        float[] bands = new float[BAND_COUNT];
        // Prime with garbage so we can prove getSpectrum zeroes it rather than leaving it:
        Arrays.fill(bands, 1f);
        context.getAudio().getSpectrum(bands);
        for (float value : bands) {
            assertEquals(0f, value, "Stopped playback must publish a defined silent frame");
        }
        // The band count stays stable even while unavailable, so visualizers can size their
        // scratch array once (AudioAnalysis contract):
        assertEquals(BAND_COUNT, context.getAudio().getBandCount());
    }

    @Test
    void contextAudio_acrossTrackChange_shouldRejectStaleDataFromPreviousTrack() throws IOException {
        // GIVEN two decoded tracks, each with its own analysis, published the way AudioPanel
        // publishes them on a track change:
        AudioData firstTrack = decodeTrack(440f);
        SpectrumAudioAnalysis firstAnalysis = new SpectrumAudioAnalysis(firstTrack.getSpectrumTimeline());
        firstAnalysis.updatePosition(500);
        firstAnalysis.setPlaybackState(PlaybackState.PLAYING);
        assertTrue(firstAnalysis.isAvailable());

        AudioData secondTrack = decodeTrack(880f);
        SpectrumAudioAnalysis secondAnalysis = new SpectrumAudioAnalysis(secondTrack.getSpectrumTimeline());
        secondAnalysis.updatePosition(100);
        secondAnalysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN the first track is stopped and replaced - what AudioPanel.stop() plus
        // setAudioDataInternal() do together on a track change:
        firstAnalysis.setPlaybackState(PlaybackState.STOPPED);

        // THEN reads against the first track's analysis must stay neutral, so a render frame
        // that still holds the old analysis can never display the new track's data, or even
        // the old track's own stale spectrum:
        assertFalse(firstAnalysis.isAvailable());
        float[] staleBands = new float[BAND_COUNT];
        firstAnalysis.getSpectrum(staleBands);
        for (float value : staleBands) {
            assertEquals(0f, value, "Stale analysis must not leak data after a track change");
        }
        assertEquals(0L, firstAnalysis.getPositionMillis());

        // AND the new track's analysis should be fully functional in its own right:
        assertTrue(secondAnalysis.isAvailable());
        assertTrue(secondAnalysis.getLevel() > 0f);
        float[] newBands = new float[BAND_COUNT];
        secondAnalysis.getSpectrum(newBands);
        assertTrue(secondAnalysis.getPositionMillis() >= 100);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    @Test
    void visualizerContext_builtFromOneSnapshot_shouldCarryThatSnapshotsViewsAndGeneration() throws IOException {
        // GIVEN a decoded track published as a single visualizer snapshot, exactly as
        //      AudioPanel.setAudioDataInternal() publishes it:
        AudioData track = decodeTrack(440f);
        VisualizerData snapshot = new VisualizerData(
            new SpectrumAudioAnalysis(track.getSpectrumTimeline()),
            new WaveformPeaksAccess(track.getWaveformPeaks()));

        // WHEN a frame context is built from that one snapshot, as VisualizationThread does,
        // THEN the context must carry that snapshot's own audio view, waveform view and
        //      generation - the three travel together, so a frame cannot mix two tracks:
        VisualizerContext context = newContext(snapshot);
        assertSame(snapshot.getAudio(), context.getAudio(),
                   "The context's audio view must be the snapshot's audio view");
        assertSame(snapshot.getWaveform(), context.getWaveform(),
                   "The context's waveform view must be the snapshot's waveform view");
        assertEquals(snapshot.getGeneration(), context.getGeneration(),
                     "The context's generation must identify the snapshot it came from");
    }

    @Test
    void visualizerData_publishedPerTrack_shouldCarryStrictlyIncreasingGenerations() throws IOException {
        // GIVEN two tracks published one after the other, plus the neutral snapshot AudioPanel
        //      publishes when the panel is cleared:
        AudioData firstTrack = decodeTrack(440f);
        VisualizerData first = new VisualizerData(new SpectrumAudioAnalysis(firstTrack.getSpectrumTimeline()),
                                                  new WaveformPeaksAccess(firstTrack.getWaveformPeaks()));
        AudioData secondTrack = decodeTrack(880f);
        VisualizerData second = new VisualizerData(new SpectrumAudioAnalysis(secondTrack.getSpectrumTimeline()),
                                                   new WaveformPeaksAccess(secondTrack.getWaveformPeaks()));
        VisualizerData cleared = VisualizerData.neutral();

        // THEN every later publication must report a larger generation than the one before it -
        //      including the clear, which is a track change from a visualizer's point of view:
        assertTrue(second.getGeneration() > first.getGeneration(),
                   "A newer track must carry a larger generation so visualizers can reset");
        assertTrue(cleared.getGeneration() > second.getGeneration(),
                   "Clearing the panel must also bump the generation");
    }

    /**
     * Builds a context around the given views, using headless-safe graphics (a plain
     * BufferedImage's Graphics2D). The graphicsConfiguration is null here on purpose - it is the
     * one field allowed to be absent - and the timing values are fixed so assertions about them
     * would be deterministic if any test ever needs them.
     */
    private static VisualizerContext newContext(AudioAnalysis audio, WaveformAccess waveform) {
        Graphics2D graphics = new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB).createGraphics();
        VisualizationTrackInfo trackInfo = new VisualizationTrackInfo.Builder().title("Wiring Test Track").build();
        return newContext(new VisualizerData(audio, waveform), graphics, trackInfo);
    }

    /**
     * Builds a context the way the render loop does: by pulling audio, waveform and generation out
     * of one {@link VisualizerData} snapshot, rather than from three separate sources.
     */
    private static VisualizerContext newContext(VisualizerData data) {
        Graphics2D graphics = new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB).createGraphics();
        VisualizationTrackInfo trackInfo = new VisualizationTrackInfo.Builder().title("Wiring Test Track").build();
        return newContext(data, graphics, trackInfo);
    }

    private static VisualizerContext newContext(VisualizerData data,
                                                Graphics2D graphics,
                                                VisualizationTrackInfo trackInfo) {
        return new VisualizerContext(graphics, trackInfo,
                                     data.getAudio(), data.getWaveform(), data.getGeneration(),
                                     null, System.nanoTime(), 0.025, 0L, 320, 240);
    }

    /**
     * Decodes a sine track with the real decode pass and returns the fully populated
     * {@link AudioData}, ready to be wrapped in an analysis.
     */
    private static AudioData decodeTrack(float frequencyHz) throws IOException {
        File sourceFile = createSineWavFile(frequencyHz, 1.0);
        AudioData audioData = new AudioData(sourceFile);
        new WaveformBuildThread(sourceFile,
                                audioData.getWaveformPeaks(),
                                audioData.getSpectrumTimeline(),
                                null,
                                null).run();
        return audioData;
    }

    /**
     * Returns an analysis over a decoded track, already seeded at 1000 ms and PLAYING - the state
     * AudioPanel produces immediately after internalPlay().
     */
    private static SpectrumAudioAnalysis newPlayingAnalysis() throws IOException {
        AudioData audioData = decodeTrack(440f);
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(audioData.getSpectrumTimeline());
        analysis.updatePosition(1000);
        analysis.setPlaybackState(PlaybackState.PLAYING);
        return analysis;
    }

    /** Writes a 16-bit signed little-endian mono sine tone to a temporary WAV file. */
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
        File file = File.createTempFile("musicplayer-audio-wiring-test", ".wav");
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