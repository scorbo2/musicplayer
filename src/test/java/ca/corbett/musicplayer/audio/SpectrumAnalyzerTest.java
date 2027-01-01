package ca.corbett.musicplayer.audio;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the spectrum analysis core: windowing, transform, and log-spaced band aggregation.
 * <p>
 * The headline test is the sine wave. Feed the analyzer a pure tone at a known frequency and its
 * energy must land in the band that contains that frequency - that single property exercises the
 * FFT, the Hann window, the amplitude normalization, and the log-spaced band mapping all at once.
 * If any of those is wrong, the tone shows up in the wrong place or at the wrong level.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class SpectrumAnalyzerTest {

    /**
     * A sample rate chosen so that the FFT bin width divides evenly into the test frequencies.
     * At 40960 Hz with the default 1024-point transform, each bin is exactly 40 Hz wide, which
     * keeps the expected-band arithmetic in these tests free of rounding surprises.
     */
    private static final float TEST_SAMPLE_RATE = 40960f;
    private static final int TEST_FFT_SIZE = 1024;
    private static final int TEST_BAND_COUNT = 32;

    @Test
    void process_withPureSine_shouldPlaceEnergyInBandContainingThatFrequency() {
        // GIVEN an analyzer and one second of a 1000 Hz full-scale sine:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);
        List<float[]> windows = collectWindows(analyzer, samples);

        // WHEN we look at where the energy landed:
        float[] firstWindow = windows.get(0);
        int peakBand = indexOfMax(firstWindow);

        // THEN it should be in the band that contains 1000 Hz:
        assertEquals(expectedBandForFrequency(1000f), peakBand,
                     "A 1000 Hz tone should peak in its own band");
    }

    @Test
    void process_withSinesAtIncreasingFrequencies_shouldPlaceEnergyInIncreasingBands() {
        // GIVEN a sweep of tones upward through the spectrum:
        int previousPeak = -1;
        float[] frequencies = {200f, 800f, 3200f, 12800f};
        for (float frequency : frequencies) {
            // NOTE: a fresh analyzer per tone. The analyzer is a streaming processor and carries
            // unconsumed samples between calls, so reusing one instance would blend the tail of
            // the previous tone into the first window of the next.
            SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
            float[] samples = generateSine(40960, TEST_SAMPLE_RATE, frequency, 1.0f);
            int peak = indexOfMax(collectWindows(analyzer, samples).get(0));

            // THEN each successive tone should peak in a higher band than the last. This is the
            // property that log spacing exists to provide, and it holds even if the exact band
            // index arithmetic drifts.
            assertTrue(peak > previousPeak,
                       "Tone at " + frequency + " Hz should peak higher than the previous tone (got "
                           + peak + " after " + previousPeak + ")");
            previousPeak = peak;
        }
    }

    @Test
    void process_withPureSine_shouldConcentrateEnergyInThePeakBand() {
        // GIVEN a single strong tone:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);
        float[] window = collectWindows(analyzer, samples).get(0);

        // WHEN we compare the peak band against bands far away from it:
        int peakBand = indexOfMax(window);
        float peakValue = window[peakBand];
        float farBandValue = window[0];

        // THEN the energy should be concentrated, not smeared across the whole spectrum:
        assertTrue(peakValue > farBandValue * 4f,
                   "Peak band (" + peakValue + ") should dominate distant band (" + farBandValue + ")");
    }

    @Test
    void process_withFullScaleSine_shouldReportLevelNearSineRms() {
        // GIVEN a full-scale sine (amplitude 1.0):
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);
        List<Float> levels = new ArrayList<>();
        analyzer.process(samples, 0, samples.length, (bands, level) -> levels.add(level));

        // WHEN we check the reported RMS level:
        float level = levels.get(0);

        // THEN it should be close to 1/sqrt(2) ~ 0.707, which is the RMS of a unit sine. (The
        // window may not contain a whole number of cycles, so allow a little slack.)
        assertEquals(1.0f / (float) Math.sqrt(2.0), level, 0.05f,
                     "RMS level of a full-scale sine should be about 0.707");
    }

    @Test
    void process_withSilence_shouldReportZeroBandsAndLevel() {
        // GIVEN a run of pure silence:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = new float[40960];
        List<float[]> windows = collectWindows(analyzer, samples);
        List<Float> levels = new ArrayList<>();
        analyzer.process(samples, 0, samples.length, (bands, level) -> levels.add(level));

        // WHEN we inspect the results:
        for (float[] window : windows) {
            for (float value : window) {
                // THEN every band should be zero:
                assertEquals(0f, value, 1e-6f);
            }
        }
        for (float level : levels) {
            assertEquals(0f, level, 1e-6f);
        }
    }

    @Test
    void process_withStereoIdenticalChannels_shouldMatchMonoResult() {
        // GIVEN the same tone presented as mono and as stereo with identical channels:
        float[] monoSamples = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);
        float[] stereoSamples = toStereo(monoSamples);

        SpectrumAnalyzer monoAnalyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        SpectrumAnalyzer stereoAnalyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 2, TEST_FFT_SIZE, TEST_BAND_COUNT);

        float[] monoWindow = collectWindows(monoAnalyzer, monoSamples).get(0);
        float[] stereoWindow = collectWindows(stereoAnalyzer, stereoSamples).get(0);

        // WHEN we downmix the stereo pair, (L+R)/2 equals the original mono signal:
        for (int band = 0; band < monoWindow.length; band++) {
            // THEN the two should produce the same bands:
            assertEquals(monoWindow[band], stereoWindow[band], 1e-5f,
                         "Band " + band + " should match between mono and identical stereo");
        }
    }

    @Test
    void process_withStereoHalfOnOneChannel_shouldHalveTheLevel() {
        // GIVEN a stereo pair where only the left channel carries the tone:
        float[] monoSamples = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);
        float[] stereoSamples = new float[monoSamples.length * 2];
        for (int i = 0; i < monoSamples.length; i++) {
            stereoSamples[i * 2] = monoSamples[i]; // left
            stereoSamples[i * 2 + 1] = 0f;         // right silent
        }

        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 2, TEST_FFT_SIZE, TEST_BAND_COUNT);
        List<Float> levels = new ArrayList<>();
        analyzer.process(stereoSamples, 0, stereoSamples.length, (bands, level) -> levels.add(level));

        // WHEN we downmix, the tone is averaged with silence, halving its amplitude:
        assertEquals(0.5f / (float) Math.sqrt(2.0), levels.get(0), 0.05f,
                     "Half-amplitude tone should report half the RMS level");
    }

    @Test
    void process_withDifferentSampleRates_shouldStillMapBandsRelativeToNyquist() {
        // GIVEN analyzers at two different sample rates:
        float[] rates = {22050f, 44100f, 48000f};

        for (float rate : rates) {
            SpectrumAnalyzer analyzer = new SpectrumAnalyzer(rate, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
            // A tone at 1/8 of Nyquist, which is the same relative position at every rate:
            float frequency = rate / 8f;
            float[] samples = generateSine((int) rate, rate, frequency, 1.0f);

            float[] window = collectWindows(analyzer, samples).get(0);
            int peakBand = indexOfMax(window);

            // THEN the peak should land near the band for that relative frequency, and the result
            // should be sane (in range, with a clear peak):
            assertTrue(peakBand >= 0 && peakBand < TEST_BAND_COUNT, "Peak band out of range");
            assertEquals(expectedBandForFrequency(frequency, rate), peakBand, 1,
                         "Tone at 1/8 Nyquist of " + rate + " Hz should land near its expected band");
        }
    }

    @Test
    void process_withFewerSamplesThanOneWindow_shouldNotEmitAnyWindow() {
        // GIVEN fewer samples than a single transform window:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = new float[TEST_FFT_SIZE - 1];
        List<float[]> windows = collectWindows(analyzer, samples);

        // WHEN and THEN the analyzer should simply wait for more data rather than emitting a
        // partial (and therefore meaningless) window:
        assertTrue(windows.isEmpty(), "A partial window should not be emitted");
    }

    @Test
    void process_withPartialTrailingFrame_shouldIgnoreTheIncompleteFrame() {
        // GIVEN a stereo block whose sample count is not a whole number of frames:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 2, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = generateSine(4096, TEST_SAMPLE_RATE, 1000f, 1.0f);
        float[] interleaved = new float[samples.length * 2 + 1]; // one orphan sample at the end
        for (int i = 0; i < samples.length; i++) {
            interleaved[i * 2] = samples[i];
            interleaved[i * 2 + 1] = samples[i];
        }
        interleaved[interleaved.length - 1] = 1.0f;

        // WHEN we process it:
        List<float[]> windows = collectWindows(analyzer, interleaved);

        // THEN it should not throw, and the orphan sample should have been ignored rather than
        // decoded as a half-frame:
        assertTrue(windows.size() >= 1, "Should still analyze the complete frames");
    }

    @Test
    void process_withMultipleCalls_shouldCarrySamplesAcrossCalls() {
        // GIVEN an analyzer fed in small pieces:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] whole = generateSine(40960, TEST_SAMPLE_RATE, 1000f, 1.0f);

        List<float[]> wholeWindows = collectWindows(
            new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT), whole);

        List<float[]> windows = new ArrayList<>();
        int chunkSize = 997; // deliberately not a divisor of anything
        for (int offset = 0; offset < whole.length; offset += chunkSize) {
            int count = Math.min(chunkSize, whole.length - offset);
            analyzer.process(whole, offset, count,
                             (bands, level) -> windows.add(bands.clone()));
        }

        // WHEN we compare against feeding the same data in one go:
        assertEquals(wholeWindows.size(), windows.size(),
                     "Chunked feeding should produce the same number of windows");
        for (int i = 0; i < wholeWindows.size(); i++) {
            for (int band = 0; band < wholeWindows.get(i).length; band++) {
                assertEquals(wholeWindows.get(i)[band], windows.get(i)[band], 1e-6f,
                             "Window " + i + ", band " + band + " should match");
            }
        }
    }

    @Test
    void process_withNullArguments_shouldThrowIllegalArgumentException() {
        // GIVEN a valid analyzer and sample block:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(TEST_SAMPLE_RATE, 1, TEST_FFT_SIZE, TEST_BAND_COUNT);
        float[] samples = new float[2048];

        // WHEN and THEN bad arguments should be rejected rather than silently ignored:
        assertThrows(IllegalArgumentException.class,
                     () -> analyzer.process(null, 0, 10, (bands, level) -> { }));
        assertThrows(IllegalArgumentException.class,
                     () -> analyzer.process(samples, 0, 10, null));
        assertThrows(IllegalArgumentException.class,
                     () -> analyzer.process(samples, -1, 10, (bands, level) -> { }));
        assertThrows(IllegalArgumentException.class,
                     () -> analyzer.process(samples, 0, samples.length + 1, (bands, level) -> { }));
    }

    @Test
    void constructor_withInvalidArguments_shouldThrowIllegalArgumentException() {
        // WHEN and THEN out-of-range construction arguments should be rejected:
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(0f, 1));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(-1f, 1));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(44100f, 0));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(44100f, 1, 1024, 0));
        // A NaN sample rate slips past a plain <= 0 check, since NaN comparisons are always
        // false, and +Infinity is positive rather than <= 0:
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(Float.NaN, 1));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(Float.NaN, 1, 1024, 32, 512));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(Float.POSITIVE_INFINITY, 1));
        assertThrows(IllegalArgumentException.class, () -> new SpectrumAnalyzer(Float.POSITIVE_INFINITY, 1, 1024, 32, 512));
    }

    @Test
    void getters_shouldReportConfiguration() {
        // GIVEN an analyzer built with explicit settings:
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(48000f, 2, 2048, 16, 512);

        // WHEN and THEN it should report them back:
        assertEquals(16, analyzer.getBandCount());
        assertEquals(2048, analyzer.getFftSize());
        assertEquals(512, analyzer.getFramesPerWindow());
        assertEquals(48000f, analyzer.getSampleRate());
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static List<float[]> collectWindows(SpectrumAnalyzer analyzer, float[] samples) {
        List<float[]> windows = new ArrayList<>();
        analyzer.process(samples, 0, samples.length, (bands, level) -> windows.add(bands.clone()));
        return windows;
    }

    private static float[] generateSine(int sampleCount, float sampleRate, float frequencyHz, float amplitude) {
        float[] samples = new float[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            samples[i] = (float) (amplitude * Math.sin(2 * Math.PI * frequencyHz * i / sampleRate));
        }
        return samples;
    }

    private static float[] toStereo(float[] mono) {
        float[] stereo = new float[mono.length * 2];
        for (int i = 0; i < mono.length; i++) {
            stereo[i * 2] = mono[i];
            stereo[i * 2 + 1] = mono[i];
        }
        return stereo;
    }

    private static int indexOfMax(float[] values) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (values[i] > values[best]) {
                best = i;
            }
        }
        return best;
    }

    /**
     * Returns the band index that should contain the given frequency, derived independently from
     * the documented log-spaced mapping: bands tile the range from the minimum usable frequency to
     * Nyquist, each spanning an equal ratio rather than an equal number of Hz.
     */
    private static int expectedBandForFrequency(float frequencyHz) {
        return expectedBandForFrequency(frequencyHz, TEST_SAMPLE_RATE);
    }

    private static int expectedBandForFrequency(float frequencyHz, float sampleRate) {
        double binWidth = (double) sampleRate / TEST_FFT_SIZE;
        double minFreq = Math.max(binWidth, 20.0);
        double maxFreq = sampleRate / 2.0;
        double ratio = maxFreq / minFreq;
        int band = (int) Math.floor(TEST_BAND_COUNT * Math.log(frequencyHz / minFreq) / Math.log(ratio));
        return Math.max(0, Math.min(TEST_BAND_COUNT - 1, band));
    }
}