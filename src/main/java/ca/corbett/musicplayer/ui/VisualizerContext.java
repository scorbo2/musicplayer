package ca.corbett.musicplayer.ui;

import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.util.Objects;

/**
 * An immutable, per-frame bundle of everything a visualizer might need, introduced by Issue #131
 * (design doc §5.2).
 *
 * <h2>Why a context object at all</h2>
 * The original render contract - {@code renderFrame(Graphics2D, VisualizationTrackInfo)} - cannot
 * grow: extensions are downloaded dynamically at runtime, so changing that signature would orphan
 * every installed 4.x visualizer jar on upgrade. A context object can grow without further
 * breakage, because the only thing existing extensions depend on is the old two-argument method,
 * which is retained (and bridged to) forever. New visualizers override
 * {@link VisualizationManager.Visualizer#renderFrame(VisualizerContext)}; old ones keep overriding
 * the legacy method and receive these values through the default bridge.
 *
 * <h2>Threading</h2>
 * A context instance is constructed by the visualization thread at the start of each frame and is
 * only ever handed to the visualizer on that same thread. It is immutable, so no synchronization
 * is needed, but the {@link Graphics2D} and {@link AudioAnalysis} it carries are <em>not</em>
 * thread-safe: do not stash a context (or its graphics) and use it from another thread.
 *
 * <h2>Why audio, waveform and generation travel together</h2>
 * They are copied out of a single {@link VisualizerData} snapshot that the render loop reads once
 * per frame. That is what makes it impossible for one frame to draw this track's spectrum behind
 * the previous track's waveform - two independent volatile reads from {@link AudioPanel} allowed
 * precisely that. Use {@link #getGeneration()} if you need to notice the track change yourself.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public final class VisualizerContext {

    private final Graphics2D graphics;
    private final VisualizationTrackInfo trackInfo;
    private final AudioAnalysis audio;
    private final WaveformAccess waveform;
    private final long generation;
    private final GraphicsConfiguration graphicsConfiguration;
    private final long frameTimeNanos;
    private final double deltaTimeSeconds;
    private final long frameCount;
    private final int width;
    private final int height;

    /**
     * Creates a new context. This constructor exists for the render loop (and for tests);
     * visualizers receive ready-made instances and are never expected to build one themselves.
     *
     * @param graphics            The graphics for this frame. Must not be null.
     * @param trackInfo           The current track snapshot, or null if nothing is playing.
     *                            Deliberately nullable - mirrors the legacy contract, where it
     *                            has always been allowed to be null.
     * @param audio               The audio analysis view for the current track. Must not be null;
     *                            when no analysis exists, it reports unavailability and neutral
     *                            values rather than being absent.
     * @param waveform            The waveform view for the current track. Must not be null, for
     *                            the same reason as {@code audio}.
     * @param generation          The generation of the {@link VisualizerData} snapshot that
     *                            {@code audio} and {@code waveform} came from. It changes when the
     *                            track changes (or when playback is cleared), so a visualizer can
     *                            notice and reset per-track animation state. Two contexts sharing a
     *                            generation are guaranteed to carry the same track's data.
     * @param graphicsConfiguration The configuration owning the render surface, so visualizers can
     *                            create compatible offscreen images (design doc §4.3). May be null
     *                            on surfaces that don't expose one; visualizers must tolerate it.
     * @param frameTimeNanos      Monotonic timestamp (same clock as {@link System#nanoTime()})
     *                            marking the start of this frame.
     * @param deltaTimeSeconds    Seconds elapsed since the previous frame of the animation loop.
     *                            This is the raw elapsed time: after a stall (GC pause, debugger
     *                            breakpoint, window occlusion) it can be large, so visualizers
     *                            whose animation must not jump should clamp it. The first frame of
     *                            a run reports approximately zero.
     * @param frameCount          Zero-based index of this frame within the current run of the
     *                            visualization thread. It keeps counting across visualizer
     *                            rotations, so treat it as "frames elapsed", not "my frames".
     * @param width               Width of the render surface, in pixels.
     * @param height              Height of the render surface, in pixels.
     */
    public VisualizerContext(Graphics2D graphics,
                             VisualizationTrackInfo trackInfo,
                             AudioAnalysis audio,
                             WaveformAccess waveform,
                             long generation,
                             GraphicsConfiguration graphicsConfiguration,
                             long frameTimeNanos,
                             double deltaTimeSeconds,
                             long frameCount,
                             int width,
                             int height) {
        this.graphics = Objects.requireNonNull(graphics, "graphics must not be null");
        this.trackInfo = trackInfo;
        this.audio = Objects.requireNonNull(audio, "audio must not be null");
        this.waveform = Objects.requireNonNull(waveform, "waveform must not be null");
        this.generation = generation;
        this.graphicsConfiguration = graphicsConfiguration;
        this.frameTimeNanos = frameTimeNanos;
        this.deltaTimeSeconds = deltaTimeSeconds;
        this.frameCount = frameCount;
        this.width = width;
        this.height = height;
    }

    /**
     * Returns the graphics for this frame. This is the accelerated on-screen surface under the
     * OpenGL pipeline (design doc §4.3): draw to it directly rather than into your own
     * {@link java.awt.image.BufferedImage}, which is software-rasterized regardless of pipeline.
     */
    public Graphics2D getGraphics() {
        return graphics;
    }

    /**
     * Returns an immutable snapshot of the current track, or null if nothing is playing. The
     * snapshot is stable for the whole frame: it is captured once by the render loop so a frame
     * can never mix data from two different moments (Issue #107).
     */
    public VisualizationTrackInfo getTrackInfo() {
        return trackInfo;
    }

    /**
     * Returns the audio analysis view for the current track. Never null; when no analysis is
     * available (decode pass still running, playback stopped, no track) it reports
     * {@link AudioAnalysis#isAvailable() unavailability} and returns neutral zeros, so a visualizer
     * can always render <em>something</em>.
     */
    public AudioAnalysis getAudio() {
        return audio;
    }

    /**
     * Returns the read-only waveform view for the current track. Never null, with the same
     * neutral-when-empty semantics as {@link #getAudio()}.
     */
    public WaveformAccess getWaveform() {
        return waveform;
    }

    /**
     * Returns the generation of the {@link VisualizerData} snapshot this frame's audio and waveform
     * views came from. It changes whenever the loaded track changes (or is cleared), so a visualizer
     * holding per-track state - a scroller offset, a smoothing buffer, a particle system - can reset
     * it as soon as this value differs from the previous frame's, rather than animating the new
     * track with the old track's momentum:
     * <pre>{@code
     * @Override
     * public void renderFrame(VisualizerContext context) {
     *     if (context.getGeneration() != lastGeneration) {
     *         lastGeneration = context.getGeneration();
     *         resetAccumulators();
     *     }
     *     // ... render ...
     * }
     * }</pre>
     * Values come from a process-wide counter, so treat them as "newer is larger" - never as a track
     * number or an index into anything.
     */
    public long getGeneration() {
        return generation;
    }

    /**
     * Returns the graphics configuration owning the render surface, or null if unavailable. Use it
     * to create compatible offscreen images (via
     * {@link GraphicsConfiguration#createCompatibleImage(int, int)}) instead of plain
     * {@link java.awt.image.BufferedImage}s, which get no pipeline acceleration (design doc §4.3).
     */
    public GraphicsConfiguration getGraphicsConfiguration() {
        return graphicsConfiguration;
    }

    /**
     * Returns the monotonic timestamp marking the start of this frame. Same clock as
     * {@link System#nanoTime()}; do not compare it against wall-clock values.
     */
    public long getFrameTimeNanos() {
        return frameTimeNanos;
    }

    /**
     * Returns the seconds elapsed since the previous frame of the animation loop. Prefer this over
     * measuring time inside your visualizer: it is the same value for every visualizer, and it is
     * what makes animation speed independent of the achieved frame rate (design doc §4.5). Clamp
     * it if a long stall must not produce a huge catch-up jump.
     */
    public double getDeltaTimeSeconds() {
        return deltaTimeSeconds;
    }

    /**
     * Returns the zero-based index of this frame within the current run of the visualization
     * thread. Useful for animation phase without keeping your own counter.
     */
    public long getFrameCount() {
        return frameCount;
    }

    /**
     * Returns the width of the render surface, in pixels.
     */
    public int getWidth() {
        return width;
    }

    /**
     * Returns the height of the render surface, in pixels.
     */
    public int getHeight() {
        return height;
    }
}