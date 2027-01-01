package ca.corbett.musicplayer.audio;

/**
 * Turns a stream of decoded PCM samples into per-window frequency-band energies.
 * <p>
 * This is the compute core behind {@link SpectrumTimeline}. It accepts interleaved samples,
 * downmixes them to mono, applies a Hann window, runs a {@link Fft}, and aggregates the
 * resulting magnitude spectrum into a fixed number of <em>logarithmically spaced</em> bands.
 * Log spacing is what makes the output look like music: human pitch perception is roughly
 * logarithmic, so equal-width linear bands waste most of their resolution on the top octave
 * and cram everything interesting into the bottom few.
 * </p>
 * <p>
 * Each completed window produces a callback carrying a {@code float[]} of normalized (0..1)
 * band energies plus an overall RMS level. The bands array is <em>reused</em> between calls to
 * keep the analysis allocation-free; consumers that need to keep a window must copy it.
 * </p>
 * <p>
 * Instances are not thread-safe. One analyzer belongs to one decode pass.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public class SpectrumAnalyzer {

    /**
     * Default transform size. 1024 samples is the design doc's suggested working point: at
     * 44.1 kHz that is ~23 ms of audio, fine-grained enough for beat-ish reactivity while
     * still costing only tens of microseconds per transform.
     */
    public static final int DEFAULT_FFT_SIZE = 1024;

    /**
     * Default number of output bands. The design doc (§10) leaves 32-vs-64 as an open question
     * and leans toward 64; we start at 32 because it halves the per-window storage cost and is
     * plenty for a bar-style visualizer. Changing it is a one-constant edit - nothing in the
     * API or the stored format depends on the specific value.
     */
    public static final int DEFAULT_BAND_COUNT = 32;

    /**
     * Lowest frequency the band mapping will consider. Anything below this is indistinguishable
     * from DC at our transform sizes, and including it would waste the bottom band on rumble.
     */
    private static final double MIN_FREQUENCY_HZ = 20.0;

    private final int fftSize;
    private final int hopSize;
    private final int bandCount;
    private final int channels;
    private final float sampleRate;

    private final Fft fft;
    private final double[] hannWindow;
    private final double[] fftReal;
    private final double[] fftImag;

    /** Mono (downmixed) samples waiting to complete the next window. */
    private final float[] monoBuffer;
    private int monoCount;

    /** Reused output array handed to the {@link WindowListener}. */
    private final float[] bandScratch;

    /** Precomputed inclusive-start / exclusive-end FFT bin range for each band. */
    private final int[] bandStartBin;
    private final int[] bandEndBin;

    /**
     * Scales a raw FFT magnitude into an approximate sample amplitude. A full-scale sine that
     * lands exactly on a bin centre produces a magnitude of {@code A * fftSize * gain / 2},
     * where {@code gain} is the window's coherent gain, so dividing by that quantity recovers A.
     */
    private final double amplitudeScale;

    /**
     * Creates an analyzer with the default FFT size, band count, and a 50% window overlap.
     *
     * @param sampleRate Sample rate of the source audio, in Hz.
     * @param channels   Channel count of the source audio (used for downmixing to mono).
     */
    public SpectrumAnalyzer(float sampleRate, int channels) {
        this(sampleRate, channels, DEFAULT_FFT_SIZE, DEFAULT_BAND_COUNT, DEFAULT_FFT_SIZE / 2);
    }

    /**
     * Creates an analyzer with the default FFT size and a 50% window overlap.
     *
     * @param sampleRate Sample rate of the source audio, in Hz. Must be positive.
     * @param channels   Channel count of the source audio. Must be at least 1.
     * @param fftSize    Transform size. Must be a power of two and at least 2.
     * @param bandCount  Number of output bands. Must be at least 1.
     * @throws IllegalArgumentException If any argument is out of range.
     */
    public SpectrumAnalyzer(float sampleRate, int channels, int fftSize, int bandCount) {
        this(sampleRate, channels, fftSize, bandCount, fftSize / 2);
    }

    /**
     * Creates an analyzer with an explicit window hop.
     *
     * @param sampleRate     Sample rate of the source audio, in Hz. Must be positive.
     * @param channels       Channel count of the source audio. Must be at least 1.
     * @param fftSize        Transform size. Must be a power of two and at least 2.
     * @param bandCount      Number of output bands. Must be at least 1.
     * @param framesPerWindow Samples between the start of one window and the next. Values above
     *                       {@code fftSize} are clamped to it, so a hop larger than the transform
     *                       degrades to no-overlap analysis rather than skipping audio.
     * @throws IllegalArgumentException If any argument is out of range.
     */
    public SpectrumAnalyzer(float sampleRate, int channels, int fftSize, int bandCount, int framesPerWindow) {
        // NaN and +Infinity both slip past a plain <= 0 check (NaN comparisons are always
        // false, and Infinity is not <= 0): a sample rate like that would otherwise poison
        // the band mapping with silently-wrong values instead of failing fast here.
        if (!Float.isFinite(sampleRate) || sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive and finite, but was: " + sampleRate);
        }
        if (channels < 1) {
            throw new IllegalArgumentException("channels must be >= 1, but was: " + channels);
        }
        if (bandCount < 1) {
            throw new IllegalArgumentException("bandCount must be >= 1, but was: " + bandCount);
        }
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.fftSize = fftSize;
        this.bandCount = bandCount;
        this.fft = new Fft(fftSize);
        this.hopSize = Math.max(1, Math.min(framesPerWindow, fftSize));

        this.hannWindow = createHannWindow(fftSize);
        this.fftReal = new double[fftSize];
        this.fftImag = new double[fftSize];
        this.monoBuffer = new float[fftSize];
        this.bandScratch = new float[bandCount];
        this.bandStartBin = new int[bandCount];
        this.bandEndBin = new int[bandCount];

        double coherentGain = 0;
        for (double coefficient : hannWindow) {
            coherentGain += coefficient;
        }
        coherentGain /= fftSize;
        this.amplitudeScale = 2.0 / (fftSize * coherentGain);

        computeBandMapping();
    }

    public int getBandCount() {
        return bandCount;
    }

    public int getFftSize() {
        return fftSize;
    }

    /**
     * Returns the number of samples between the start of one window and the start of the next.
     * <p>
     * This is the analyzer's update rate expressed in samples. It is also the value the matching
     * {@link SpectrumTimeline} must have been constructed with, so that playback positions can be
     * mapped back to the right window. {@link SpectrumTimelineBuilder} enforces that agreement.
     * </p>
     */
    public int getFramesPerWindow() {
        return hopSize;
    }

    public float getSampleRate() {
        return sampleRate;
    }

    /**
     * Feeds a block of interleaved samples into the analyzer, invoking the listener once for
     * every window that completes.
     * <p>
     * Samples are accumulated until a full window is available; anything left over is held for
     * the next call. A partial trailing <em>frame</em> (fewer samples than {@code channels})
     * cannot be decoded and is ignored, so callers should pass a whole number of frames.
     * </p>
     *
     * @param interleavedSamples Samples laid out frame by frame (L R L R ...).
     * @param offset             Index of the first sample to process.
     * @param sampleCount        Number of samples to process, starting at {@code offset}.
     * @param listener           Receives each completed window.
     * @throws IllegalArgumentException If the arguments describe an invalid range.
     */
    public void process(float[] interleavedSamples, int offset, int sampleCount, WindowListener listener) {
        if (interleavedSamples == null) {
            throw new IllegalArgumentException("interleavedSamples must not be null");
        }
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        if (offset < 0 || sampleCount < 0 || (long) offset + sampleCount > interleavedSamples.length) {
            throw new IllegalArgumentException("Invalid sample range: offset=" + offset
                                                       + ", count=" + sampleCount
                                                       + ", length=" + interleavedSamples.length);
        }

        int index = offset;
        int end = offset + sampleCount;
        while (index + channels <= end) {
            float sum = 0;
            for (int channel = 0; channel < channels; channel++) {
                sum += interleavedSamples[index++];
            }
            monoBuffer[monoCount++] = sum / channels;

            if (monoCount == fftSize) {
                analyzeWindow(listener);
                // Slide the window forward by one hop: drop the oldest samples and keep the
                // tail, which becomes the head of the next window.
                int retained = fftSize - hopSize;
                System.arraycopy(monoBuffer, hopSize, monoBuffer, 0, retained);
                monoCount = retained;
            }
        }
    }

    /**
     * Applies the analysis window, transforms, and reduces the spectrum to band energies.
     */
    private void analyzeWindow(WindowListener listener) {
        double sumSquares = 0;
        for (int i = 0; i < fftSize; i++) {
            float sample = monoBuffer[i];
            sumSquares += (double) sample * sample;
            fftReal[i] = sample * hannWindow[i];
            fftImag[i] = 0.0;
        }

        // RMS level of the raw (unwindowed) samples: this is "how loud is this moment", and
        // windowing it would distort the answer.
        float level = clamp01((float) Math.sqrt(sumSquares / fftSize));

        fft.transform(fftReal, fftImag);

        for (int band = 0; band < bandCount; band++) {
            // Peak magnitude within the band. We use the peak rather than the mean because a
            // tone concentrates its energy in one or two bins; averaging over a wide log band
            // would smear a strong signal down toward the noise floor.
            float peak = 0f;
            for (int bin = bandStartBin[band]; bin < bandEndBin[band]; bin++) {
                double real = fftReal[bin];
                double imag = fftImag[bin];
                float magnitude = (float) Math.sqrt(real * real + imag * imag) * (float) amplitudeScale;
                if (magnitude > peak) {
                    peak = magnitude;
                }
            }
            bandScratch[band] = clamp01(peak);
        }

        listener.onWindow(bandScratch, level);
    }

    /**
     * Maps each band to a range of FFT bins, spaced logarithmically between the minimum
     * frequency and Nyquist.
     */
    private void computeBandMapping() {
        int halfFft = fftSize / 2;
        double binWidthHz = (double) sampleRate / fftSize;
        double minFreq = Math.max(binWidthHz, MIN_FREQUENCY_HZ);
        double maxFreq = sampleRate / 2.0;

        for (int band = 0; band < bandCount; band++) {
            double low = minFreq * Math.pow(maxFreq / minFreq, band / (double) bandCount);
            double high = minFreq * Math.pow(maxFreq / minFreq, (band + 1) / (double) bandCount);

            // Bin 0 is DC and carries no useful audio information, so the mapping starts at 1.
            // endBin is exclusive, clamped to halfFft + 1 so the top bin (Nyquist) is included.
            int start = clampInt((int) Math.floor(low / binWidthHz), 1, halfFft);
            int end = clampInt((int) Math.ceil(high / binWidthHz), start + 1, halfFft + 1);

            bandStartBin[band] = start;
            bandEndBin[band] = end;
        }
    }

    /**
     * Builds a periodic Hann window. The periodic form ({@code cos(2*pi*n/N)}) is the right
     * choice for spectral analysis: its samples land exactly on the DFT's periodic grid, which
     * keeps the transform's leakage behaviour predictable.
     */
    private static double[] createHannWindow(int size) {
        double[] window = new double[size];
        for (int i = 0; i < size; i++) {
            window[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / size));
        }
        return window;
    }

    private static float clamp01(float value) {
        if (Float.isNaN(value)) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Receives the results of one completed analysis window.
     */
    public interface WindowListener {

        /**
         * Called once per window.
         *
         * @param bands Band energies normalized to 0..1. The array's length is
         *              {@link SpectrumAnalyzer#getBandCount()}. <strong>This array is reused</strong>
         *              across calls; copy it if you need to retain the window.
         * @param level Overall RMS level of the window, normalized to 0..1.
         */
        void onWindow(float[] bands, float level);
    }
}