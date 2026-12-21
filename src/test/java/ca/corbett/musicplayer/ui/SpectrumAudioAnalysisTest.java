package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.SpectrumAnalyzer;
import ca.corbett.musicplayer.audio.SpectrumTimeline;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the visualizer-facing {@link AudioAnalysis} contract: graceful degradation before data
 * exists, position interpolation between the coarse progress ticks, and defined behaviour on
 * pause and stop.
 * <p>
 * Time is injected rather than slept on. The implementation takes a {@link LongSupplier} clock
 * precisely so these tests can be deterministic and instant instead of depending on the scheduler
 * to line up with a 250 ms tick.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class SpectrumAudioAnalysisTest {

    private static final int BAND_COUNT = 32;
    private static final float SAMPLE_RATE = 44100f;
    private static final int FRAMES_PER_WINDOW = 441; // exactly 10 ms per window
    private static final long NANOS_PER_MILLI = 1_000_000L;

    @Test
    void isAvailable_withNoTimeline_shouldReturnFalseAndYieldNeutralZeros() {
        // GIVEN an analysis with no timeline at all (the state before a track is decoded):
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(null);

        // THEN it should report unavailability:
        assertFalse(analysis.isAvailable());

        // AND every read should return a neutral value rather than throwing or returning null:
        assertDoesNotThrow(() -> {
            float[] dest = new float[BAND_COUNT];
            analysis.getSpectrum(dest);
            for (float value : dest) {
                assertEquals(0.0f, value);
            }
            assertEquals(0.0f, analysis.getLevel());
            assertEquals(0.0f, analysis.getBass());
            assertEquals(0.0f, analysis.getMid());
            assertEquals(0.0f, analysis.getTreble());
            assertEquals(0L, analysis.getPositionMillis());
        });
    }

    @Test
    void isAvailable_withEmptyTimeline_shouldReturnFalse() {
        // GIVEN a timeline that exists but has no windows yet:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(timeline);

        // WHEN and THEN it should still report unavailability, because there is no real data:
        assertFalse(analysis.isAvailable());
        assertEquals(0.0f, analysis.getLevel());
    }

    @Test
    void isAvailable_withPopulatedTimelineAndPlaying_shouldReturnTrue() {
        // GIVEN a timeline with data and playback in the PLAYING state:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(100));
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // THEN real data is available:
        assertTrue(analysis.isAvailable());
        assertTrue(analysis.getLevel() > 0f);
    }

    @Test
    void isAvailable_whenStopped_shouldReturnFalseEvenWithDataExists() {
        // GIVEN a populated timeline whose playback has been stopped:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(100));
        analysis.setPlaybackState(PlaybackState.PLAYING);
        analysis.setPlaybackState(PlaybackState.STOPPED);

        // WHEN and THEN it should report unavailability, so a visualizer renders a defined silent
        // frame instead of implying audio is still flowing:
        assertFalse(analysis.isAvailable());
        assertEquals(0.0f, analysis.getLevel());
        assertEquals(0.0f, analysis.getBass());
    }

    @Test
    void getSpectrum_whenUnavailable_shouldZeroTheArrayRatherThanLeaveStaleValues() {
        // GIVEN an analysis that is not available, and a dest array holding stale data:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(null);
        float[] dest = new float[BAND_COUNT];
        for (int i = 0; i < dest.length; i++) {
            dest[i] = 0.9f;
        }

        // WHEN we read into it:
        analysis.getSpectrum(dest);

        // THEN everything should have been cleared to zero, never left holding the old values:
        for (float value : dest) {
            assertEquals(0.0f, value);
        }
    }

    @Test
    void getSpectrum_whenAvailable_shouldFillRealNormalizedValues() {
        // GIVEN an analysis over a timeline whose bands are all 0.5:
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        float[] bands = new float[BAND_COUNT];
        for (int i = 0; i < bands.length; i++) {
            bands[i] = 0.5f;
        }
        timeline.addWindow(bands, 0.5f);

        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(timeline);
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN we read:
        float[] dest = new float[BAND_COUNT];
        analysis.getSpectrum(dest);

        // THEN the bands should come through normalized:
        for (float value : dest) {
            assertEquals(0.5f, value, 1e-3f);
        }
    }

    @Test
    void getSpectrum_withNullDest_shouldNotThrow() {
        // GIVEN an analysis and a null dest (a caller bug, but not one that should take down the
        // render loop):
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(10));

        // WHEN and THEN:
        assertDoesNotThrow(() -> analysis.getSpectrum(null));
    }

    @Test
    void getPositionMillis_betweenTicks_shouldInterpolateUsingTheMonotonicClock() {
        // GIVEN an analysis with an injectable clock and playback playing:
        AtomicLong clock = new AtomicLong();
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(500), clock::get);
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN a progress tick reports 1000 ms:
        analysis.updatePosition(1000);

        // THEN before any time passes, the position is exactly the tick value:
        assertEquals(1000L, analysis.getPositionMillis());

        // AND when 100 ms of monotonic time passes without a new tick:
        clock.addAndGet(100 * NANOS_PER_MILLI);

        // THEN the position should have interpolated forward by that amount:
        assertEquals(1100L, analysis.getPositionMillis());

        // AND after a further 250 ms (the next tick interval):
        clock.addAndGet(250 * NANOS_PER_MILLI);

        // THEN it should keep advancing smoothly:
        assertEquals(1350L, analysis.getPositionMillis());
    }

    @Test
    void getPositionMillis_whenPaused_shouldFreezeAtTheCommittedPosition() {
        // GIVEN a playing analysis that has interpolated 100 ms past its last tick:
        AtomicLong clock = new AtomicLong();
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(500), clock::get);
        analysis.setPlaybackState(PlaybackState.PLAYING);
        analysis.updatePosition(1000);
        clock.addAndGet(100 * NANOS_PER_MILLI);

        // WHEN playback is paused:
        analysis.setPlaybackState(PlaybackState.PAUSED);

        // THEN the position should be committed at where it had interpolated to:
        assertEquals(1100L, analysis.getPositionMillis());

        // AND when more time passes, it should not move - pausing freezes the spectrum:
        clock.addAndGet(5000 * NANOS_PER_MILLI);
        assertEquals(1100L, analysis.getPositionMillis(),
                     "A paused position must not keep advancing");
    }

    @Test
    void getPositionMillis_whenResumed_shouldContinueFromTheCommittedPosition() {
        // GIVEN a paused analysis:
        AtomicLong clock = new AtomicLong();
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(500), clock::get);
        analysis.setPlaybackState(PlaybackState.PLAYING);
        analysis.updatePosition(1000);
        clock.addAndGet(100 * NANOS_PER_MILLI);
        analysis.setPlaybackState(PlaybackState.PAUSED);
        clock.addAndGet(5000 * NANOS_PER_MILLI);

        // WHEN playback resumes:
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // THEN it should continue from the committed position, not jump back to the last tick or
        // forward by the whole paused duration:
        assertEquals(1100L, analysis.getPositionMillis());

        clock.addAndGet(200 * NANOS_PER_MILLI);
        assertEquals(1300L, analysis.getPositionMillis());
    }

    @Test
    void setPlaybackState_whenStartingFromStoppedWithCommittedPosition_shouldResumeFromThatPosition() {
        // GIVEN a stopped analysis and a position committed while stopped (e.g. a seek):
        AtomicLong clock = new AtomicLong();
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(500), clock::get);
        analysis.updatePosition(5000);

        // THEN reads while stopped still report zero, per the defined silent semantics:
        assertEquals(PlaybackState.STOPPED, analysis.getPlaybackState());
        assertEquals(0L, analysis.getPositionMillis());

        // WHEN playback is started:
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // THEN it should continue from the committed position, not silently restart at zero:
        assertEquals(5000L, analysis.getPositionMillis());

        // AND time should keep advancing from there:
        clock.addAndGet(200 * NANOS_PER_MILLI);
        assertEquals(5200L, analysis.getPositionMillis());
    }

    @Test
    void getPositionMillis_whenStopped_shouldReturnZero() {
        // GIVEN a playing analysis with a position:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(500));
        analysis.setPlaybackState(PlaybackState.PLAYING);
        analysis.updatePosition(5000);

        // WHEN playback is stopped:
        analysis.setPlaybackState(PlaybackState.STOPPED);

        // THEN the position should reset, giving visualizers a defined silent frame:
        assertEquals(0L, analysis.getPositionMillis());
    }

    @Test
    void getPlaybackState_shouldReflectTransitions() {
        // GIVEN a fresh analysis:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(10));

        // THEN it should start stopped:
        assertEquals(PlaybackState.STOPPED, analysis.getPlaybackState());

        // WHEN playback starts:
        analysis.setPlaybackState(PlaybackState.PLAYING);
        assertEquals(PlaybackState.PLAYING, analysis.getPlaybackState());

        // AND when it is paused:
        analysis.setPlaybackState(PlaybackState.PAUSED);
        assertEquals(PlaybackState.PAUSED, analysis.getPlaybackState());

        // AND when it is stopped:
        analysis.setPlaybackState(PlaybackState.STOPPED);
        assertEquals(PlaybackState.STOPPED, analysis.getPlaybackState());
    }

    @Test
    void setPlaybackState_withNull_shouldTreatAsStopped() {
        // GIVEN a playing analysis:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(10));
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN a null state arrives (a caller that lost track):
        analysis.setPlaybackState(null);

        // THEN it should fall back to the safest defined state:
        assertEquals(PlaybackState.STOPPED, analysis.getPlaybackState());
        assertFalse(analysis.isAvailable());
    }

    @Test
    void updatePosition_withNegativeValue_shouldClampToZero() {
        // GIVEN a playing analysis:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(10));
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN a nonsensical negative position arrives:
        analysis.updatePosition(-500);

        // THEN it should be clamped rather than propagated:
        assertEquals(0L, analysis.getPositionMillis());
    }

    @Test
    void getBandCount_shouldBeStableWhetherOrNotDataExists() {
        // GIVEN an analysis over a 16-band timeline:
        SpectrumTimeline timeline = new SpectrumTimeline(16, SAMPLE_RATE, FRAMES_PER_WINDOW);
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(timeline);

        // THEN the band count should be reported even before any data exists, so a visualizer can
        // size its scratch array once during initialization:
        assertEquals(16, analysis.getBandCount());
        assertFalse(analysis.isAvailable());

        // AND with no timeline at all it should fall back to the documented default:
        assertEquals(SpectrumAnalyzer.DEFAULT_BAND_COUNT, new SpectrumAudioAnalysis(null).getBandCount());
    }

    @Test
    void reads_whenPlayingAndDataAvailable_shouldStayWithinNormalizedRange() {
        // GIVEN an analysis over a populated timeline:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(200));
        analysis.setPlaybackState(PlaybackState.PLAYING);

        // WHEN we read across a spread of positions:
        for (long position = 0; position < 3000; position += 100) {
            analysis.updatePosition(position);
            float[] dest = new float[BAND_COUNT];
            analysis.getSpectrum(dest);

            // THEN every value should stay inside [0, 1]:
            for (float value : dest) {
                assertTrue(value >= 0f && value <= 1f, "Band value out of range: " + value);
            }
            assertTrue(analysis.getLevel() >= 0f && analysis.getLevel() <= 1f);
            assertTrue(analysis.getBass() >= 0f && analysis.getBass() <= 1f);
            assertTrue(analysis.getMid() >= 0f && analysis.getMid() <= 1f);
            assertTrue(analysis.getTreble() >= 0f && analysis.getTreble() <= 1f);
        }
    }

    @Test
    void getSpectrum_whenClockGoesBackwards_shouldHoldPositionRatherThanGoNegative() {
        // GIVEN an analysis with a clock that misbehaves (an injected clock only - the real
        // monotonic clock never does this):
        AtomicLong clock = new AtomicLong(10_000 * NANOS_PER_MILLI);
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(populatedTimeline(100), clock::get);
        analysis.setPlaybackState(PlaybackState.PLAYING);
        analysis.updatePosition(5000);

        // WHEN the clock jumps backwards:
        clock.set(0);

        // THEN the position should hold rather than reporting time that has not passed:
        assertEquals(5000L, analysis.getPositionMillis());
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Builds a timeline with the given number of 10 ms windows, each carrying a recognisable
     * mid-scale level.
     */
    private static SpectrumTimeline populatedTimeline(int windowCount) {
        SpectrumTimeline timeline = new SpectrumTimeline(BAND_COUNT, SAMPLE_RATE, FRAMES_PER_WINDOW);
        float[] bands = new float[BAND_COUNT];
        for (int i = 0; i < bands.length; i++) {
            bands[i] = 0.5f;
        }
        for (int window = 0; window < windowCount; window++) {
            timeline.addWindow(bands, 0.5f);
        }
        timeline.setComplete(true);
        return timeline;
    }
}