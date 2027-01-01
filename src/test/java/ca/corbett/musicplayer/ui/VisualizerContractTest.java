package ca.corbett.musicplayer.ui;

import org.junit.jupiter.api.Test;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The backward-compatibility proof for the 5.0 visualizer contract (Issue #131, design doc §5.2).
 * <p>
 * Extensions are downloaded dynamically at runtime, so every 4.x jar in the wild overrides the
 * legacy abstract {@code renderFrame(Graphics2D, VisualizationTrackInfo)} method. The compatibility
 * invariant this test class defends is: <em>a visualizer that overrides only the legacy method must
 * still receive render calls, with the same graphics and track info it would have received before
 * 5.0</em>. The bridge that makes this possible is the default implementation of
 * {@link VisualizationManager.Visualizer#renderFrame(VisualizerContext)}, and these tests exercise
 * every side of it: legacy-only, new-API-only, both, and neither.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class VisualizerContractTest {

    @Test
    void renderFrame_withLegacyOnlyVisualizer_shouldBridgeToLegacyMethodWithSameArguments() {
        // GIVEN a visualizer written the 4.x way - it overrides only the legacy render method,
        // exactly like every dynamically downloaded extension jar does:
        LegacyOnlyVisualizer visualizer = new LegacyOnlyVisualizer();

        // AND a context carrying the graphics and track snapshot the render loop would supply:
        Graphics2D graphics = new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB).createGraphics();
        VisualizationTrackInfo trackInfo = new VisualizationTrackInfo.Builder().title("Bridged Track").build();
        VisualizerContext context = newContext(graphics, trackInfo);

        // WHEN the render loop invokes the new entry point on it:
        visualizer.renderFrame(context);

        // THEN the legacy method should have been invoked exactly once,
        assertEquals(1, visualizer.legacyCallCount,
                     "The bridge should invoke the legacy method exactly once per frame");

        // AND with the same graphics and track info the context carries - the legacy visualizer
        // has no way to know a context exists, and nothing in its behavior should change:
        assertSame(graphics, visualizer.lastGraphics, "The bridge should pass the context's graphics through");
        assertSame(trackInfo, visualizer.lastTrackInfo, "The bridge should pass the context's trackInfo through");
    }

    @Test
    void renderFrame_withNewApiOnlyVisualizer_shouldReceiveContext() {
        // GIVEN a visualizer written the 5.0 way - it overrides only the new context-based method
        // and provides no legacy implementation at all (possible because the legacy method is no
        // longer abstract; see the decision note in VisualizationManager.Visualizer):
        NewApiOnlyVisualizer visualizer = new NewApiOnlyVisualizer();

        // WHEN the render loop invokes the new entry point on it:
        VisualizerContext context = newContext(new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
                                                   .createGraphics(),
                                               new VisualizationTrackInfo.Builder().build());
        visualizer.renderFrame(context);

        // THEN it should have received the very context the loop built. Note that the bridge was
        // never involved: the loop calls the new entry point directly, and this visualizer
        // overrides it, so the default delegation to the legacy method never runs - the companion
        // test below pins that down with a visualizer that can observe both sides:
        assertSame(context, visualizer.lastContext);
    }

    @Test
    void renderFrame_withBothOverridden_shouldInvokeOnlyTheNewMethod() {
        // GIVEN a visualizer that overrides both methods (the bridge's default would otherwise
        // delegate downward, so this pins down which one the loop's call actually reaches):
        BothOverridingVisualizer visualizer = new BothOverridingVisualizer();

        // WHEN the render loop invokes the new entry point:
        visualizer.renderFrame(newContext(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
                                              .createGraphics(),
                                          new VisualizationTrackInfo.Builder().build()));

        // THEN only the new method should have run:
        assertEquals(1, visualizer.newMethodCalls);
        assertEquals(0, visualizer.legacyMethodCalls);
    }

    @Test
    void renderFrame_withVisualizerOverridingNeither_shouldNotThrow() {
        // GIVEN a visualizer that overrides neither render method - possible since 5.0 because
        // the legacy method carries a no-op default. It renders nothing, which is a degenerate
        // but well-defined outcome, and notably not a compile error or a runtime exception:
        VisualizationManager.Visualizer silentVisualizer = new VisualizationManager.Visualizer("Silent") {

            @Override
            public void initialize(int width, int height) {
            }

            @Override
            public void stop() {
            }
        };

        // WHEN the render loop invokes the new entry point on it,
        // THEN nothing should throw - one misbehaving visualizer must not be able to take down
        // the render loop's frame pipeline any more than a throwing one could (Issue #107):
        assertDoesNotThrow(() -> silentVisualizer.renderFrame(
            newContext(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).createGraphics(), null)));
    }

    @Test
    void renderFrame_legacyMethodShouldRemainBinaryCompatibleWithFourXSignature() {
        // GIVEN the legacy method's exact 4.x signature - if this test compiles, the signature
        // (parameter types, order, return type, and the fact that it is overridable as an
        // instance method of VisualizationManager.Visualizer) has not changed. That is the whole
        // basis on which pre-5.0 extension jars keep loading and rendering against 5.0:
        List<String> observedCalls = new ArrayList<>();
        VisualizationManager.Visualizer fourXStyle = new VisualizationManager.Visualizer("4.x style") {

            @Override
            public void initialize(int width, int height) {
            }

            @Override
            @SuppressWarnings("deprecation")
            public void renderFrame(Graphics2D g, VisualizationTrackInfo trackInfo) {
                observedCalls.add("legacy:" + (trackInfo == null ? "null" : trackInfo.getTitle()));
            }

            @Override
            public void stop() {
            }
        };

        // WHEN it is driven through the new entry point, as the render loop drives everything:
        fourXStyle.renderFrame(newContext(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).createGraphics(),
                                          new VisualizationTrackInfo.Builder().title("Legacy 4.x").build()));

        // THEN the legacy override should be what ran:
        assertEquals(1, observedCalls.size());
        assertEquals("legacy:Legacy 4.x", observedCalls.get(0));
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static VisualizerContext newContext(Graphics2D graphics, VisualizationTrackInfo trackInfo) {
        return new VisualizerContext(graphics, trackInfo,
                                     new SpectrumAudioAnalysis(null),
                                     new WaveformPeaksAccess(null),
                                     0L, // generation: these tests never compare two frames
                                     null, 0L, 0.025, 0L, 320, 240);
    }

    /** A visualizer written entirely against the pre-5.0 contract. */
    private static class LegacyOnlyVisualizer extends VisualizationManager.Visualizer {

        int legacyCallCount;
        Graphics2D lastGraphics;
        VisualizationTrackInfo lastTrackInfo;

        LegacyOnlyVisualizer() {
            super("Legacy only");
        }

        @Override
        public void initialize(int width, int height) {
        }

        @Override
        @SuppressWarnings("deprecation")
        public void renderFrame(Graphics2D g, VisualizationTrackInfo trackInfo) {
            legacyCallCount++;
            lastGraphics = g;
            lastTrackInfo = trackInfo;
        }

        @Override
        public void stop() {
        }
    }

    /** A visualizer written entirely against the 5.0 contract - no legacy implementation. */
    private static class NewApiOnlyVisualizer extends VisualizationManager.Visualizer {

        VisualizerContext lastContext;

        NewApiOnlyVisualizer() {
            super("New API only");
        }

        @Override
        public void initialize(int width, int height) {
        }

        @Override
        public void renderFrame(VisualizerContext context) {
            lastContext = context;
        }

        // The legacy method is intentionally NOT overridden here: that is the point. It must
        // remain possible to compile - and run - a visualizer that has never heard of it.

        @Override
        public void stop() {
        }
    }

    /** A visualizer that overrides both, to pin down which one the loop's call reaches. */
    private static class BothOverridingVisualizer extends VisualizationManager.Visualizer {

        int newMethodCalls;
        int legacyMethodCalls;

        BothOverridingVisualizer() {
            super("Both");
        }

        @Override
        public void initialize(int width, int height) {
        }

        @Override
        public void renderFrame(VisualizerContext context) {
            newMethodCalls++;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void renderFrame(Graphics2D g, VisualizationTrackInfo trackInfo) {
            legacyMethodCalls++;
        }

        @Override
        public void stop() {
        }
    }
}