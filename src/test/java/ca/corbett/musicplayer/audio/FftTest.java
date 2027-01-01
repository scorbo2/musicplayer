package ca.corbett.musicplayer.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link Fft} against a naive, obviously-correct DFT.
 * <p>
 * The transform is hand-rolled, which means it is exactly the kind of code that can look right
 * while being subtly wrong (a flipped twiddle sign, an off-by-one in the bit-reversal table, that
 * sort of thing). Comparing against a brute-force O(n²) reference catches all of it. There is no
 * production consumer of {@link Fft} yet, so this test <em>is</em> the evidence that it works.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class FftTest {

    private static final double TOLERANCE = 1e-9;

    @Test
    void transform_withImpulseInput_shouldProduceFlatSpectrum() {
        // GIVEN an impulse: a single one followed by zeros:
        int size = 8;
        double[] real = new double[size];
        double[] imag = new double[size];
        real[0] = 1.0;

        // WHEN we transform it:
        new Fft(size).transform(real, imag);

        // THEN every bin should carry the same magnitude, because an impulse contains all
        // frequencies equally:
        for (int bin = 0; bin < size; bin++) {
            assertEquals(1.0, magnitude(real, imag, bin), TOLERANCE,
                         "Bin " + bin + " should have unit magnitude for an impulse input");
        }
    }

    @Test
    void transform_withConstantInput_shouldPutAllEnergyInDcBin() {
        // GIVEN a constant (DC) signal:
        int size = 16;
        double[] real = new double[size];
        double[] imag = new double[size];
        for (int i = 0; i < size; i++) {
            real[i] = 1.0;
        }

        // WHEN we transform it:
        new Fft(size).transform(real, imag);

        // THEN all the energy belongs in bin zero, and nowhere else:
        assertEquals(size, magnitude(real, imag, 0), TOLERANCE, "DC bin should sum the constant input");
        for (int bin = 1; bin < size; bin++) {
            assertEquals(0.0, magnitude(real, imag, bin), TOLERANCE,
                         "Bin " + bin + " should be empty for a DC input");
        }
    }

    @Test
    void transform_withKnownSignal_shouldMatchNaiveDft() {
        // GIVEN a signal with a couple of deliberate frequency components:
        int size = 16;
        double[] input = new double[size];
        for (int i = 0; i < size; i++) {
            input[i] = Math.cos(2 * Math.PI * 1 * i / size) + 0.5 * Math.sin(2 * Math.PI * 3 * i / size);
        }

        // WHEN we run both our transform and a brute-force reference:
        double[] real = input.clone();
        double[] imag = new double[size];
        new Fft(size).transform(real, imag);

        double[] referenceRe = new double[size];
        double[] referenceIm = new double[size];
        naiveDft(input, referenceRe, referenceIm);

        // THEN they should agree bin for bin:
        for (int bin = 0; bin < size; bin++) {
            assertEquals(referenceRe[bin], real[bin], TOLERANCE, "Real part mismatch at bin " + bin);
            assertEquals(referenceIm[bin], imag[bin], TOLERANCE, "Imaginary part mismatch at bin " + bin);
        }
    }

    @Test
    void transform_withSeveralSizes_shouldMatchNaiveDft() {
        // GIVEN several power-of-two sizes, to exercise the bit-reversal table at different widths:
        int[] sizes = {2, 4, 8, 32, 64, 256};

        for (int size : sizes) {
            double[] input = new double[size];
            for (int i = 0; i < size; i++) {
                // A deterministic pseudo-signal: no RNG, so a failure is reproducible.
                input[i] = Math.sin(i * 0.7) + 0.3 * Math.cos(i * 2.1);
            }

            double[] real = input.clone();
            double[] imag = new double[size];
            new Fft(size).transform(real, imag);

            double[] referenceRe = new double[size];
            double[] referenceIm = new double[size];
            naiveDft(input, referenceRe, referenceIm);

            // WHEN compared against the reference at each size:
            for (int bin = 0; bin < size; bin++) {
                // THEN they should agree:
                assertEquals(referenceRe[bin], real[bin], TOLERANCE,
                             "Size " + size + ", real mismatch at bin " + bin);
                assertEquals(referenceIm[bin], imag[bin], TOLERANCE,
                             "Size " + size + ", imaginary mismatch at bin " + bin);
            }
        }
    }

    @Test
    void transform_withNonPowerOfTwoSize_shouldThrowIllegalArgumentException() {
        // GIVEN sizes that are not powers of two:
        int[] invalidSizes = {0, 1, 3, 6, 12, 100, 1000};

        // WHEN and THEN each should be rejected up front, rather than producing garbage later:
        for (int size : invalidSizes) {
            assertThrows(IllegalArgumentException.class, () -> new Fft(size),
                         "Size " + size + " should not be accepted");
        }
    }

    @Test
    void transform_withWrongSizedArrays_shouldThrowIllegalArgumentException() {
        // GIVEN a transform of size 8:
        Fft fft = new Fft(8);

        // WHEN and THEN mismatched or null arrays should be rejected:
        assertThrows(IllegalArgumentException.class, () -> fft.transform(new double[4], new double[8]));
        assertThrows(IllegalArgumentException.class, () -> fft.transform(new double[8], new double[4]));
        assertThrows(IllegalArgumentException.class, () -> fft.transform(null, new double[8]));
        assertThrows(IllegalArgumentException.class, () -> fft.transform(new double[8], null));
    }

    @Test
    void transform_shouldConsumeAndReplaceInputArrays() {
        // GIVEN arrays that the caller still owns:
        int size = 8;
        double[] real = new double[size];
        double[] imag = new double[size];
        real[0] = 1.0;

        // WHEN we transform:
        new Fft(size).transform(real, imag);

        // THEN the arrays should have been modified in place, not silently reallocated:
        // (An impulse transforms to a flat unit-magnitude spectrum, so nothing should still be zero.)
        for (int bin = 1; bin < size; bin++) {
            assertTrue(real[bin] != 0.0 || imag[bin] != 0.0,
                       "Bin " + bin + " should have been written to");
        }
    }

    @Test
    void getSize_shouldReturnConfiguredSize() {
        assertEquals(8, new Fft(8).getSize());
        assertEquals(1024, new Fft(1024).getSize());
    }

    private static double magnitude(double[] real, double[] imag, int bin) {
        return Math.sqrt(real[bin] * real[bin] + imag[bin] * imag[bin]);
    }

    /**
     * Brute-force O(n²) reference DFT. Slow and obviously correct, which is the point: it is the
     * yardstick, not the implementation.
     */
    private static void naiveDft(double[] input, double[] realOut, double[] imagOut) {
        int size = input.length;
        for (int k = 0; k < size; k++) {
            double re = 0;
            double im = 0;
            for (int n = 0; n < size; n++) {
                double angle = -2 * Math.PI * k * n / size;
                re += input[n] * Math.cos(angle);
                im += input[n] * Math.sin(angle);
            }
            realOut[k] = re;
            imagOut[k] = im;
        }
    }
}