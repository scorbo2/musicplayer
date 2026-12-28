package ca.corbett.musicplayer.audio;

/**
 * Time-indexed spectrum data for a single decoded track.
 * <p>
 * A background decode pass ({@link SpectrumTimelineBuilder}) appends one window at a time as it
 * works through the PCM, while render threads read windows by playback position. The two never
 * run on the same thread, so every mutator and every reader is synchronized on this instance.
 * This mirrors {@link WaveformPeaks}, which established the pattern in this package: synchronized
 * mutators, a volatile completion flag, and amplitude values quantized to {@code short}.
 * </p>
 *
 * <h2>Storage layout</h2>
 * Bands are stored as quantized {@code short} rather than {@code float}. That halves the memory
 * footprint (design doc §3.3) and, in practice, costs nothing visually: a visualizer drawing 32
 * bars cannot resolve the difference between 32767 and 32766 levels of quantization.
 * <p>
 * All windows live in one flat array with a fixed stride of {@code bandCount + 1}, laid out as:
 * </p>
 * <pre>
 *   [window 0: band0 band1 ... bandN level] [window 1: band0 ... level] ...
 * </pre>
 * A flat array (rather than one object per window) avoids per-window object headers, which would
 * otherwise dominate the footprint at hundreds of thousands of windows.
 *
 * <h2>Bounded memory</h2>
 * The number of stored windows is capped by {@code maxWindows}. Once the cap is reached, further
 * appends are rejected and the timeline stops growing - a malformed or enormous file cannot turn
 * into an unbounded worker backlog (design doc §6). Reads past the end of the available data clamp
 * to the last valid window rather than failing.
 *
 * <h2>Reads are allocation-free</h2>
 * Every read method fills a caller-supplied array or returns a scalar. Render threads run at up to
 * 40 fps and must not contribute to GC pressure, so nothing here allocates.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public class SpectrumTimeline {

    /**
     * Scale factor for quantized band values. Bands are stored in the range [0, 32767].
     */
    private static final float QUANTIZATION_SCALE = Short.MAX_VALUE;

    /**
     * Initial window capacity. Small on purpose: most tracks are short, and the array doubles as
     * needed rather than reserving the maximum up front.
     */
    private static final int INITIAL_CAPACITY = 64;

    /**
     * Default ceiling on the number of stored windows.
     * <p>
     * At 32 bands this bounds the backing array to roughly 33 MB, which covers about 95 minutes of
     * 44.1 kHz audio analyzed at the default 512-sample hop (~86 windows per second). Callers with
     * memory constraints - or with tracks known to be short - should pass a smaller value to the
     * four-argument constructor. The cap is a deliberate bound, not an accident: see the class
     * comment on bounded memory.
     * </p>
     */
    public static final int DEFAULT_MAX_WINDOWS = 500_000;

    private final int bandCount;
    private final float sampleRate;
    private final int framesPerWindow;
    private final int maxWindows;
    private final int stride;

    /** Flat storage: {@code maxWindows * stride} shorts once fully grown. */
    private short[] windowData;
    private int windowCount;

    private volatile boolean complete;
    private volatile long generation;

    /**
     * Creates an empty timeline.
     *
     * @param bandCount      Number of frequency bands per window. Must be at least 1.
     * @param sampleRate     Sample rate of the source audio, in Hz. Used to map playback position
     *                       to window index. Must be positive.
     * @param framesPerWindow Number of source frames represented by one window. Must be at least 1.
     * @throws IllegalArgumentException If any argument is out of range.
     */
    public SpectrumTimeline(int bandCount, float sampleRate, int framesPerWindow) {
        this(bandCount, sampleRate, framesPerWindow, DEFAULT_MAX_WINDOWS);
    }

    /**
     * Creates an empty timeline with an explicit memory ceiling.
     *
     * @param bandCount      Number of frequency bands per window. Must be at least 1.
     * @param sampleRate     Sample rate of the source audio, in Hz. Must be positive.
     * @param framesPerWindow Number of source frames represented by one window. Must be at least 1.
     * @param maxWindows     Maximum number of windows to store. Must be at least 1.
     * @throws IllegalArgumentException If any argument is out of range.
     */
    public SpectrumTimeline(int bandCount, float sampleRate, int framesPerWindow, int maxWindows) {
        if (bandCount < 1) {
            throw new IllegalArgumentException("bandCount must be >= 1, but was: " + bandCount);
        }
        if (!Float.isFinite(sampleRate) || sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive and finite, but was: " + sampleRate);
        }
        if (framesPerWindow < 1) {
            throw new IllegalArgumentException("framesPerWindow must be >= 1, but was: " + framesPerWindow);
        }
        if (maxWindows < 1) {
            throw new IllegalArgumentException("maxWindows must be >= 1, but was: " + maxWindows);
        }
        // Guard the stride multiplication up front. Without this, an absurd maxWindows would
        // overflow to a negative capacity and surface much later as a baffling
        // NegativeArraySizeException instead of here, where the cause is obvious.
        if ((long) maxWindows * (bandCount + 1) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                "maxWindows " + maxWindows + " is too large for " + bandCount + " bands");
        }
        this.bandCount = bandCount;
        this.sampleRate = sampleRate;
        this.framesPerWindow = framesPerWindow;
        this.maxWindows = maxWindows;
        this.stride = bandCount + 1;
        this.windowData = new short[Math.min(INITIAL_CAPACITY, maxWindows) * this.stride];
        this.windowCount = 0;
        this.complete = false;
        this.generation = 0;
    }

    // -----------------------------------------------------------------------
    // Write path (decode thread only)
    // -----------------------------------------------------------------------

    /**
     * Appends one analysis window.
     *
     * @param bands Band energies normalized to 0..1. Values outside that range are clamped, and a
     *              null or short array is treated as silence rather than throwing - a partially
     *              decoded frame should not abort the whole decode pass.
     * @param level Overall RMS level, normalized to 0..1. Clamped like {@code bands}.
     * @return {@code true} if the window was stored, or {@code false} if the timeline is already at
     *         its {@code maxWindows} ceiling. A {@code false} return tells the caller to stop
     *         appending; existing data remains valid and readable.
     */
    public synchronized boolean addWindow(float[] bands, float level) {
        if (windowCount >= maxWindows) {
            return false;
        }

        ensureCapacity(windowCount + 1);
        int offset = windowCount * stride;
        for (int band = 0; band < bandCount; band++) {
            float value = (bands != null && band < bands.length) ? bands[band] : 0f;
            windowData[offset + band] = quantize(value);
        }
        windowData[offset + bandCount] = quantize(level);
        windowCount++;
        return true;
    }

    /**
     * Clears all stored windows and invalidates any in-flight reads.
     * <p>
     * The generation counter is incremented so that a consumer which captured the old generation
     * can tell that the data it is holding is no longer current, rather than silently reading a
     * half-rebuilt timeline.
     * </p>
     */
    public synchronized void reset() {
        windowCount = 0;
        complete = false;
        generation++;
    }

    /**
     * Marks whether the decode pass has covered the whole track.
     * <p>
     * Note that a timeline which hits its {@code maxWindows} ceiling is also reported complete:
     * from a reader's point of view no further data is coming, which is the only thing this flag
     * is used to decide.
     * </p>
     */
    public void setComplete(boolean complete) {
        this.complete = complete;
    }

    // -----------------------------------------------------------------------
    // Read path (render threads)
    // -----------------------------------------------------------------------

    /**
     * Returns the number of frequency bands per window.
     */
    public int getBandCount() {
        return bandCount;
    }

    /**
     * Returns the sample rate this timeline was built from, in Hz.
     */
    public float getSampleRate() {
        return sampleRate;
    }

    /**
     * Returns the number of source frames represented by one window.
     */
    public int getFramesPerWindow() {
        return framesPerWindow;
    }

    /**
     * Returns the maximum number of windows this timeline will store.
     */
    public int getMaxWindows() {
        return maxWindows;
    }

    /**
     * Returns the number of windows currently stored.
     */
    public synchronized int getWindowCount() {
        return windowCount;
    }

    /**
     * Returns the duration covered by the stored windows, in milliseconds.
     * <p>
     * This is an estimate while the decode pass is still running, and exact once it has finished.
     * </p>
     */
    public synchronized long getDurationMillis() {
        return (long) (millisPerWindow() * windowCount);
    }

    /**
     * Fills {@code dest} with the normalized (0..1) band energies at the given playback position.
     * <p>
     * The position is mapped to the nearest window at or before it. Positions before the start of
     * the data clamp to the first window; positions past the end clamp to the last window, so a
     * visualizer scrubbing beyond the analyzed portion still renders something rather than going
     * blank. An empty timeline yields all zeros.
     * </p>
     * <p>
     * If {@code dest} is longer than the band count, the extra entries are zeroed. If it is shorter,
     * only the first {@code dest.length} bands are written. A null {@code dest} is ignored.
     * </p>
     *
     * @param dest           Caller-supplied array to fill. Never replaced, never allocated here.
     * @param positionMillis Playback position in milliseconds.
     */
    public synchronized void getSpectrum(float[] dest, long positionMillis) {
        if (dest == null) {
            return;
        }
        for (int i = 0; i < dest.length; i++) {
            dest[i] = 0f;
        }
        if (windowCount == 0) {
            return;
        }

        int index = resolveWindowIndex(positionMillis);
        int offset = index * stride;
        int limit = Math.min(dest.length, bandCount);
        for (int band = 0; band < limit; band++) {
            dest[band] = windowData[offset + band] / QUANTIZATION_SCALE;
        }
    }

    /**
     * Returns the overall RMS level at the given playback position, normalized to 0..1.
     * Returns zero if no data is available.
     */
    public synchronized float getLevel(long positionMillis) {
        if (windowCount == 0) {
            return 0f;
        }
        int offset = resolveWindowIndex(positionMillis) * stride;
        return windowData[offset + bandCount] / QUANTIZATION_SCALE;
    }

    /**
     * Returns the mean energy of the lowest third of the spectrum at the given position, 0..1.
     */
    public synchronized float getBass(long positionMillis) {
        return getGroupedEnergy(positionMillis, 0);
    }

    /**
     * Returns the mean energy of the middle third of the spectrum at the given position, 0..1.
     */
    public synchronized float getMid(long positionMillis) {
        return getGroupedEnergy(positionMillis, 1);
    }

    /**
     * Returns the mean energy of the highest third of the spectrum at the given position, 0..1.
     */
    public synchronized float getTreble(long positionMillis) {
        return getGroupedEnergy(positionMillis, 2);
    }

    /**
     * True once the decode pass has covered the whole track (or has hit the window ceiling).
     */
    public boolean isComplete() {
        return complete;
    }

    /**
     * Returns this timeline's generation counter.
     * <p>
     * The counter starts at zero and is incremented by {@link #reset()}. A consumer that captures
     * the generation before reading and compares it afterwards can detect that the timeline was
     * rebuilt underneath it, and discard the frame instead of rendering stale data.
     * </p>
     */
    public long getGeneration() {
        return generation;
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    /**
     * Returns the index of the window covering the given position, clamped to the stored range.
     * Callers must hold the monitor and must have already checked that data exists.
     */
    private int resolveWindowIndex(long positionMillis) {
        double millisPerWindow = millisPerWindow();
        long index = (long) Math.floor(positionMillis / millisPerWindow);
        if (index < 0) {
            return 0;
        }
        return (int) Math.min(index, windowCount - 1);
    }

    /**
     * Mean energy of one of the three spectral groups (bass / mid / treble) at the given position.
     *
     * @param group 0 for bass, 1 for mid, 2 for treble.
     */
    private float getGroupedEnergy(long positionMillis, int group) {
        if (windowCount == 0) {
            return 0f;
        }

        // Derive each group's boundaries from the band count itself, so the three groups
        // always tile the band range exactly (disjoint and exhaustive) for any band count.
        // The previous groupSize-based approach (groupSize = bandCount / 3, with treble
        // taking whatever remained) misbehaved in two ways: for bandCount < 3 it collapsed
        // to groupSize == 0, leaving bass and mid permanently silent while treble swallowed
        // every band - so low-frequency energy was reported as treble. And for any band
        // count it dumped the whole remainder into treble (32 bands split 10/10/12), where
        // the boundaries here distribute it more evenly (32 splits 10/11/11). With fewer
        // bands than groups, some groups necessarily stay empty - two bands cannot fill
        // three groups - but every band that exists still lands in exactly one group.
        int start = (int) ((long) bandCount * group / 3);
        int end = (int) ((long) bandCount * (group + 1) / 3);

        if (start >= end) {
            return 0f;
        }

        int offset = resolveWindowIndex(positionMillis) * stride;
        float sum = 0f;
        for (int band = start; band < end; band++) {
            sum += windowData[offset + band];
        }
        return (sum / (end - start)) / QUANTIZATION_SCALE;
    }

    private double millisPerWindow() {
        return framesPerWindow * 1000.0 / sampleRate;
    }

    private void ensureCapacity(int requiredWindows) {
        if (requiredWindows * stride <= windowData.length) {
            return;
        }
        int newCapacity = Math.min(maxWindows, Math.max(requiredWindows, windowData.length / stride * 2));
        short[] grown = new short[newCapacity * stride];
        System.arraycopy(windowData, 0, grown, 0, windowData.length);
        windowData = grown;
    }

    private static short quantize(float value) {
        if (Float.isNaN(value)) {
            return 0;
        }
        float clamped = Math.max(0f, Math.min(1f, value));
        return (short) Math.round(clamped * QUANTIZATION_SCALE);
    }
}