package ca.corbett.musicplayer.ui;

/**
 * A read-only view of the currently playing track's waveform peak data, carried on the
 * {@link VisualizerContext} (Issue #131, design doc §3.5).
 * <p>
 * The peak data itself ({@link ca.corbett.musicplayer.audio.WaveformPeaks}) already exists per
 * track and is built thread-safely by the decode pass; it is only used today to draw the small
 * waveform in the playlist. Surfacing it here makes "scrubbing waveform" visualizers trivial, and
 * it costs nothing because no new decode is involved.
 * </p>
 * <p>
 * This interface is deliberately a thin passthrough - it is secondary to {@link AudioAnalysis},
 * which is the feature audio-reactive visualizers actually want. If it ever grows beyond a
 * passthrough, split it then.
 * </p>
 *
 * <h2>Threading</h2>
 * Reads are safe from any thread (the underlying data is synchronized), but as with everything on
 * the context, the visualization thread is the intended consumer.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public interface WaveformAccess {

    /**
     * Returns the number of peak buckets collected so far. This grows while the decode pass is
     * still running, so a visualizer should re-check it rather than cache it.
     */
    int getBucketCount();

    /**
     * Returns the number of source frames represented by one bucket.
     */
    int getFramesPerBucket();

    /**
     * Returns the number of channels in the analyzed source, or 0 if no track is loaded.
     */
    int getChannelCount();

    /**
     * Returns the sample rate of the analyzed source, in Hz, or 0 if no track is loaded.
     */
    float getSampleRate();

    /**
     * Returns true once the decode pass has covered the whole track.
     */
    boolean isComplete();

    /**
     * Returns an estimate of the total duration covered by the collected buckets, in milliseconds.
     */
    long getDurationMillisEstimate();

    /**
     * Returns a snapshot of all collected peaks, indexed by channel then bucket. Peak values are
     * 16-bit magnitudes (0..32767) in the same scale
     * {@link ca.corbett.musicplayer.audio.WaveformPeaks} stores them in.
     * <p>
     * Note that this allocates: it is a snapshot of data that is still growing, so there is no way
     * to hand back a stable reference. Visualizers that redraw every frame should expect one
     * allocation per frame, or cache by bucket count and refresh when it changes.
     * </p>
     */
    int[][] snapshotByChannel();
}