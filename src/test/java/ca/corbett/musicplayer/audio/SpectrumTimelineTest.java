package ca.corbett.musicplayer.audio;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link SpectrumTimeline}: position-indexed reads, normalization, completion and
 * generation tracking, the bounded-memory ceiling, and concurrent append/read.
 * <p>
 * The tests use a deliberately convenient sample rate (44100 Hz with 441 frames per window) so
 * that one window is exactly 10 ms. That keeps the position arithmetic in these tests obvious:
 * window <i>n</i> covers [n*10, (n+1)*10) milliseconds.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class SpectrumTimelineTest {

    private static final int BAND_COUNT = 32;
    private static final float SAMPLE_RATE = 44100f;
    private static final int FRAMES_PER_WINDOW = 441; // exactly 10 ms per window
    private static final float TOLERANCE = 1e-3f;

    @Test
    void addWindow_withNormalizedBands_shouldReadBackAtSamePosition() {
        // GIVEN a timeline with one window whose bands are all 0.5:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.5f), 0.25f);

        // WHEN we read the spectrum back at a position inside that window:
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 5);

        // THEN every band should come back at (approximately) the value we put in. Quantization to
        // short introduces a rounding error of at most 1/32767, well inside the tolerance:
        for (float value : dest) {
            assertEquals(0.5f, value, TOLERANCE);
        }
    }

    @Test
    void getSpectrum_withMultipleWindows_shouldSelectWindowByPosition() {
        // GIVEN a timeline where each window has a distinct, identifiable band value:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        for (int window = 0; window < 5; window++) {
            timeline.addWindow(uniformBands(window / 10f), 0f);
        }

        // WHEN we read at positions that fall in different windows:
        float[] dest = new float[BAND_COUNT];

        timeline.getSpectrum(dest, 0);
        assertEquals(0.0f, dest[0], TOLERANCE, "Position 0 should land in window 0");

        timeline.getSpectrum(dest, 15);
        assertEquals(0.1f, dest[0], TOLERANCE, "Position 15 should land in window 1");

        timeline.getSpectrum(dest, 45);
        assertEquals(0.4f, dest[0], TOLERANCE, "Position 45 should land in window 4");
    }

    @Test
    void getSpectrum_withSeekBackwardsAndForwards_shouldReturnConsistentWindows() {
        // GIVEN a populated timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        for (int window = 0; window < 10; window++) {
            timeline.addWindow(uniformBands(window / 10f), 0f);
        }

        // WHEN we seek around randomly (the way a user scrubbing a scrubber would):
        float[] dest = new float[BAND_COUNT];
        long[] positions = {95, 0, 42, 88, 7, 55};
        int[] expectedWindows = {9, 0, 4, 8, 0, 5};

        for (int i = 0; i < positions.length; i++) {
            timeline.getSpectrum(dest, positions[i]);

            // THEN each read should return the window that position belongs to, with no state
            // carried over between reads:
            assertEquals(expectedWindows[i] / 10f, dest[0], TOLERANCE,
                         "Position " + positions[i] + " should resolve to window " + expectedWindows[i]);
        }
    }

    @Test
    void getLevel_withPopulatedTimeline_shouldReturnNormalizedValue() {
        // GIVEN a timeline with a known level:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0f), 0.75f);

        // WHEN and THEN the level should read back normalized:
        assertEquals(0.75f, timeline.getLevel(0), TOLERANCE);
    }

    @Test
    void getBassMidTreble_shouldPartitionTheSpectrumIntoThirds() {
        // GIVEN a timeline with 32 bands, where only the bass third is energized:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        float[] bands = new float[BAND_COUNT];
        for (int band = 0; band < 10; band++) { // 32/3 = 10 bands per group
            bands[band] = 1.0f;
        }
        timeline.addWindow(bands, 0f);

        // WHEN we read the three groups:
        // THEN bass should be full, and mid/treble should be empty:
        assertEquals(1.0f, timeline.getBass(0), TOLERANCE);
        assertEquals(0.0f, timeline.getMid(0), TOLERANCE);
        assertEquals(0.0f, timeline.getTreble(0), TOLERANCE);
    }

    @Test
    void getBassMidTreble_withTrebleOnly_shouldReportTreble() {
        // GIVEN a timeline with energy only in the top third. With 32 bands the groups are
        // 10/10/12 (integer division leaves the remainder in treble), so the top group starts
        // at band 20:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        float[] bands = new float[BAND_COUNT];
        for (int band = 2 * (BAND_COUNT / 3); band < BAND_COUNT; band++) {
            bands[band] = 1.0f;
        }
        timeline.addWindow(bands, 0f);

        // WHEN and THEN the treble group should report it and the others should not:
        assertEquals(0.0f, timeline.getBass(0), TOLERANCE);
        assertEquals(0.0f, timeline.getMid(0), TOLERANCE);
        assertEquals(1.0f, timeline.getTreble(0), TOLERANCE);
    }

    @Test
    void getBassMidTreble_withFullScaleSpectrum_shouldAllBeOne() {
        // GIVEN a timeline where every band is full scale:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(1.0f), 1.0f);

        // WHEN and THEN every group should read as 1.0, and nothing should exceed the range:
        assertEquals(1.0f, timeline.getBass(0), TOLERANCE);
        assertEquals(1.0f, timeline.getMid(0), TOLERANCE);
        assertEquals(1.0f, timeline.getTreble(0), TOLERANCE);
        assertEquals(1.0f, timeline.getLevel(0), TOLERANCE);
    }

    @Test
    void addWindow_withValuesOutOfRange_shouldClampToUnitRange() {
        // GIVEN a timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);

        // WHEN we add a window with out-of-range and NaN values:
        float[] bands = new float[BAND_COUNT];
        bands[0] = 5.0f;   // above range
        bands[1] = -3.0f;  // below range
        bands[2] = Float.NaN;
        timeline.addWindow(bands, 99.0f);

        // WHEN we read it back:
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 0);

        // THEN everything should be clamped into [0, 1] rather than wrapping or going negative:
        assertEquals(1.0f, dest[0], TOLERANCE);
        assertEquals(0.0f, dest[1], TOLERANCE);
        assertEquals(0.0f, dest[2], TOLERANCE, "NaN should quantize to zero, not poison the array");
        assertEquals(1.0f, timeline.getLevel(0), TOLERANCE);
    }

    @Test
    void isComplete_withNewTimeline_shouldBeFalseUntilSet() {
        // GIVEN a fresh timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);

        // THEN it should start incomplete:
        assertFalse(timeline.isComplete());

        // WHEN the decode pass finishes:
        timeline.setComplete(true);

        // THEN it should report complete:
        assertTrue(timeline.isComplete());

        // AND when it is reset for a new track:
        timeline.reset();

        // THEN completeness should go away again:
        assertFalse(timeline.isComplete(), "Reset should clear the completion flag");
    }

    @Test
    void getGeneration_withReset_shouldIncrementSoStaleReadsCanBeRejected() {
        // GIVEN a timeline at its initial generation:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        long originalGeneration = timeline.getGeneration();

        // WHEN the timeline is reset (new track, or a seek that restarts analysis):
        timeline.reset();
        long newGeneration = timeline.getGeneration();

        // THEN the generation should have changed, which is exactly what lets a render thread
        // notice that data captured before the reset is no longer valid:
        assertTrue(newGeneration != originalGeneration,
                   "Generation must change on reset so stale frames can be rejected");
    }

    @Test
    void getGeneration_withFreshTimelines_shouldStartAtZero() {
        // GIVEN two independent timelines:
        SpectrumTimeline first = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        SpectrumTimeline second = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);

        // WHEN and THEN each should start at a known generation:
        assertEquals(0L, first.getGeneration());
        assertEquals(0L, second.getGeneration());
    }

    @Test
    void getSpectrum_withEmptyTimeline_shouldFillZeros() {
        // GIVEN a timeline with no windows at all:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        float[] dest = new float[BAND_COUNT];
        dest[0] = 0.99f; // dirty it, to prove it gets cleared

        // WHEN we read:
        timeline.getSpectrum(dest, 1234);

        // THEN the caller's array should be zeroed rather than left holding stale values:
        for (float value : dest) {
            assertEquals(0.0f, value);
        }
        assertEquals(0.0f, timeline.getLevel(500));
        assertEquals(0.0f, timeline.getBass(500));
        assertEquals(0.0f, timeline.getMid(500));
        assertEquals(0.0f, timeline.getTreble(500));
    }

    @Test
    void getSpectrum_withPositionPastEnd_shouldClampToLastWindow() {
        // GIVEN a timeline covering 50 ms:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        for (int window = 0; window < 5; window++) {
            timeline.addWindow(uniformBands(window / 10f), 0f);
        }

        // WHEN we read at a position well past the end:
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 60_000);

        // THEN we should get the last window rather than an error or zeros:
        assertEquals(0.4f, dest[0], TOLERANCE);
    }

    @Test
    void getSpectrum_withNegativePosition_shouldClampToFirstWindow() {
        // GIVEN a populated timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.3f), 0f);

        // WHEN we read at a negative position:
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, -500);

        // THEN it should clamp to the first window:
        assertEquals(0.3f, dest[0], TOLERANCE);
    }

    @Test
    void getSpectrum_withShortDest_shouldFillOnlyWhatFits() {
        // GIVEN a dest array shorter than the band count:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.6f), 0f);
        float[] dest = new float[5];

        // WHEN and THEN reading should not throw, and should fill only the space available:
        assertDoesNotThrow(() -> timeline.getSpectrum(dest, 0));
        for (float value : dest) {
            assertEquals(0.6f, value, TOLERANCE);
        }
    }

    @Test
    void getSpectrum_withZeroLengthDest_shouldNotThrow() {
        // GIVEN an empty dest array:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.6f), 0f);

        // WHEN and THEN reading into it should be a harmless no-op:
        assertDoesNotThrow(() -> timeline.getSpectrum(new float[0], 0));
    }

    @Test
    void getSpectrum_withNullDest_shouldNotThrow() {
        // GIVEN a null dest (a visualizer bug, but one we should not crash the render loop over):
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.6f), 0f);

        // WHEN and THEN:
        assertDoesNotThrow(() -> timeline.getSpectrum(null, 0));
    }

    @Test
    void getSpectrum_withDestLongerThanBandCount_shouldZeroTheRemainder() {
        // GIVEN a dest array longer than the band count:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.5f), 0f);
        float[] dest = new float[BAND_COUNT + 10];

        // WHEN we read:
        timeline.getSpectrum(dest, 0);

        // THEN the band range should be filled and the extras zeroed:
        for (int i = 0; i < BAND_COUNT; i++) {
            assertEquals(0.5f, dest[i], TOLERANCE);
        }
        for (int i = BAND_COUNT; i < dest.length; i++) {
            assertEquals(0.0f, dest[i], "Extra slot " + i + " should be zero");
        }
    }

    @Test
    void addWindow_beyondMaxWindows_shouldRejectFurtherWindowsAndKeepDataValid() {
        // GIVEN a timeline with a hard ceiling of three windows:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW, 3);

        // WHEN we try to add five:
        boolean first = timeline.addWindow(uniformBands(0.1f), 0f);
        timeline.addWindow(uniformBands(0.2f), 0f);
        timeline.addWindow(uniformBands(0.3f), 0f);
        boolean fourth = timeline.addWindow(uniformBands(0.4f), 0f);
        boolean fifth = timeline.addWindow(uniformBands(0.5f), 0f);

        // THEN the first three should succeed and the rest should be rejected:
        assertTrue(first);
        assertFalse(fourth, "Append past the ceiling should be rejected");
        assertFalse(fifth, "Append past the ceiling should be rejected");

        // AND the stored data should still be readable and correct:
        assertEquals(3, timeline.getWindowCount());
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 25);
        assertEquals(0.3f, dest[0], TOLERANCE);
    }

    @Test
    void getWindowCount_withAppends_shouldTrackStoredWindows() {
        // GIVEN an empty timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        assertEquals(0, timeline.getWindowCount());

        // WHEN we add windows:
        timeline.addWindow(uniformBands(0f), 0f);
        timeline.addWindow(uniformBands(0f), 0f);

        // THEN the count should reflect them:
        assertEquals(2, timeline.getWindowCount());
    }

    @Test
    void getDurationMillis_withKnownWindows_shouldReportCoveredDuration() {
        // GIVEN five 10 ms windows:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        for (int i = 0; i < 5; i++) {
            timeline.addWindow(uniformBands(0f), 0f);
        }

        // WHEN and THEN the estimated duration should be 50 ms:
        assertEquals(50L, timeline.getDurationMillis());
    }

    @Test
    void addWindow_withNullBands_shouldTreatWindowAsSilence() {
        // GIVEN a timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);

        // WHEN we add a window with no bands at all (a decoder that fell over mid-frame):
        timeline.addWindow(null, 0f);

        // THEN it should be stored as silence rather than throwing:
        assertEquals(1, timeline.getWindowCount());
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 0);
        for (float value : dest) {
            assertEquals(0.0f, value);
        }
    }

    @Test
    void constructor_withInvalidArguments_shouldThrowIllegalArgumentException() {
        // WHEN and THEN out-of-range construction arguments should be rejected:
        assertThrows(IllegalArgumentException.class, () -> new SpectrumTimeline(0, SAMPLE_RATE, FRAMES_PER_WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumTimeline(-1, SAMPLE_RATE, FRAMES_PER_WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumTimeline(BAND_COUNT, 0f, FRAMES_PER_WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumTimeline(BAND_COUNT, -1f, FRAMES_PER_WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, 0));
        assertThrows(IllegalArgumentException.class,
                     () -> new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW, 0));
    }

    @Test
    void addWindowAndRead_concurrently_shouldNeverThrowOrLeaveValuesOutOfRange() throws InterruptedException {
        // GIVEN a timeline being appended to by one decode thread while render threads read it:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW, 100_000);
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch writerFinished = new CountDownLatch(1);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        Thread writer = new Thread(() -> {
            try {
                for (int window = 0; window < 20_000 && running.get(); window++) {
                    timeline.addWindow(uniformBands(window % 10 / 10f), (window % 10) / 10f);
                }
            }
            catch (Throwable t) {
                failures.add(t);
            }
            finally {
                running.set(false);
                writerFinished.countDown();
            }
        }, "test-spectrum-writer");

        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            Thread reader = new Thread(() -> {
                try {
                    float[] dest = new float[BAND_COUNT];
                    while (running.get()) {
                        // Read at a spread of positions, including past the end, which is exactly
                        // what a scrubbing visualizer would do against a partially built timeline:
                        long position = (long) (Math.random() * 300);
                        timeline.getSpectrum(dest, position);
                        timeline.getLevel(position);
                        timeline.getBass(position);
                        timeline.getMid(position);
                        timeline.getTreble(position);

                        for (float value : dest) {
                            if (value < 0f || value > 1f || Float.isNaN(value)) {
                                throw new IllegalStateException("Out-of-range band value: " + value);
                            }
                        }
                    }
                }
                catch (Throwable t) {
                    failures.add(t);
                }
            }, "test-spectrum-reader-" + r);
            readers.add(reader);
            reader.start();
        }

        // WHEN the writer runs to completion:
        writer.start();
        assertTrue(writerFinished.await(30, TimeUnit.SECONDS), "Writer thread did not finish");

        // THEN the readers should all have seen nothing but valid data:
        for (Thread reader : readers) {
            reader.join(10_000);
        }
        assertTrue(failures.isEmpty(),
                   "Concurrent append/read produced failures: " + failures);
    }

    @Test
    void reset_shouldClearWindowsAndAllowReuse() {
        // GIVEN a populated timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        timeline.addWindow(uniformBands(0.8f), 0.8f);
        timeline.setComplete(true);

        // WHEN it is reset for a new track:
        timeline.reset();

        // THEN it should be empty again and reusable:
        assertEquals(0, timeline.getWindowCount());
        float[] dest = new float[BAND_COUNT];
        timeline.getSpectrum(dest, 0);
        for (float value : dest) {
            assertEquals(0.0f, value);
        }

        // AND new data should append cleanly:
        assertTrue(timeline.addWindow(uniformBands(0.2f), 0.2f));
        timeline.getSpectrum(dest, 0);
        assertEquals(0.2f, dest[0], TOLERANCE);
    }

    @Test
    void getters_shouldReportConfiguration() {
        // GIVEN a timeline built with explicit settings:
        SpectrumTimeline timeline = new SpectrumTimeline(16, 48000f, 256, 999);

        // WHEN and THEN it should report them back:
        assertEquals(16, timeline.getBandCount());
        assertEquals(48000f, timeline.getSampleRate());
        assertEquals(256, timeline.getFramesPerWindow());
        assertEquals(999, timeline.getMaxWindows());
    }

    private static float[] uniformBands(float value) {
        float[] bands = new float[BAND_COUNT];
        for (int i = 0; i < bands.length; i++) {
            bands[i] = value;
        }
        return bands;
    }
}