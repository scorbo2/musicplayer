package ca.corbett.musicplayer.extensions.builtin;

import ca.corbett.musicplayer.ui.AudioAnalysis;
import ca.corbett.musicplayer.ui.PlaybackState;
import ca.corbett.musicplayer.ui.VisualizerContext;
import ca.corbett.musicplayer.ui.WaveformPeaksAccess;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Smoke/regression tests for the reference audio-reactive visualizer (Issue #132).
 * <p>
 * The contract these tests defend is the one the application promises every visualizer:
 * <em>renderFrame must never throw, and it must never black-screen</em> - not when real analysis
 * data flows, and not when it doesn't. The pixel assertions additionally pin down that the output
 * is genuinely driven by the spectrum data (the bars react), which is the whole point of the
 * visualizer.
 * </p>
 * <p>
 * Two deliberate test-design choices, both in service of keeping this a lightweight headless test:
 * </p>
 * <ul>
 * <li>Hand-rolled {@link AudioAnalysis} stubs instead of the real {@code SpectrumAudioAnalysis}:
 * the ticket requires exercising {@code isAvailable()==true} with plausible data, and the real
 * implementation reports unavailability unless it is backed by a decoded {@code SpectrumTimeline}.
 * A stub pins the behavior we want to test, directly.</li>
 * <li>{@code initialize()} is not called: it reads configuration through {@code AppConfig}, which
 * would drag in the real user settings file and a scan of the real extension jar directory - side
 * effects a unit test should never have. {@code renderFrame()} is deliberately robust when
 * initialize() hasn't run (default bar color, lazily-sized scratch buffers), which is exactly what
 * makes this test possible.</li>
 * </ul>
 *
 * @author scorbo2
 * @since 2026-12-23
 */
class SpectrumBarsVisualizerTest {

    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** The standard analysis band count (SpectrumAnalyzer.DEFAULT_BAND_COUNT). */
    private static final int BAND_COUNT = 32;

    /** Pure black, as produced by getRGB() on an opaque TYPE_INT_RGB background. */
    private static final int BLACK_RGB = new Color(0, 0, 0).getRGB();

    @Test
    void renderFrame_withAvailableAudioAnalysis_shouldRenderBarsWithoutThrowing() {
        // GIVEN the reference visualizer and a stub that reports real, available analysis data:
        ExtraVisualizers.SpectrumBarsVisualizer visualizer = new ExtraVisualizers.SpectrumBarsVisualizer();
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        VisualizerContext context = newContext(graphics, availableStubWithRampSpectrum());

        // WHEN we render several frames - the repeat is deliberate: it exercises the decay
        // envelope across multiple deltas, not just the instant-attack first frame.
        // THEN nothing should throw (one misbehaving frame must never be able to kill the
        // animation loop; Issue #107 established that isolation, and the visualizer must not be
        // the thing that exploits it):
        assertDoesNotThrow(() -> {
            for (int frame = 0; frame < 5; frame++) {
                visualizer.renderFrame(context);
            }
        });

        // AND the screen should not be a black void - with energy in the spectrum, bars must be
        // visible somewhere (design doc §3.7: never black-screen):
        assertTrue(hasAnyLitPixel(image),
                   "Expected visible bars when audio analysis is available, but the frame was entirely black");
    }

    @Test
    void renderFrame_withUnavailableAudioAnalysis_shouldRenderStandbyFrameWithoutThrowing() {
        // GIVEN the reference visualizer and a stub reporting no analysis data - the state the app
        // is in before the decode pass finishes, with playback stopped, or with no track at all:
        ExtraVisualizers.SpectrumBarsVisualizer visualizer = new ExtraVisualizers.SpectrumBarsVisualizer();
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        VisualizerContext context = newContext(graphics, new StubAudioAnalysis(false, null));

        // WHEN we render a frame,
        // THEN it must not throw (the neutral path is a contract path, not an error path):
        assertDoesNotThrow(() -> visualizer.renderFrame(context));

        // AND it must still render a defined standby frame rather than a black screen: the idle
        // floor keeps every bar as a visible stub along the center line (design doc §3.7):
        assertTrue(hasAnyLitPixel(image),
                   "Expected the idle standby bars when audio analysis is unavailable, but the frame was entirely black");
    }

    @Test
    void renderFrame_withSpectrumConcentratedInFirstBand_shouldLightThatBandsBarAndLeaveTheRestFlat() {
        // GIVEN a stub whose spectrum is full-scale in band 0 and silent everywhere else - the
        // most direct possible proof that what gets drawn comes from the spectrum data:
        float[] spikeOnlyInBandZero = new float[BAND_COUNT];
        spikeOnlyInBandZero[0] = 1.0f;
        ExtraVisualizers.SpectrumBarsVisualizer visualizer = new ExtraVisualizers.SpectrumBarsVisualizer();
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        VisualizerContext context = newContext(graphics, new StubAudioAnalysis(true, spikeOnlyInBandZero));

        // WHEN we render one frame (the envelope's attack is instant by design, so a single frame
        // is enough to see the full-scale bar),
        // THEN the leftmost bar should be lit well above the center line - band 0 at full scale
        // reaches ~90% of the way to the top of the screen:
        visualizer.renderFrame(context);
        assertTrue(isPixelLit(image, 10, 60),
                   "Expected the full-scale first band's bar to reach high above the center line");

        // AND the rightmost band (silent, energy 0) should show nothing above its idle stub -
        // the same height that was lit for band 0 must be black here:
        assertFalse(isPixelLit(image, 630, 60),
                   "Expected the silent last band to stay flat; the spectrum data is not driving the bars");

        // AND even the silent band should keep its idle stub visible at the center line, so the
        // equalizer never disappears entirely:
        assertTrue(isPixelLit(image, 630, HEIGHT / 2),
                   "Expected the silent band's idle stub to remain visible at the center line");
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Builds a frame context wired the way the render loop wires it, minus the track snapshot
     * (this visualizer renders purely from audio analysis, so a null trackInfo is both legal and
     * a useful assertion that it is never needed) and minus the graphics configuration (this
     * visualizer draws directly to the supplied surface and needs no offscreen images).
     */
    private static VisualizerContext newContext(Graphics2D graphics, AudioAnalysis audio) {
        return new VisualizerContext(graphics,
                                     null, // trackInfo
                                     audio,
                                     new WaveformPeaksAccess(null),
                                     0L, // generation: these tests render single frames
                                     null, // graphicsConfiguration
                                     System.nanoTime(),
                                     0.025, // one nominal HIGH-pacing frame
                                     0L,
                                     WIDTH,
                                     HEIGHT);
    }

    /** An available stub with a bass-heavy ramp: full-scale at band 0, decaying toward band N-1. */
    private static StubAudioAnalysis availableStubWithRampSpectrum() {
        float[] ramp = new float[BAND_COUNT];
        for (int i = 0; i < ramp.length; i++) {
            ramp[i] = 1.0f - ((float) i / ramp.length);
        }
        return new StubAudioAnalysis(true, ramp);
    }

    /** Returns true if any sampled pixel differs from the black background. */
    private static boolean hasAnyLitPixel(BufferedImage image) {
        // Sampling every 16th pixel is plenty for "is anything on screen at all", and keeps the
        // check cheap even if the test surface grows.
        for (int y = 0; y < image.getHeight(); y += 16) {
            for (int x = 0; x < image.getWidth(); x += 16) {
                if (isPixelLit(image, x, y)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPixelLit(BufferedImage image, int x, int y) {
        return image.getRGB(x, y) != BLACK_RGB;
    }

    /**
     * A minimal {@link AudioAnalysis} stub, built by hand rather than mocked so the test reads as
     * plainly as the visualizer it guards. The available variant serves a caller-supplied spectrum
     * template; the unavailable variant serves zeros for everything, exactly as the real contract
     * requires (never null, never throwing, neutral when unavailable).
     */
    private static final class StubAudioAnalysis implements AudioAnalysis {

        private final boolean available;
        private final float[] spectrumTemplate;

        StubAudioAnalysis(boolean available, float[] spectrumTemplate) {
            this.available = available;
            this.spectrumTemplate = spectrumTemplate;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public void getSpectrum(float[] dest) {
            Arrays.fill(dest, 0f);
            if (available && spectrumTemplate != null) {
                System.arraycopy(spectrumTemplate, 0, dest, 0, Math.min(dest.length, spectrumTemplate.length));
            }
        }

        @Override
        public int getBandCount() {
            return BAND_COUNT;
        }

        @Override
        public float getLevel() {
            return available ? 0.5f : 0f;
        }

        @Override
        public float getBass() {
            return available ? 0.8f : 0f;
        }

        @Override
        public float getMid() {
            return available ? 0.4f : 0f;
        }

        @Override
        public float getTreble() {
            return available ? 0.2f : 0f;
        }

        @Override
        public long getPositionMillis() {
            return 1000L;
        }

        @Override
        public PlaybackState getPlaybackState() {
            return available ? PlaybackState.PLAYING : PlaybackState.STOPPED;
        }
    }
}