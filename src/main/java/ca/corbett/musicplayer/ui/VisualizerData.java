package ca.corbett.musicplayer.ui;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The visualizer-facing view of whatever track is currently loaded: its {@link AudioAnalysis}, its
 * {@link WaveformAccess}, and the generation that identifies the dataset they belong to.
 *
 * <h2>Why these three values live in one object</h2>
 * They describe one track, so the render loop must never see a mixture of two tracks. Publishing
 * them as sibling volatile fields in {@link AudioPanel} made that impossible to guarantee: the EDT
 * assigns them one after the other, and a frame rendered between those two writes would pair this
 * track's spectrum with the previous track's waveform. Publishing a single immutable instance over
 * a single volatile reference makes the torn pair unrepresentable - the render loop reads the
 * reference once per frame and everything it draws comes from the same instant. That is the same
 * lesson Issue #107 and {@link SpectrumAudioAnalysis} already learned; this class just applies it
 * one level up.
 *
 * <h2>Why instances carry their own generation</h2>
 * {@link #getGeneration()} lets a visualizer notice that the track changed underneath it and reset
 * whatever per-track state it holds (scroller offsets, particle systems, decaying bloom buffers)
 * rather than animating the new track with the old track's momentum. The counter lives <em>here</em>
 * and is assigned in the constructor, deliberately: a caller cannot create a snapshot without one,
 * cannot hand out two snapshots with the same value, and cannot forget to bump anything. Note that
 * the counter is process-global, not per-track - the only promise is that a snapshot created later
 * has a larger value, which is all a staleness check needs.
 *
 * <h2>Not to be confused with {@link SpectrumTimeline#getGeneration()}</h2>
 * That counter tracks resets of one timeline instance, so every freshly decoded track starts at
 * zero and it says nothing useful across a track change. This generation identifies the
 * <em>track</em>, which is the thing visualizers actually need to notice.
 *
 * <h2>Threading</h2>
 * Instances are immutable and safe to publish through a volatile reference. The
 * {@link AudioAnalysis} they carry is itself a live view (position advances between frames), but it
 * is internally synchronized on publication and is documented for single-render-thread consumption.
 * Do not hold a snapshot across frames; read it once per frame and use it.
 *
 * @see VisualizerContext
 * @see AudioPanel#getVisualizerData()
 */
public final class VisualizerData {

    /**
     * Process-global generation source. Global rather than per-panel because exactly one AudioPanel
     * exists and visualizers only ever compare consecutive values.
     */
    private static final AtomicLong GENERATION = new AtomicLong(0L);

    private final AudioAnalysis audio;
    private final WaveformAccess waveform;
    private final long generation;

    /**
     * Creates a snapshot over the given views and stamps it with the next generation.
     *
     * @param audio    The audio analysis view for the current track. Must not be null; when no
     *                 analysis exists it must report unavailability and neutral values, per the
     *                 {@link AudioAnalysis} contract.
     * @param waveform The waveform view for the current track. Must not be null, for the same
     *                 reason - see {@link WaveformPeaksAccess} for the neutral-when-empty view.
     */
    public VisualizerData(AudioAnalysis audio, WaveformAccess waveform) {
        this.audio = Objects.requireNonNull(audio, "audio must not be null");
        this.waveform = Objects.requireNonNull(waveform, "waveform must not be null");
        this.generation = GENERATION.incrementAndGet();
    }

    /**
     * Returns a snapshot that reports "no data" everywhere: no timeline, no peaks, nothing playing.
     * {@link AudioPanel} publishes one of these before the first track is loaded and again whenever
     * the panel is cleared, so {@link #getAudio()} and {@link #getWaveform()} never have to be
     * null-checked by visualizers.
     *
     * @return A neutral snapshot. Never null.
     */
    public static VisualizerData neutral() {
        return new VisualizerData(new SpectrumAudioAnalysis(null), new WaveformPeaksAccess(null));
    }

    /**
     * Returns the audio analysis view for the track this snapshot describes. Never null.
     */
    public AudioAnalysis getAudio() {
        return audio;
    }

    /**
     * Returns the read-only waveform view for the track this snapshot describes. Never null.
     */
    public WaveformAccess getWaveform() {
        return waveform;
    }

    /**
     * Returns the generation identifying this snapshot's dataset. Strictly increasing across all
     * snapshots created in this JVM run, so a visualizer that sees this value change between two
     * frames ({@link VisualizerContext#getGeneration()}) knows it is looking at a different track -
     * or at no track - and should discard per-track animation state.
     */
    public long getGeneration() {
        return generation;
    }
}
