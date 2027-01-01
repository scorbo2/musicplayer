package ca.corbett.musicplayer.extensions.builtin;

import ca.corbett.extras.image.animation.ImageScroller;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for issue #135: the AlbumArtVisualizer's async image loader used to be able to crash
 * (extreme-aspect images blowing up inside ImageScroller.setImage()) and, worse, any throwable
 * that escaped the loader thread before setImageData() ran left {@code isLoadInProgress} stuck
 * at true, permanently wedging the visualizer for the rest of the session.
 * <p>
 * Two families of tests live here:
 * </p>
 * <ul>
 * <li><b>Pure predicate tests</b> for {@code isSafeForScroller()}, the bounds check that stands
 * between loaded images and ImageScroller. This is the one genuinely pure seam in the class
 * (issue #135, "What" item 5), so it gets exhaustive coverage without any threads or files.</li>
 * <li><b>Loader tests</b> that drive the real {@code asyncImageLoad()} through reflection.
 * Everything else in this class is thread-bound, and {@code initialize()} reads AppConfig (real
 * user settings plus an extension-jar scan) which a unit test must never touch - so the tests
 * set up the two pieces of state the loader path needs (window dimensions and the scroller)
 * by hand, and reach the private loader members reflectively. The wedge regression is asserted
 * directly: after every failure path, {@code isLoadInProgress} must be false again.</li>
 * </ul>
 * <p>
 * One honest gap: the {@code catch (RuntimeException)} branch <em>inside the loader</em> (unchecked
 * decoder exceptions from third-party ImageIO SPI codecs) can't be triggered with the JDK's built-in
 * decoders - on Java 25 they wrap every malformed input we could conjure in an IOException -
 * and faking an SPI reader would mean permanently polluting the global ImageIO registry for the
 * whole test JVM. That branch funnels into the exact same placeholder fallback as the tested
 * IOException branch. The remaining Exception-family failure path - a throw from the handoff into
 * {@code ImageScroller.setImage()} - <b>is</b> covered, by handing the visualizer a scroller that
 * rejects everything (see
 * {@link #asyncImageLoad_withScrollerThatRejectsTheImage_shouldPublishPlaceholderAndClearFlag()}).
 * The wedge guarantee itself lives in loadAndPublish()'s finally block, which every failure test
 * here exercises.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-23
 */
class AlbumArtVisualizerTest {

    private static final int DISPLAY_WIDTH = 1920;
    private static final int DISPLAY_HEIGHT = 1080;

    /** Generous timeout for the async loader to finish; a wedge would blow past this. */
    private static final long LOAD_TIMEOUT_MILLIS = 5000;

    @TempDir
    Path tempDir;

    private Handler capturingHandler;

    @AfterEach
    void detachLogHandler() {
        if (capturingHandler != null) {
            Logger.getLogger(ExtraVisualizers.AlbumArtVisualizer.class.getName()).removeHandler(capturingHandler);
            capturingHandler = null;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Pure predicate: isSafeForScroller()
    // ------------------------------------------------------------------------------------------

    @Test
    void isSafeForScroller_withIssue135ReproOneByTwoThousandSource_shouldReject() {
        // GIVEN the exact repro from issue #135: a 1x2000 PNG in a 1920x1080 window.
        // WHEN the predicate mirrors ImageScroller's fit math (portrait: width pinned to the
        //      display, height follows the aspect ratio -> 1920 x 3,840,000),
        // THEN the result must be rejected before the scroller can attempt that allocation:
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(1, 2000, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withTwoThousandByOneLandscapeStrip_shouldReject() {
        // GIVEN the landscape mirror of the issue #135 repro (a 2000x1 strip):
        // the scroller fits by height here, so the width follows the aspect ratio instead
        // (2,160,000 x 1080). Same absurdity, other axis:
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(2000, 1, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withNormalAlbumArtDimensions_shouldAccept() {
        // GIVEN ordinary album-art and window dimensions in every orientation we care about,
        // THEN nothing may be rejected - the bounds check must not interfere with normal use:
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(1920, 1080, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(3000, 3000, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(800, 600, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(1024, 768, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withTinyPlaceholderImage_shouldAccept() {
        // GIVEN the 2x2 placeholder the loader falls back to: it is handed to the scroller
        // today (a 1920x1920 fit, well within bounds), and must stay acceptable - otherwise
        // every failure fallback would itself be rejected:
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(2, 2, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withPlausibleWidePanorama_shouldAccept() {
        // GIVEN a 5:1 panorama (fit width would be 5000 * 1080/1000 = 5400, well under the
        // 16384 cap): extreme-ish but legitimate art must survive the check:
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(5000, 1000, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withPortraitSource_shouldMirrorScrollerFitByWidthMath() {
        // GIVEN portrait sources, which the scroller fits by width (fit height = sourceHeight
        // * displayWidth / sourceWidth):
        // 100x800 -> fit height 15,360: under the cap, accept...
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(100, 800, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        // ...but 100x1000 -> fit height 19,200: over the cap, reject.
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(100, 1000, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withFitDimensionExactlyAtCap_shouldAccept() {
        // GIVEN a source whose fitted width lands exactly on the cap (16384x1080 in a
        // 1920x1080 window fits by height at 1:1, so fit width = 16384),
        // THEN the bound is inclusive:
        assertTrue(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(16384, 1080, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        // GIVEN one pixel past the cap,
        // THEN reject:
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(16385, 1080, DISPLAY_WIDTH, DISPLAY_HEIGHT));
    }

    @Test
    void isSafeForScroller_withDegenerateDimensions_shouldReject() {
        // GIVEN zero or negative source or display dimensions (which would drive the scroller's
        // fit math to zero, negative, or nonsense),
        // THEN reject everything - the predicate is the last line of defense, not a crash site:
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(0, 100, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(100, 0, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(0, 0, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(-5, 100, DISPLAY_WIDTH, DISPLAY_HEIGHT));
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(100, 100, 0, DISPLAY_HEIGHT));
        assertFalse(ExtraVisualizers.AlbumArtVisualizer.isSafeForScroller(100, 100, DISPLAY_WIDTH, -1));
    }

    // ------------------------------------------------------------------------------------------
    // Loader behavior: wedge regression, placeholder fallback, recovery, logging
    // ------------------------------------------------------------------------------------------

    @Test
    void asyncImageLoad_withCorruptImageFile_shouldClearLoadFlagAndFallBackToPlaceholder() throws Exception {
        // GIVEN a visualizer wired up for a 1920x1080 window, log capture attached,
        // AND a corrupt image file (a valid PNG truncated to a quarter of its bytes -
        // the decoder rejects it with an IOException):
        ExtraVisualizers.AlbumArtVisualizer viz = createBareVisualizer();
        List<LogRecord> records = attachLogCapture();
        File corruptPng = writeTruncatedPng("corrupt.png");

        // WHEN the async loader is pointed at the corrupt file and runs to completion,
        invokeAsyncImageLoad(viz, corruptPng);
        awaitLoadCompletion(viz);

        // THEN the load flag must be false again - a stuck flag is the issue #135 wedge,
        //      which would silence the visualizer for the rest of the session:
        assertFalse(isLoadInProgress(viz), "isLoadInProgress is still true after a corrupt load");
        // AND the visualizer must hold the tiny placeholder (not null: that would cause a
        //      per-frame retry storm; not the corrupt image either):
        assertEquals(2, viz.image.getWidth(), "expected the 2x2 placeholder after a failed load");
        assertEquals(2, viz.image.getHeight(), "expected the 2x2 placeholder after a failed load");
        // AND the scroller must still be alive and usable:
        assertNotNull(getImageScroller(viz).getImage(), "the scroller must survive a failed load");
        // AND a WARNING naming the offending file must have been logged:
        LogRecord warning = findWarningContaining(records, corruptPng.getAbsolutePath());
        assertNotNull(warning, "expected a WARNING log naming the corrupt file's path");
    }

    @Test
    void asyncImageLoad_withExtremeAspectRatioImage_shouldUsePlaceholderInsteadOfCrashingScroller() throws Exception {
        // GIVEN the issue #135 failure-mode-B repro as a real file: a valid 1x2000 PNG.
        // The old code handed this to ImageScroller.setImage(), which attempted a
        // 1920x3840000 allocation and died with NegativeArraySizeException - leaving the
        // extreme image sitting in the visualizer's image field:
        ExtraVisualizers.AlbumArtVisualizer viz = createBareVisualizer();
        List<LogRecord> records = attachLogCapture();
        File extremePng = writeImage("extreme.png", 1, 2000);

        // WHEN the async loader processes it,
        invokeAsyncImageLoad(viz, extremePng);
        awaitLoadCompletion(viz);

        // THEN the flag must be clear (no wedge),
        assertFalse(isLoadInProgress(viz), "isLoadInProgress is still true after an extreme-aspect load");
        // AND the visualizer must hold the placeholder, not the extreme image - proving the
        //      bounds check intercepted it before the scroller ever saw it:
        assertEquals(2, viz.image.getWidth(), "the extreme image must not reach the visualizer");
        assertEquals(2, viz.image.getHeight(), "the extreme image must not reach the visualizer");
        // AND the scroller must be intact:
        assertNotNull(getImageScroller(viz).getImage(), "the scroller must survive an extreme-aspect image");
        // AND a WARNING naming the file and the reason must have been logged:
        LogRecord warning = findWarningContaining(records, extremePng.getAbsolutePath());
        assertNotNull(warning, "expected a WARNING log naming the extreme-aspect file's path");
        assertTrue(warning.getMessage().contains("extreme aspect ratio"),
                   "expected the WARNING to explain the rejection, but got: " + warning.getMessage());
    }

    @Test
    void asyncImageLoad_afterCorruptLoad_shouldRecoverAndLoadTheNextImage() throws Exception {
        // GIVEN a visualizer whose first load (a corrupt file) failed and fell back to the
        // placeholder - the exact state that used to wedge the visualizer forever:
        ExtraVisualizers.AlbumArtVisualizer viz = createBareVisualizer();
        File corruptPng = writeTruncatedPng("corrupt-recovery.png");
        invokeAsyncImageLoad(viz, corruptPng);
        awaitLoadCompletion(viz);
        assertEquals(2, viz.image.getWidth(), "precondition: the corrupt load should have fallen back to the placeholder");

        // WHEN the next track's (valid, 100x80) image is loaded,
        File validPng = writeImage("valid.png", 100, 80);
        invokeAsyncImageLoad(viz, validPng);
        awaitLoadCompletion(viz);

        // THEN the visualizer must recover: the flag is clear and the real image is displayed
        //      (this is acceptance criterion 1 of issue #135 - recovery on the next track):
        assertFalse(isLoadInProgress(viz), "the visualizer must not stay wedged after a failed load");
        assertEquals(100, viz.image.getWidth(), "the next track's image should have loaded");
        assertEquals(80, viz.image.getHeight(), "the next track's image should have loaded");
    }

    @Test
    void asyncImageLoad_withNullFile_shouldClearLoadFlagAndUsePlaceholder() throws Exception {
        // GIVEN a visualizer with nothing to load (findImage() found no image file),
        ExtraVisualizers.AlbumArtVisualizer viz = createBareVisualizer();

        // WHEN the async loader is invoked with a null file,
        invokeAsyncImageLoad(viz, null);
        awaitLoadCompletion(viz);

        // THEN it must complete cleanly: flag clear, placeholder in place, nothing thrown:
        assertFalse(isLoadInProgress(viz), "isLoadInProgress is still true after a null-file load");
        assertEquals(2, viz.image.getWidth(), "expected the 2x2 placeholder after a null-file load");
        assertEquals(2, viz.image.getHeight(), "expected the 2x2 placeholder after a null-file load");
    }

    // ------------------------------------------------------------------------------------------
    // Harness helpers
    // ------------------------------------------------------------------------------------------

    /**
     * Stands in for the one Exception-family failure {@code loadImageWithFallback()} cannot
     * absorb: the handoff into {@code ImageScroller.setImage()} itself throwing.
     * <p>
     * The {@code armed} guard exists because ImageScroller calls its own (overridable)
     * {@code setImage()} from its constructor. Subclass field initializers do not run until the
     * superclass constructor returns, so the constructor's call sees {@code armed == false} and is
     * delegated to the base implementation; everything the visualizer asks for afterwards is
     * refused. A neat demonstration of why constructors should not call overridable methods.
     * </p>
     */
    private static class ScrollerThatRejectsEverything extends ImageScroller {
        private final boolean armed;

        ScrollerThatRejectsEverything() {
            super(blankImage(DISPLAY_WIDTH, DISPLAY_HEIGHT), DISPLAY_WIDTH, DISPLAY_HEIGHT);
            armed = true;
        }

        @Override
        public void setImage(BufferedImage image) {
            if (armed) {
                throw new IllegalStateException("simulated ImageScroller handoff failure");
            }
            super.setImage(image);
        }
    }

    @Test
    void asyncImageLoad_withScrollerThatRejectsTheImage_shouldPublishPlaceholderAndClearFlag() throws Exception {
        // GIVEN a visualizer whose scroller throws on every setImage() call, and a perfectly
        //      valid image file (so the failure cannot be blamed on the load itself):
        ExtraVisualizers.AlbumArtVisualizer viz = new ExtraVisualizers.AlbumArtVisualizer();
        viz.width = DISPLAY_WIDTH;
        viz.height = DISPLAY_HEIGHT;
        setFieldValue(viz, "imageScroller", new ScrollerThatRejectsEverything());
        List<LogRecord> records = attachLogCapture();
        File validPng = writeImage("valid-but-unpublishable.png", 100, 80);

        // WHEN the async loader processes it,
        invokeAsyncImageLoad(viz, validPng);
        awaitLoadCompletion(viz);

        // THEN the loader thread must not have died mid-publish: the flag is clear,
        assertFalse(isLoadInProgress(viz),
                    "isLoadInProgress is still true: the handoff failure escaped the loader");

        // AND the visualizer must land in the defined placeholder state, not the "half-published"
        //      state of holding an image its scroller never accepted:
        assertEquals(2, viz.image.getWidth(), "the rejected image must not stay in the visualizer");
        assertEquals(2, viz.image.getHeight(), "the rejected image must not stay in the visualizer");

        // AND the rejection must be diagnosable from the log:
        assertNotNull(findWarningContaining(records, "could not hand it to the image scroller"),
                      "expected a WARNING describing the failed scroller handoff");
    }

    /**
     * Creates an AlbumArtVisualizer with just enough state wired up for the loader path:
     * window dimensions and a real ImageScroller. initialize() is deliberately not called -
     * it reads AppConfig (real user settings plus an extension-jar scan), which a unit test
     * must never touch. The render loop always calls initialize() before renderFrame() in the
     * real application, so this partial setup is safe to exercise here.
     */
    private static ExtraVisualizers.AlbumArtVisualizer createBareVisualizer() {
        ExtraVisualizers.AlbumArtVisualizer viz = new ExtraVisualizers.AlbumArtVisualizer();
        viz.width = DISPLAY_WIDTH;
        viz.height = DISPLAY_HEIGHT;
        setFieldValue(viz, "imageScroller",
                      new ImageScroller(blankImage(DISPLAY_WIDTH, DISPLAY_HEIGHT), DISPLAY_WIDTH, DISPLAY_HEIGHT));
        return viz;
    }

    private static BufferedImage blankImage(int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, width, height);
        g.dispose();
        return img;
    }

    private File writeImage(String filename, int width, int height) throws IOException {
        File file = tempDir.resolve(filename).toFile();
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(img, "png", file);
        return file;
    }

    /** Writes a valid PNG, then truncates it to a quarter of its bytes so decoders reject it. */
    private File writeTruncatedPng(String filename) throws IOException {
        File file = tempDir.resolve(filename).toFile();
        ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", file);
        byte[] all = Files.readAllBytes(file.toPath());
        int truncatedLength = Math.max(8, all.length / 4);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(all, 0, truncatedLength);
        }
        return file;
    }

    private void invokeAsyncImageLoad(ExtraVisualizers.AlbumArtVisualizer viz, File imageFile) {
        try {
            Method method = ExtraVisualizers.AlbumArtVisualizer.class.getDeclaredMethod("asyncImageLoad", File.class);
            method.setAccessible(true);
            method.invoke(viz, imageFile);
        }
        catch (ReflectiveOperationException re) {
            throw new AssertionError("unable to invoke asyncImageLoad()", re);
        }
    }

    /**
     * Waits for the loader thread to finish, then asserts the flag is clear. A stuck flag is
     * the issue #135 wedge: the loader thread died before clearing it, and the visualizer
     * would never load another image for the rest of the session.
     */
    private static void awaitLoadCompletion(ExtraVisualizers.AlbumArtVisualizer viz) throws InterruptedException {
        long deadline = System.currentTimeMillis() + LOAD_TIMEOUT_MILLIS;
        while (isLoadInProgress(viz) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertFalse(isLoadInProgress(viz),
                    "isLoadInProgress is still true: the loader thread died without clearing the "
                            + "flag. This is the issue #135 wedge - the visualizer would never load "
                            + "another image for the rest of the session.");
    }

    private static boolean isLoadInProgress(ExtraVisualizers.AlbumArtVisualizer viz) {
        return (boolean) getFieldValue(viz, "isLoadInProgress");
    }

    private static ImageScroller getImageScroller(ExtraVisualizers.AlbumArtVisualizer viz) {
        return (ImageScroller) getFieldValue(viz, "imageScroller");
    }

    private static Object getFieldValue(Object target, String fieldName) {
        try {
            Field field = ExtraVisualizers.AlbumArtVisualizer.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        }
        catch (ReflectiveOperationException re) {
            throw new AssertionError("unable to read field '" + fieldName + "'", re);
        }
    }

    private static void setFieldValue(Object target, String fieldName, Object value) {
        try {
            Field field = ExtraVisualizers.AlbumArtVisualizer.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        }
        catch (ReflectiveOperationException re) {
            throw new AssertionError("unable to write field '" + fieldName + "'", re);
        }
    }

    private List<LogRecord> attachLogCapture() {
        List<LogRecord> records = new ArrayList<>();
        capturingHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger(ExtraVisualizers.AlbumArtVisualizer.class.getName()).addHandler(capturingHandler);
        return records;
    }

    private static LogRecord findWarningContaining(List<LogRecord> records, String text) {
        for (LogRecord record : records) {
            if (record.getLevel() == Level.WARNING && record.getMessage() != null && record.getMessage().contains(text)) {
                return record;
            }
        }
        return null;
    }
}