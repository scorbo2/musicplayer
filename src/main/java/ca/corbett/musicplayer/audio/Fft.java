package ca.corbett.musicplayer.audio;

/**
 * A small, dependency-free iterative radix-2 (Cooley-Tukey) FFT.
 * <p>
 * The JDK ships no FFT, and the design constraints for the audio-reactive visualizer work
 * (design doc §3, Goal 1) rule out JNI or any shipped native binary. This is therefore a
 * hand-rolled transform: in-place, power-of-two sized, with the twiddle factors and the
 * bit-reversal permutation precomputed once at construction so that {@link #transform} is
 * pure arithmetic.
 * </p>
 * <p>
 * This class is deliberately package-private. It is an implementation detail of
 * {@link SpectrumAnalyzer}, not part of our public or extension-facing API - design doc §3.5
 * asks us to expose "the smallest useful feature set" to callers.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
final class Fft {

    private final int size;
    private final int halfSize;

    /**
     * Twiddle factors {@code exp(-2*pi*i*k/size)} for k in [0, size/2), stored as separate
     * real and imaginary arrays. Splitting them out keeps the inner butterfly free of
     * complex-number object allocation.
     */
    private final double[] twiddleRe;
    private final double[] twiddleIm;

    /** Maps each input index to the index its bits are reversed into. */
    private final int[] bitReversal;

    /**
     * Creates a transform of the given size.
     *
     * @param size The transform size. Must be a power of two and at least 2.
     * @throws IllegalArgumentException If the size is not a power of two, or is less than 2.
     */
    Fft(int size) {
        if (size < 2 || Integer.bitCount(size) != 1) {
            throw new IllegalArgumentException("FFT size must be a power of two >= 2, but was: " + size);
        }
        this.size = size;
        this.halfSize = size / 2;
        this.twiddleRe = new double[halfSize];
        this.twiddleIm = new double[halfSize];
        for (int k = 0; k < halfSize; k++) {
            double angle = -2.0 * Math.PI * k / size;
            twiddleRe[k] = Math.cos(angle);
            twiddleIm[k] = Math.sin(angle);
        }
        this.bitReversal = createBitReversalTable(size);
    }

    /**
     * Returns the size of this transform.
     */
    int getSize() {
        return size;
    }

    /**
     * Computes the in-place discrete Fourier transform of the given signal.
     * <p>
     * Both arrays are overwritten with their transformed contents and must each be exactly
     * {@link #getSize()} elements long. For real-valued input, only the first
     * {@code size/2 + 1} bins carry unique information (the rest are the mirror image), but
     * the full transform is computed anyway because it is simpler and the cost is negligible.
     * </p>
     *
     * @param real The real part of the input signal, replaced by the real part of the spectrum.
     * @param imag The imaginary part of the input signal (normally all zeros), replaced by the
     *             imaginary part of the spectrum.
     * @throws IllegalArgumentException If either array is null or is not the expected size.
     */
    void transform(double[] real, double[] imag) {
        if (real == null || imag == null || real.length != size || imag.length != size) {
            throw new IllegalArgumentException(
                "Both arrays must be non-null and exactly " + size + " elements long");
        }

        // Stage 1: reorder the samples so that the iterative butterflies below can work on
        // adjacent pairs. Without this, the algorithm produces garbage.
        permuteForBitReversal(real, imag);

        // Stage 2: log2(size) rounds of butterflies, each merging already-transformed halves.
        for (int stageSize = 2; stageSize <= size; stageSize <<= 1) {
            int halfStage = stageSize / 2;
            int twiddleStep = size / stageSize;
            for (int blockStart = 0; blockStart < size; blockStart += stageSize) {
                for (int j = 0; j < halfStage; j++) {
                    int twiddleIndex = j * twiddleStep;
                    double wr = twiddleRe[twiddleIndex];
                    double wi = twiddleIm[twiddleIndex];

                    int evenIndex = blockStart + j;
                    int oddIndex = evenIndex + halfStage;

                    double transRe = real[oddIndex] * wr - imag[oddIndex] * wi;
                    double transIm = real[oddIndex] * wi + imag[oddIndex] * wr;

                    real[oddIndex] = real[evenIndex] - transRe;
                    imag[oddIndex] = imag[evenIndex] - transIm;
                    real[evenIndex] += transRe;
                    imag[evenIndex] += transIm;
                }
            }
        }
    }

    private void permuteForBitReversal(double[] real, double[] imag) {
        for (int i = 0; i < size; i++) {
            int reversed = bitReversal[i];
            if (reversed > i) {
                double tempReal = real[i];
                real[i] = real[reversed];
                real[reversed] = tempReal;

                double tempImag = imag[i];
                imag[i] = imag[reversed];
                imag[reversed] = tempImag;
            }
        }
    }

    /**
     * Builds the bit-reversal permutation table for a power-of-two sized transform. For example,
     * with size 8, index 1 (binary 001) maps to index 4 (binary 100).
     */
    private static int[] createBitReversalTable(int size) {
        int bitCount = Integer.numberOfTrailingZeros(size);
        int[] table = new int[size];
        for (int i = 0; i < size; i++) {
            // Reverse the low "bitCount" bits of i, then shift them back down into place.
            table[i] = Integer.reverse(i) >>> (32 - bitCount);
        }
        return table;
    }
}