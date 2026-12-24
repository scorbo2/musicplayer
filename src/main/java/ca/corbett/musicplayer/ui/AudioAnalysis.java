package ca.corbett.musicplayer.ui;

/**
 * Read-only view of the currently playing track's audio analysis.
 * <p>
 * This is the pull-based contract that audio-reactive visualizers will use (design doc §3.5). It
 * is deliberately <em>pull</em>, not push: the render thread is the only consumer, which collapses
 * the whole class of concurrency bugs a second dispatch path into extension code would introduce.
 * A visualizer asks for data into an array it owns; nothing is ever dispatched to it.
 * </p>
 *
 * <h2>Never null, never throwing</h2>
 * Implementations must never return null and must never throw for reasons within their control.
 * When no analysis is available - because the decode pass has not finished, because playback is
 * stopped, or because there is no track at all - every read returns a neutral value (zero) and
 * {@link #isAvailable()} reports false. A visualizer must always be able to render <em>something</em>
 * instead of black-screening while analysis catches up (design doc §3.7).
 *
 * <h2>Threading</h2>
 * Reads are expected to happen on the visualization thread only. Implementations are thread-safe,
 * but a visualizer that samples from several threads will see inconsistent frames.
 *
 * <h2>Current status</h2>
 * Wired into the render loop via {@link VisualizerContext#getAudio()} as of Issue #131: the
 * playback side ({@link AudioPanel}) supplies position and playback state, and the decode pass
 * supplies the underlying {@link ca.corbett.musicplayer.audio.SpectrumTimeline}. The standard
 * implementation is {@link SpectrumAudioAnalysis}.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public interface AudioAnalysis {

    /**
     * Returns true if real analysis data is available, as opposed to the neutral fallback.
     * <p>
     * A visualizer should branch on this: when it is false, render a defined silent frame rather
     * than trusting the zeros the other methods will return.
     * </p>
     */
    boolean isAvailable();

    /**
     * Fills {@code dest} with normalized (0..1) band energies at the current playback position.
     * <p>
     * The array is supplied by the caller so that reads stay allocation-free. When no data is
     * available the array is filled with zeros - it is never left untouched and never replaced
     * with null.
     * </p>
     *
     * @param dest Caller-supplied array, normally {@code getBandCount()} elements long. A null
     *             argument is ignored.
     */
    void getSpectrum(float[] dest);

    /**
     * Returns the number of frequency bands {@link #getSpectrum(float[])} will fill.
     * <p>
     * This is stable for the lifetime of the analysis, available or not, so a visualizer can
     * size its scratch array once during initialization.
     * </p>
     */
    int getBandCount();

    /**
     * Returns the overall RMS level at the current position, normalized to 0..1. Zero when
     * unavailable.
     */
    float getLevel();

    /**
     * Returns the energy in the lowest third of the spectrum, 0..1. Zero when unavailable.
     */
    float getBass();

    /**
     * Returns the energy in the middle third of the spectrum, 0..1. Zero when unavailable.
     */
    float getMid();

    /**
     * Returns the energy in the highest third of the spectrum, 0..1. Zero when unavailable.
     */
    float getTreble();

    /**
     * Returns the current playback position in milliseconds.
     * <p>
     * Progress events only arrive every 250 ms, which is far too coarse for audio reactivity, so
     * implementations interpolate between ticks using a monotonic clock (design doc §3.6).
     * </p>
     */
    long getPositionMillis();

    /**
     * Returns the current playback state, so a visualizer can render a defined silent frame.
     * Never null.
     */
    PlaybackState getPlaybackState();
}