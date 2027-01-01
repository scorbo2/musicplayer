package ca.corbett.musicplayer.audio;

import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link SpectrumTimelineBuilder} end to end: synthetic PCM in, populated timeline out.
 * <p>
 * Everything here is built from {@link ByteArrayInputStream} plus an {@link AudioFormat}, so the
 * whole decode-and-analyze path is exercised with no audio files, no playback, and no EDT. That is
 * the point of keeping this layer pure computation - it can be verified before anything consumes
 * it.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class SpectrumTimelineBuilderTest {

    private static final int BAND_COUNT = 32;
    private static final int FRAMES_PER_WINDOW = 512; // matches the analyzer's default hop

    @Test
    void run_withMonoSineStream_shouldPopulateTimelineAndMarkComplete() {
        // GIVEN a one-second mono sine stream and a matching timeline:
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        AudioInputStream stream = createSineStream(sampleRate, 1, 44100, 1000f);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN the timeline should be populated and marked complete:
        assertTrue(timeline.getWindowCount() > 0, "The builder should have produced windows");
        assertTrue(timeline.isComplete(), "A full walk of the stream should mark the timeline complete");
    }

    @Test
    void run_withMonoSineStream_shouldConcentrateEnergyAtTheToneFrequency() {
        // GIVEN a 1000 Hz mono tone:
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        AudioInputStream stream = createSineStream(sampleRate, 1, 44100, 1000f);

        // WHEN we analyze it:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN the stored spectrum should peak in the band containing 1000 Hz. This is the
        // end-to-end proof that decode -> downmix -> window -> FFT -> band aggregation agrees
        // with the analyzer's own unit tests.
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 500); // mid-track
        int peakBand = 0;
        for (int band = 1; band < dest.length; band++) {
            if (dest[band] > dest[peakBand]) {
                peakBand = band;
            }
        }
        assertEquals(expectedBandForFrequency(1000f, sampleRate), peakBand, 1,
                     "A 1000 Hz tone should peak near its own band");
    }

    @Test
    void run_withStereoStream_shouldProduceSameBandsAsEquivalentMono() {
        // GIVEN the same tone as mono and as stereo with identical channels:
        float sampleRate = 44100f;
        SpectrumTimeline monoTimeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        SpectrumTimeline stereoTimeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);

        new SpectrumTimelineBuilder(createSineStream(sampleRate, 1, 22050, 1000f), monoTimeline, null).run();
        new SpectrumTimelineBuilder(createSineStream(sampleRate, 2, 22050, 1000f), stereoTimeline, null).run();

        // WHEN we compare a window from each:
        float[] monoBands = new float[BAND_COUNT];
        float[] stereoBands = new float[BAND_COUNT];
        monoTimeline.getSpectrum(monoBands, 250);
        stereoTimeline.getSpectrum(stereoBands, 250);

        // THEN downmixing identical stereo channels should reproduce the mono result:
        assertEquals(monoTimeline.getWindowCount(), stereoTimeline.getWindowCount());
        for (int band = 0; band < BAND_COUNT; band++) {
            assertEquals(monoBands[band], stereoBands[band], 0.02f,
                         "Band " + band + " should match between mono and identical stereo");
        }
    }

    @Test
    void run_withDifferentSampleRates_shouldPopulateTimelineEachTime() {
        // GIVEN streams at several sample rates:
        float[] rates = {22050f, 44100f, 48000f};

        for (float rate : rates) {
            SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, rate, FRAMES_PER_WINDOW);
            AudioInputStream stream = createSineStream(rate, 1, (int) rate, rate / 8f);

            // WHEN we analyze each:
            new SpectrumTimelineBuilder(stream, timeline, null).run();

            // THEN each should produce a complete, populated timeline:
            assertTrue(timeline.getWindowCount() > 0, "Rate " + rate + " should produce windows");
            assertTrue(timeline.isComplete(), "Rate " + rate + " should complete");
        }
    }

    @Test
    void run_withCancelledKeepGoing_shouldStopEarlyAndLeaveTimelineIncomplete() {
        // GIVEN a long stream and a keepGoing supplier that gives up after two chunks:
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        AudioInputStream stream = createSineStream(sampleRate, 1, (int) (sampleRate * 10), 1000f); // 10 seconds
        AtomicInteger calls = new AtomicInteger();

        // WHEN we run the builder with cancellation:
        new SpectrumTimelineBuilder(stream, timeline, () -> calls.getAndIncrement() < 2).run();

        // THEN it should have stopped well before the end:
        assertFalse(timeline.isComplete(), "A cancelled build must not be marked complete");
        assertTrue(timeline.getWindowCount() > 0, "It should have done some work first");

        // AND a full, uncancelled build of the same stream should produce many more windows:
        SpectrumTimeline fullTimeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        new SpectrumTimelineBuilder(createSineStream(sampleRate, 1, (int) (sampleRate * 10), 1000f),
                                    fullTimeline, null).run();
        assertTrue(timeline.getWindowCount() < fullTimeline.getWindowCount(),
                   "Cancellation should truncate the analysis");
    }

    @Test
    void run_withKeepGoingAlwaysFalse_shouldProduceNothing() {
        // GIVEN a supplier that refuses immediately:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioInputStream stream = createSineStream(44100f, 1, 44100, 1000f);

        // WHEN we run:
        new SpectrumTimelineBuilder(stream, timeline, () -> false).run();

        // THEN nothing should be analyzed and the timeline should not claim completion:
        assertEquals(0, timeline.getWindowCount());
        assertFalse(timeline.isComplete());
    }

    @Test
    void run_withInterruptedThread_shouldStopEarly() throws InterruptedException {
        // GIVEN a long stream and a builder that is interrupted before it starts:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioInputStream stream = createSineStream(44100f, 1, 44100 * 10, 1000f);
        SpectrumTimelineBuilder builder = new SpectrumTimelineBuilder(stream, timeline, null);
        builder.interrupt();

        // WHEN we run it:
        builder.run();

        // THEN it should have bailed out rather than analyzing the whole stream:
        assertFalse(timeline.isComplete());
    }

    @Test
    void run_withPartialTrailingFrame_shouldNotBreakAnalysis() {
        // GIVEN a stream whose byte length is not a whole number of frames:
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        SpectrumTimeline cleanTimeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);

        // One second of mono 16-bit audio, plus one stray byte:
        byte[] pcm = generateSinePcm(sampleRate, 1, 44100, 1000f);
        byte[] withStrayByte = new byte[pcm.length + 1];
        System.arraycopy(pcm, 0, withStrayByte, 0, pcm.length);
        withStrayByte[withStrayByte.length - 1] = 0x7F;

        // NOTE: AudioInputStream delivers reads aligned to whole frames - it buffers any
        // sub-frame remainder internally and only hands back complete frames, signalling the end
        // of the data with 0 or -1. The stray byte therefore never reaches the analyzer, which is
        // exactly the behavior to prove: it must not corrupt the analysis or the completion state.
        // The analyzer's own handling of partial frames is covered by SpectrumAnalyzerTest.
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(withStrayByte),
                                                       format,
                                                       (withStrayByte.length + 1) / 2);

        // WHEN we analyze it, alongside a clean stream of the same audio:
        new SpectrumTimelineBuilder(stream, timeline, null).run();
        new SpectrumTimelineBuilder(createSineStream(sampleRate, 1, 44100, 1000f), cleanTimeline, null).run();

        // THEN the stray byte should have been discarded rather than decoded as garbage, and the
        // rest of the track should still be analyzed identically:
        assertTrue(timeline.getWindowCount() > 0);
        assertTrue(timeline.isComplete());
        assertEquals(cleanTimeline.getWindowCount(), timeline.getWindowCount(),
                     "The stray byte should not shift the analyzed frame count");

        // AND the stored windows should be indistinguishable from the clean run:
        float[] withStray = new float[BAND_COUNT];
        float[] clean = new float[BAND_COUNT];
        timeline.getSpectrum(withStray, 500);
        cleanTimeline.getSpectrum(clean, 500);
        for (int band = 0; band < BAND_COUNT; band++) {
            assertEquals(clean[band], withStray[band], 1e-6f,
                         "Band " + band + " should match the clean-stream result");
        }
    }

    @Test
    void run_withFrameSizeLargerThanChunkBudget_shouldSkipAnalysisAndLeaveTimelineIncomplete() {
        // GIVEN a stream whose declared frame size exceeds the builder's per-chunk byte budget
        // (what a corrupt or hostile header can produce):
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW);
        // 16-bit with enough channels that one frame is larger than the 256 KB chunk budget:
        AudioFormat hugeFrameFormat = new AudioFormat(sampleRate, 16, 200_000, true, false);
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(new byte[0]),
                                                       hugeFrameFormat,
                                                       0);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN it should decline up front rather than allocating a chunk sized from the bogus
        // header, and leave the timeline honestly incomplete:
        assertEquals(0, timeline.getWindowCount());
        assertFalse(timeline.isComplete());
    }

    @Test
    void run_withStreamThatThrows_shouldLogAndLeaveTimelineIncomplete() {
        // GIVEN a stream that fails partway through:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioInputStream stream = new AudioInputStream(new ThrowingInputStream(),
                                                       new AudioFormat(44100f, 16, 1, true, false),
                                                       44100);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN the failure should be contained (not thrown at the caller) and the timeline should
        // not pretend the data is complete:
        assertFalse(timeline.isComplete(), "A failed decode must not be marked complete");
    }

    @Test
    void run_withStreamThatHasNoUsableSampleRate_shouldSkipAnalysisAndLeaveTimelineIncomplete() {
        // GIVEN a stream whose format reports no usable sample rate (what a corrupt header yields):
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioFormat brokenFormat = new AudioFormat(-1f, 16, 1, true, false);
        byte[] pcm = generateSinePcm(44100f, 1, 4410, 1000f);
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(pcm), brokenFormat, 4410);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN it should decline gracefully rather than throwing or analyzing nonsense:
        assertEquals(0, timeline.getWindowCount());
        assertFalse(timeline.isComplete());
    }

    @Test
    void run_withAbsurdChannelCount_shouldTruncateRatherThanAllocateWithoutBound() {
        // GIVEN a stream whose header claims far more channels than any real format uses:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioFormat inflatedFormat = new AudioFormat(44100f, 16, 500, true, false);
        byte[] pcm = new byte[44100 * inflatedFormat.getFrameSize()]; // silence, but well-formed
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(pcm), inflatedFormat, 44100);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN it should have analyzed the audio with the channel count clamped, rather than
        // sizing every buffer from the bogus header (design doc §6 - bounded buffers):
        assertTrue(timeline.getWindowCount() > 0);
        assertTrue(timeline.isComplete());
    }

    @Test
    void run_shouldCloseTheStreamEvenOnSuccess() {
        // GIVEN a stream we can observe for closure:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        ClosingTrackerInputStream tracker = new ClosingTrackerInputStream(generateSinePcm(44100f, 1, 4410, 1000f));
        AudioInputStream stream = new AudioInputStream(tracker,
                                                       new AudioFormat(44100f, 16, 1, true, false),
                                                       4410);

        // WHEN we run the builder:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN the stream should have been closed, so a track change cannot leave a decode worker
        // holding a reference to an old track's stream (design doc §6):
        assertTrue(tracker.wasClosed(), "The builder owns the stream and must close it");
    }

    @Test
    void run_withNullStreamOrNullTimeline_shouldDoNothing() {
        // GIVEN missing collaborators:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);

        // WHEN and THEN the builder should decline quietly rather than throwing on the worker:
        new SpectrumTimelineBuilder(null, timeline, null).run();
        new SpectrumTimelineBuilder(createSineStream(44100f, 1, 1000, 1000f), null, null).run();

        assertEquals(0, timeline.getWindowCount());
        assertFalse(timeline.isComplete());
    }

    @Test
    void run_withEmptyStream_shouldCompleteWithoutWindows() {
        // GIVEN a stream with no audio in it:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, false);
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(new byte[0]), format, 0);

        // WHEN we analyze it:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN there is nothing to show, but the pass did finish:
        assertEquals(0, timeline.getWindowCount());
        assertTrue(timeline.isComplete());
    }

    @Test
    void run_shouldRespectTimelineWindowCeiling() {
        // GIVEN a timeline with a small ceiling and a stream long enough to exceed it:
        float sampleRate = 44100f;
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, sampleRate, FRAMES_PER_WINDOW, 10);
        AudioInputStream stream = createSineStream(sampleRate, 1, (int) (sampleRate * 5), 1000f);

        // WHEN we analyze it:
        new SpectrumTimelineBuilder(stream, timeline, null).run();

        // THEN the ceiling should hold, and the read loop should have stopped rather than
        // decoding audio nobody will ever read:
        assertEquals(10, timeline.getWindowCount());
        assertTrue(timeline.isComplete(), "Hitting the ceiling is a terminal state for the reader");
    }

    @Test
    void run_whenStartedAsAThread_shouldComplete() throws InterruptedException {
        // GIVEN a builder started on its own thread (the way the app will eventually use it):
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, 44100f, FRAMES_PER_WINDOW);
        SpectrumTimelineBuilder builder =
            new SpectrumTimelineBuilder(createSineStream(44100f, 1, 44100, 1000f), timeline, null);

        // WHEN we start and join it:
        builder.start();
        builder.join(30_000);

        // THEN it should have finished and produced data:
        assertFalse(builder.isAlive());
        assertTrue(timeline.isComplete());
        assertTrue(timeline.getWindowCount() > 0);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Builds a 16-bit signed little-endian PCM stream containing a sine tone.
     */
    private static AudioInputStream createSineStream(float sampleRate, int channels, int frameCount,
                                                     float frequencyHz) {
        byte[] pcm = generateSinePcm(sampleRate, channels, frameCount, frequencyHz);
        AudioFormat format = new AudioFormat(sampleRate, 16, channels, true, false);
        return new AudioInputStream(new ByteArrayInputStream(pcm), format, frameCount);
    }

    /**
     * Generates interleaved 16-bit signed little-endian PCM for a sine tone. With multiple
     * channels, every channel carries the same tone.
     */
    private static byte[] generateSinePcm(float sampleRate, int channels, int frameCount, float frequencyHz) {
        byte[] pcm = new byte[frameCount * channels * 2];
        int index = 0;
        for (int frame = 0; frame < frameCount; frame++) {
            double sample = Math.sin(2 * Math.PI * frequencyHz * frame / sampleRate);
            short value = (short) Math.round(sample * Short.MAX_VALUE);
            for (int channel = 0; channel < channels; channel++) {
                pcm[index++] = (byte) (value & 0xff);        // little-endian: low byte first
                pcm[index++] = (byte) ((value >> 8) & 0xff); // then high byte
            }
        }
        return pcm;
    }

    /**
     * Returns the band index that should contain the given frequency, derived from the documented
     * log-spaced mapping rather than from the implementation.
     */
    private static int expectedBandForFrequency(float frequencyHz, float sampleRate) {
        double binWidth = (double) sampleRate / SpectrumAnalyzer.DEFAULT_FFT_SIZE;
        double minFreq = Math.max(binWidth, 20.0);
        double maxFreq = sampleRate / 2.0;
        double ratio = maxFreq / minFreq;
        int band = (int) Math.floor(BAND_COUNT * Math.log(frequencyHz / minFreq) / Math.log(ratio));
        return Math.max(0, Math.min(BAND_COUNT - 1, band));
    }

    /** An input stream that fails after a little data, to exercise the decode error path. */
    private static class ThrowingInputStream extends InputStream {

        private final AtomicBoolean failed = new AtomicBoolean();

        @Override
        public int read() throws IOException {
            throw new IOException("Simulated decoder failure");
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (failed.compareAndSet(false, true)) {
                return 64; // hand back a little data first, so the failure happens mid-stream
            }
            throw new IOException("Simulated decoder failure");
        }
    }

    /** An input stream that records whether it was closed. */
    private static class ClosingTrackerInputStream extends InputStream {

        private final byte[] data;
        private int position;
        private volatile boolean closed;

        ClosingTrackerInputStream(byte[] data) {
            this.data = data;
            this.position = 0;
            this.closed = false;
        }

        @Override
        public int read() {
            if (position >= data.length) {
                return -1;
            }
            return data[position++] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (position >= data.length) {
                return -1;
            }
            int available = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, available);
            position += available;
            return available;
        }

        @Override
        public void close() {
            closed = true;
        }

        boolean wasClosed() {
            return closed;
        }
    }
}