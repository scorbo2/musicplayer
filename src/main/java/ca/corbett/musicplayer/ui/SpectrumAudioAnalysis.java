package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.SpectrumAnalyzer;
import ca.corbett.musicplayer.audio.SpectrumTimeline;

import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * The standard {@link AudioAnalysis} implementation, backed by a {@link SpectrumTimeline}.
 * <p>
 * It adds three things on top of the raw timeline: <em>position interpolation</em>, so a visualizer
 * gets smooth motion between the coarse 250 ms progress ticks; <em>graceful degradation</em>, so
 * reads return neutral zeros instead of throwing while the decode pass is still running; and
 * <em>defined silent semantics</em>, so pause and stop produce a known frame rather than whatever
 * happened to be in the buffer.
 * </p>
 *
 * <h2>Why an immutable snapshot</h2>
 * Position and playback state have to be published together. If they lived in separate volatile
 * fields, a render thread could read a new position alongside a stale state (or vice versa) and
 * render a frame that never existed. This class therefore publishes a single immutable
 * {@link Anchor} through one volatile reference - the same approach Issue #107 took to fix the data
 * races in {@link VisualizationTrackInfo}. Readers grab the reference once and work from it.
 *
 * <h2>Why the mutators are synchronized</h2>
 * The single volatile reference makes reads tear-free, but a read-modify-write on it is not atomic
 * across callers: a position tick landing between a state transition's read and its write would
 * silently discard that transition. Both mutators are therefore synchronized against each other.
 * Readers remain lock-free - they only ever read the volatile reference.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public class SpectrumAudioAnalysis implements AudioAnalysis {

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final SpectrumTimeline timeline;
    private final LongSupplier nanoTimeSource;

    /** Published atomically; see the class comment for why this is a single reference. */
    private volatile Anchor anchor;

    /**
     * Creates an analysis view over the given timeline.
     *
     * @param timeline The timeline to read from. May be null, in which case every read reports
     *                 "no data" and returns neutral values - which is exactly the state the app is
     *                 in before a track has been decoded.
     */
    public SpectrumAudioAnalysis(SpectrumTimeline timeline) {
        this(timeline, System::nanoTime);
    }

    /**
     * Creates an analysis view with an injectable clock.
     * <p>
     * Package-private: production code always wants the monotonic system clock, and tests need to
     * drive time deterministically instead of sleeping and hoping.
     * </p>
     *
     * @param timeline       The timeline to read from; may be null.
     * @param nanoTimeSource Monotonic clock, in nanoseconds. A null value falls back to
     *                       {@link System#nanoTime()}.
     */
    SpectrumAudioAnalysis(SpectrumTimeline timeline, LongSupplier nanoTimeSource) {
        this.timeline = timeline;
        this.nanoTimeSource = (nanoTimeSource == null) ? System::nanoTime : nanoTimeSource;
        this.anchor = new Anchor(0L, this.nanoTimeSource.getAsLong(), PlaybackState.STOPPED);
    }

    // -----------------------------------------------------------------------
    // State updates (called from the playback/UI side, not the render thread)
    // -----------------------------------------------------------------------

    /**
     * Records a new authoritative playback position.
     * <p>
     * This is called on each progress tick (every 250 ms in the current app). The interpolation in
     * {@link #getPositionMillis()} carries the position forward between ticks using the monotonic
     * clock captured here. A position committed while stopped is not reported by reads, but it is
     * honored when playback next leaves {@link PlaybackState#STOPPED} - that is how a seek
     * followed by play keeps its position.
     * </p>
     *
     * @param positionMillis The playback position, in milliseconds. Negative values are clamped.
     */
    public synchronized void updatePosition(long positionMillis) {
        Anchor current = anchor;
        long clamped = Math.max(0L, positionMillis);
        anchor = new Anchor(clamped, nanoTimeSource.getAsLong(), current.state());
    }

    /**
     * Transitions the playback state.
     * <p>
     * Each transition commits the position as of this instant, so pausing freezes the spectrum
     * where it was rather than snapping back to the last tick, and resuming continues from there
     * instead of jumping.
     * </p>
     *
     * @param state The new state. A null value is treated as {@link PlaybackState#STOPPED}.
     */
    public synchronized void setPlaybackState(PlaybackState state) {
        PlaybackState target = (state == null) ? PlaybackState.STOPPED : state;
        long committedPosition = committedPositionFor(target);
        anchor = new Anchor(committedPosition, nanoTimeSource.getAsLong(), target);
    }

    /**
     * Returns the position that should be committed for a transition to {@code target}.
     * <p>
     * Stopping always commits zero. Any other transition commits the position as of this instant,
     * with one exception: when the previous state was {@link PlaybackState#STOPPED}, reads report
     * zero for a stopped anchor, but a position committed by {@link #updatePosition(long)} while
     * stopped is the caller's intent (a seek, then play), so that stored value is committed
     * instead of being silently discarded.
     * </p>
     */
    private long committedPositionFor(PlaybackState target) {
        if (target == PlaybackState.STOPPED) {
            return 0L;
        }
        Anchor current = anchor;
        if (current.state() == PlaybackState.STOPPED) {
            return current.positionMillis();
        }
        return interpolatedPosition(current);
    }

    // -----------------------------------------------------------------------
    // AudioAnalysis
    // -----------------------------------------------------------------------

    @Override
    public boolean isAvailable() {
        // Stopped playback is deliberately "unavailable": the timeline may still hold data from
        // before the stop, but rendering it would imply audio is flowing when it is not.
        return anchor.state() != PlaybackState.STOPPED
            && timeline != null
            && timeline.getWindowCount() > 0;
    }

    @Override
    public void getSpectrum(float[] dest) {
        if (dest == null) {
            return;
        }
        if (!isAvailable()) {
            // Defined silent frame: zero everything rather than leaving stale values behind.
            Arrays.fill(dest, 0f);
            return;
        }
        timeline.getSpectrum(dest, interpolatedPosition(anchor));
    }

    @Override
    public int getBandCount() {
        // Stable whether or not data has arrived, so visualizers can size their scratch array once.
        return (timeline != null) ? timeline.getBandCount() : SpectrumAnalyzer.DEFAULT_BAND_COUNT;
    }

    @Override
    public float getLevel() {
        return isAvailable() ? timeline.getLevel(interpolatedPosition(anchor)) : 0f;
    }

    @Override
    public float getBass() {
        return isAvailable() ? timeline.getBass(interpolatedPosition(anchor)) : 0f;
    }

    @Override
    public float getMid() {
        return isAvailable() ? timeline.getMid(interpolatedPosition(anchor)) : 0f;
    }

    @Override
    public float getTreble() {
        return isAvailable() ? timeline.getTreble(interpolatedPosition(anchor)) : 0f;
    }

    @Override
    public long getPositionMillis() {
        return interpolatedPosition(anchor);
    }

    @Override
    public PlaybackState getPlaybackState() {
        return anchor.state();
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    /**
     * Advances the anchor's position by the elapsed monotonic time, but only while playing.
     * Paused holds the last committed position; stopped is always zero.
     */
    private long interpolatedPosition(Anchor snapshot) {
        if (snapshot.state() != PlaybackState.PLAYING) {
            return snapshot.state() == PlaybackState.STOPPED ? 0L : snapshot.positionMillis();
        }
        long elapsedNanos = nanoTimeSource.getAsLong() - snapshot.anchorNanos();
        if (elapsedNanos <= 0) {
            // A monotonic clock should never go backwards; if an injected one does, hold position
            // rather than reporting time that has not passed.
            return snapshot.positionMillis();
        }
        return snapshot.positionMillis() + elapsedNanos / NANOS_PER_MILLI;
    }

    /**
     * An immutable point-in-time view of the playback position, clock anchor, and state.
     * Published through a single volatile reference so readers can never observe a torn pair.
     */
    private record Anchor(long positionMillis, long anchorNanos, PlaybackState state) {
    }
}