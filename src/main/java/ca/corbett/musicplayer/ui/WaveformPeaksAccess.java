package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.WaveformPeaks;

/**
 * The standard {@link WaveformAccess} implementation: a passthrough view over a track's
 * {@link WaveformPeaks}.
 * <p>
 * A null {@code peaks} reference is tolerated and reported as "no data" (zero buckets, no
 * channels), mirroring {@link SpectrumAudioAnalysis}'s null-timeline behavior. That gives the app
 * a defined neutral instance to publish before the first track is loaded, so
 * {@link VisualizerContext#getWaveform()} is never null.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public class WaveformPeaksAccess implements WaveformAccess {

    private final WaveformPeaks peaks;

    /**
     * Creates a view over the given peaks.
     *
     * @param peaks The peaks to read from. May be null, in which case every read reports "no data".
     */
    public WaveformPeaksAccess(WaveformPeaks peaks) {
        this.peaks = peaks;
    }

    @Override
    public int getBucketCount() {
        return (peaks == null) ? 0 : peaks.getBucketCount();
    }

    @Override
    public int getFramesPerBucket() {
        return (peaks == null) ? 0 : peaks.getFramesPerBucket();
    }

    @Override
    public int getChannelCount() {
        return (peaks == null) ? 0 : peaks.getChannels();
    }

    @Override
    public float getSampleRate() {
        return (peaks == null) ? 0f : peaks.getSampleRate();
    }

    @Override
    public boolean isComplete() {
        return (peaks != null) && peaks.isComplete();
    }

    @Override
    public long getDurationMillisEstimate() {
        return (peaks == null) ? 0L : peaks.getDurationMillisEstimate();
    }

    @Override
    public int[][] snapshotByChannel() {
        return (peaks == null) ? new int[0][0] : peaks.snapshotByChannel();
    }
}