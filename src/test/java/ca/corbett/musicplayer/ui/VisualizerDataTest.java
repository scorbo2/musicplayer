package ca.corbett.musicplayer.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the {@link VisualizerData} publication contract: a snapshot must always be safe to read
 * (never-null views, neutral when there is no track) and must always carry a generation a visualizer
 * can compare against the previous frame's to notice that the track changed underneath it.
 * <p>
 * The pairing guarantee itself - audio and waveform arriving as one unit - is structural (one
 * immutable object, one volatile reference in {@link AudioPanel}), so it cannot be "tested" so much
 * as enforced by there being no way to publish the two separately. What is tested here is everything
 * a visualizer or the render loop can actually observe.
 *
 * @author scorbo2
 * @since 2027-01-01
 */
class VisualizerDataTest {

    @Test
    void neutral_shouldReportUnavailableAudioAndEmptyWaveform() {
        // WHEN we build the snapshot AudioPanel publishes before the first track loads (and again
        // after a clear),
        VisualizerData data = VisualizerData.neutral();

        // THEN both views must be present but report no data, so visualizers never have to
        //      null-check them and never render a phantom waveform for an unloaded panel:
        assertNotNull(data.getAudio());
        assertNotNull(data.getWaveform());
        assertFalse(data.getAudio().isAvailable(), "A neutral snapshot must not claim availability");
        assertEquals(0, data.getWaveform().getBucketCount(), "A neutral snapshot must have no waveform");
        assertEquals(PlaybackState.STOPPED, data.getAudio().getPlaybackState());
    }

    @Test
    void constructor_withSuccessiveSnapshots_shouldAssignStrictlyIncreasingGenerations() {
        // GIVEN three publications in a row, covering a load, another load, and a clear:
        VisualizerData first = VisualizerData.neutral();
        VisualizerData second = new VisualizerData(new SpectrumAudioAnalysis(null),
                                                   new WaveformPeaksAccess(null));
        VisualizerData third = VisualizerData.neutral();

        // THEN each must be strictly newer than the one before it, which is the entire contract a
        //      visualizer relies on when it resets per-track state on a generation change:
        assertTrue(second.getGeneration() > first.getGeneration(),
                   "Consecutive snapshots must carry increasing generations");
        assertTrue(third.getGeneration() > second.getGeneration(),
                   "Consecutive snapshots must carry increasing generations");
    }

    @Test
    void constructor_withNullAudio_shouldThrowNullPointerException() {
        // GIVEN a waveform view but no analysis - a publish the panel must never make:
        // WHEN we try to build the snapshot,
        // THEN it must fail loudly at the construction site rather than publish a snapshot whose
        //      audio view would NPE inside a third-party visualizer mid-frame:
        assertThrows(NullPointerException.class,
                     () -> new VisualizerData(null, new WaveformPeaksAccess(null)));
    }

    @Test
    void constructor_withNullWaveform_shouldThrowNullPointerException() {
        // GIVEN an analysis but no waveform view:
        // WHEN we try to build the snapshot, THEN it must fail loudly, for the same reason:
        assertThrows(NullPointerException.class,
                     () -> new VisualizerData(new SpectrumAudioAnalysis(null), null));
    }

    @Test
    void getters_withExplicitViews_shouldReturnTheVeryInstancesPassedIn() {
        // GIVEN a specific analysis and waveform instance:
        SpectrumAudioAnalysis analysis = new SpectrumAudioAnalysis(null);
        WaveformPeaksAccess waveform = new WaveformPeaksAccess(null);

        // WHEN they are published as a snapshot,
        VisualizerData data = new VisualizerData(analysis, waveform);

        // THEN the snapshot must hand back those same objects, not copies - the render loop reads
        //      these every frame, and a copy would silently freeze the analysis in place:
        assertSame(analysis, data.getAudio());
        assertSame(waveform, data.getWaveform());
    }
}
