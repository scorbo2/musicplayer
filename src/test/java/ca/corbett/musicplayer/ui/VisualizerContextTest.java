package ca.corbett.musicplayer.ui;

import org.junit.jupiter.api.Test;

import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.Rectangle;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the {@link VisualizerContext} population contract from Issue #131: every field the
 * render loop supplies must be readable through its getters, the nullable fields must actually
 * tolerate null, and the fields that must never be null (audio, waveform, graphics) must reject
 * their absence loudly rather than producing a context that blows up mid-frame inside a
 * third-party visualizer.
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class VisualizerContextTest {

    @Test
    void constructor_withAllFields_shouldExposeEveryFieldThroughGetters() {
        // GIVEN graphics, a track snapshot, analysis/waveform views, a snapshot generation, a
        // graphics configuration, and a full set of frame timing values:
        Graphics2D graphics = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB).createGraphics();
        VisualizationTrackInfo trackInfo = new VisualizationTrackInfo.Builder()
            .title("Test Track")
            .artist("Test Artist")
            .build();
        AudioAnalysis audio = new SpectrumAudioAnalysis(null);
        WaveformAccess waveform = new WaveformPeaksAccess(null);
        long generation = 7L;
        GraphicsConfiguration configuration = new StubGraphicsConfiguration();
        long frameTimeNanos = 123_456_789L;
        double deltaTimeSeconds = 0.025;
        long frameCount = 41;

        // WHEN we build a context from them:
        VisualizerContext context = new VisualizerContext(graphics, trackInfo, audio, waveform,
                                                          generation, configuration, frameTimeNanos,
                                                          deltaTimeSeconds, frameCount, 1920, 1080);

        // THEN every getter should hand back exactly what went in:
        assertSame(graphics, context.getGraphics());
        assertSame(trackInfo, context.getTrackInfo());
        assertSame(audio, context.getAudio());
        assertSame(waveform, context.getWaveform());
        assertEquals(generation, context.getGeneration());
        assertSame(configuration, context.getGraphicsConfiguration());
        assertEquals(frameTimeNanos, context.getFrameTimeNanos());
        assertEquals(deltaTimeSeconds, context.getDeltaTimeSeconds());
        assertEquals(frameCount, context.getFrameCount());
        assertEquals(1920, context.getWidth());
        assertEquals(1080, context.getHeight());
    }

    @Test
    void constructor_withNullTrackInfo_shouldBeAcceptedAndReportNull() {
        // GIVEN everything except a track - the "nothing is playing" state, which the legacy
        // contract has always allowed:
        Graphics2D graphics = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).createGraphics();

        // WHEN we build a context with a null trackInfo and a null graphicsConfiguration:
        VisualizerContext context = new VisualizerContext(graphics, null,
                                                          new SpectrumAudioAnalysis(null),
                                                          new WaveformPeaksAccess(null),
                                                          1L, null, 0L, 0.0, 0L, 8, 8);

        // THEN the nullable fields should report null rather than throwing:
        assertNull(context.getTrackInfo());
        assertNull(context.getGraphicsConfiguration());

        // AND the never-null fields should still be present (the neutral instances are usable):
        assertNotNull(context.getAudio());
        assertNotNull(context.getWaveform());
    }

    @Test
    void constructor_withNullGraphics_shouldThrowNullPointerException() {
        // GIVEN no graphics at all:
        // WHEN we try to build a context,
        // THEN we should get a NullPointerException naming the field, so the failure points at
        // the render loop's construction site instead of surfacing deep inside a visualizer:
        assertThrows(NullPointerException.class, () -> new VisualizerContext(null, null,
                                                                              new SpectrumAudioAnalysis(null),
                                                                              new WaveformPeaksAccess(null),
                                                                              1L, null, 0L, 0.0, 0L, 8, 8));
    }

    @Test
    void constructor_withNullAudioOrWaveform_shouldThrowNullPointerException() {
        // GIVEN graphics but no audio analysis view:
        Graphics2D graphics = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).createGraphics();
        SpectrumAudioAnalysis audio = new SpectrumAudioAnalysis(null);

        // WHEN we build a context with a null audio view,
        // THEN it should be rejected - the context guarantees non-null audio/waveform so
        // visualizers never have to null-check them:
        assertThrows(NullPointerException.class, () -> new VisualizerContext(graphics, null, null,
                                                                              new WaveformPeaksAccess(null),
                                                                              1L, null, 0L, 0.0, 0L, 8, 8));

        // AND the same should hold for a null waveform view:
        assertThrows(NullPointerException.class, () -> new VisualizerContext(graphics, null, audio, null,
                                                                              1L, null, 0L, 0.0, 0L, 8, 8));
    }

    /**
     * A {@link GraphicsConfiguration} that exists only to be passed through and compared by
     * reference. VisualizerContext never calls into it, so every method throwing is the honest
     * behavior for a stub - and it keeps this test independent of any display being present.
     */
    private static final class StubGraphicsConfiguration extends GraphicsConfiguration {

        @Override
        public GraphicsDevice getDevice() {
            throw new UnsupportedOperationException("Stub configuration");
        }

        @Override
        public ColorModel getColorModel() {
            throw new UnsupportedOperationException("Stub configuration");
        }

        @Override
        public ColorModel getColorModel(int pixel) {
            throw new UnsupportedOperationException("Stub configuration");
        }

        @Override
        public AffineTransform getDefaultTransform() {
            throw new UnsupportedOperationException("Stub configuration");
        }

        @Override
        public AffineTransform getNormalizingTransform() {
            throw new UnsupportedOperationException("Stub configuration");
        }

        @Override
        public Rectangle getBounds() {
            throw new UnsupportedOperationException("Stub configuration");
        }
    }
}