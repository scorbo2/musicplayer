package ca.corbett.musicplayer.ui;

/**
 * Enumerates the playback states a visualizer can observe through {@link AudioAnalysis}.
 * <p>
 * The state exists so a visualizer can render a <em>defined</em> silent frame instead of guessing.
 * Design doc §3.5 is explicit that pause and stop must publish defined neutral semantics rather
 * than a null array that extensions are left to interpret.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public enum PlaybackState {

    /** Audio is playing; the analysis position advances in real time. */
    PLAYING,

    /**
     * Audio is paused. The analysis position is frozen at its last known value, so a visualizer
     * keeps rendering the spectrum as it was when playback stopped.
     */
    PAUSED,

    /**
     * Audio is stopped. All analysis reads return neutral (zero) values, and
     * {@link AudioAnalysis#isAvailable()} reports false.
     */
    STOPPED
}