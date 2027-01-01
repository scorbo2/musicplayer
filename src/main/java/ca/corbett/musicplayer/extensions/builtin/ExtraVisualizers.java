package ca.corbett.musicplayer.extensions.builtin;

import ca.corbett.extensions.AppExtensionInfo;
import ca.corbett.extras.gradient.ColorSelectionType;
import ca.corbett.extras.image.ImageUtil;
import ca.corbett.extras.image.animation.ImageScroller;
import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.ColorProperty;
import ca.corbett.extras.properties.DecimalProperty;
import ca.corbett.extras.properties.EnumProperty;
import ca.corbett.extras.properties.IntegerProperty;
import ca.corbett.extras.properties.LabelProperty;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.Version;
import ca.corbett.musicplayer.actions.ReloadUIAction;
import ca.corbett.musicplayer.extensions.MusicPlayerExtension;
import ca.corbett.musicplayer.ui.AudioAnalysis;
import ca.corbett.musicplayer.ui.UIReloadable;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizationTrackInfo;
import ca.corbett.musicplayer.ui.VisualizerContext;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Provides some extra full-screen visualizations to supplement the boring built-in one.
 * These were copied from the old 1.x code.
 *
 * @author scorbo2
 * @since 2017 or so for most of these
 */
public class ExtraVisualizers extends MusicPlayerExtension implements UIReloadable {
    private final AppExtensionInfo info;

    private final RollingWaveVisualizer rollingWaves;
    private final AlbumArtVisualizer albumArtVisualizer;
    private final SpectrumBarsVisualizer spectrumBars;

    public ExtraVisualizers() {
        info = new AppExtensionInfo.Builder("Extra visualizers")
                .setAuthor("Steve Corbett")
                .setShortDescription("A collection of extra full-screen visualizers for MusicPlayer.")
                .setLongDescription("Enable this extension for an assortment of extra full-screen visualizers " +
                        "for MusicPlayer. These were taken from the old MusicPlayer 1.x project.")
                .setTargetAppName(Version.NAME)
                .setTargetAppVersion(Version.VERSION)
                .setReleaseNotes("[2025-03-29] for the MusicPlayer 2.0 release")
                .setVersion(Version.VERSION)
                .build();

        rollingWaves = new RollingWaveVisualizer();
        albumArtVisualizer = new AlbumArtVisualizer();
        spectrumBars = new SpectrumBarsVisualizer();
    }

    @Override
    public void loadJarResources() {
    }

    @Override
    public AppExtensionInfo getInfo() {
        return info;
    }

    @Override
    protected List<AbstractProperty> createConfigProperties() {
        List<AbstractProperty> props = new ArrayList<>();
        props.addAll(rollingWaves.getProperties());
        props.addAll(albumArtVisualizer.getProperties());
        props.addAll(spectrumBars.getProperties());
        return props;
    }

    @Override
    public void reloadUI() {
        albumArtVisualizer.reloadUI();
        spectrumBars.reloadUI();
    }

    @Override
    public void onActivate() {
        ReloadUIAction.getInstance().registerReloadable(this);
    }

    @Override
    public void onDeactivate() {
        ReloadUIAction.getInstance().unregisterReloadable(this);
    }

    @Override
    public List<VisualizationManager.Visualizer> getCustomVisualizers() {
        List<VisualizationManager.Visualizer> visualizers = new ArrayList<>();

        visualizers.add(rollingWaves);
        visualizers.add(albumArtVisualizer);
        visualizers.add(spectrumBars);

        return visualizers;
    }

    /**
     * This was actually the very first visualizer I wrote for MusicPlayer 1.0 back in 2017 or so.
     */
    public static class RollingWaveVisualizer extends VisualizationManager.Visualizer {

        public static final String NAME = "Rolling waves";
        private static final String startColorPropName = "Visualizers.Rolling Waves.General.startColor";
        private static final String endColorPropName = "Visualizers.Rolling Waves.endColor";
        private static final String directionPropName = "Visualizers.Rolling Waves.direction";
        private static final String wavelengthPropName = "Visualizers.Rolling Waves.wavelength";
        private static final String waveSpeedPropName = "Visualizers.Rolling Waves.waveSpeed";

        /**
         * Issue #129: motion is now driven by elapsed time rather than per-frame increments, so
         * the wave travels at the same speed regardless of the frame rate actually being achieved.
         * We anchor the conversion to the render loop's default HIGH pacing (25 ms per frame,
         * i.e. 40 fps) so the animation looks the same as the old frame-based code did on a
         * machine that was keeping up with the loop.
         */
        private static final float NOMINAL_FRAME_SECONDS = 0.025f;

        /**
         * Issue #129: clamp the per-frame delta so a long stall (GC pause, debugger breakpoint,
         * window occlusion) can't produce a huge catch-up jump when rendering resumes.
         */
        private static final float MAX_FRAME_DELTA_SECONDS = 0.25f;

        private Color startColor;
        private Color endColor;
        private DIRECTION direction;
        private int wavelength;
        private int waveSpeed;
        private Color[] gradientPrecompute;
        private BufferedImage buffer;
        // Issue #129: fractional (was int) and advanced by elapsed time, not by a fixed
        // amount per frame:
        private float gradientPosition;
        int width;
        int height;

        public static enum DIRECTION {
            HORIZONTAL("Horizontal"),
            VERTICAL("Vertical");

            private final String label;

            DIRECTION(String label) {
                this.label = label;
            }

            @Override
            public String toString() {
                return label;
            }
        }

        public RollingWaveVisualizer() {
            super(NAME);
        }

        public List<AbstractProperty> getProperties() {
            List<AbstractProperty> props = new ArrayList<>();
            props.add(LabelProperty.createLabel("Visualizers.Rolling Waves.label",
                    "<html>The " + NAME + " visualizer shows a gently rolling wave of<br>" +
                            "color gradients, moving either horizontally or vertically.</html>"
            ));
            props.add(new ColorProperty(startColorPropName, "Start color:", ColorSelectionType.SOLID)
                          .setSolidColor(Color.BLACK));
            props.add(new ColorProperty(endColorPropName, "End color:", ColorSelectionType.SOLID)
                          .setSolidColor(Color.BLUE));
            props.add(new EnumProperty<>(directionPropName, "Direction:", RollingWaveVisualizer.DIRECTION.HORIZONTAL));
            props.add(new IntegerProperty(wavelengthPropName, "Wavelength:", 500, 10, 16000, 10));
            props.add(new IntegerProperty(waveSpeedPropName, "Wave speed:", 2, 1, 8, 1));
            return props;
        }

        @Override
        public void initialize(int width, int height) {
            gradientPosition = 0;
            this.width = width;
            this.height = height;

            // Precompute the gradient colours to save time during the animation loop:
            startColor = ((ColorProperty)AppConfig.getInstance().getPropertiesManager()
                                                  .getProperty(startColorPropName)).getSolidColor();
            endColor = ((ColorProperty)AppConfig.getInstance().getPropertiesManager()
                                                .getProperty(endColorPropName)).getSolidColor();
            direction = ((EnumProperty<DIRECTION>) AppConfig.getInstance().getPropertiesManager().getProperty(directionPropName)).getSelectedItem();
            wavelength = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager().getProperty(wavelengthPropName)).getValue();
            waveSpeed = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager().getProperty(waveSpeedPropName)).getValue();
            int limit = wavelength;

            gradientPrecompute = new Color[limit * 2];
            for (int i = 0; i < limit * 2; i++) {

                // We need to figure out, on a scale of 0.0 to 1.0, where we are in the gradient.
                // This means from the beginning of the first trough, up to "limit" (which is the peak
                // of the gradient), and then on to the beginning of the next trough. So, 0.0 means we're
                // at the very start of the first trough, 0.5 means we're at the peak of the gradient,
                // and 1.0 means we're at the very end, or at the start of the next trough.
                float blend = (i < limit) ? ((float) i / limit) : ((float) ((limit * 2) - i) / limit);

                // Compute and cache that colour:
                gradientPrecompute[i] = interpolateColor(startColor, endColor, blend);
            }

            // Precompute the gradient image itself:
            int bufferWidth = direction == DIRECTION.HORIZONTAL ? limit * 2 : width;
            int bufferHeight = direction == DIRECTION.HORIZONTAL ? height : limit * 2;
            // Issue #129: interpolateColor() only ever produces opaque colours, so the alpha
            // channel of this buffer was pure waste (memory, and per-pixel compositing work):
            buffer = new BufferedImage(bufferWidth, bufferHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = (Graphics2D) buffer.createGraphics();
            for (int i = 0; i < limit * 2; i++) {
                graphics.setColor(gradientPrecompute[i]);
                // Draw a single slice of this gradient either vertically or horizontally:
                if (direction == DIRECTION.HORIZONTAL) {
                    graphics.drawLine(i, 0, i, height);
                } else {
                    graphics.drawLine(0, i, width, i);
                }
            }
            graphics.dispose();
        }

        /**
         * Invoked by the Application's animation loop to draw a single frame of the animation.
         * Issue #131: migrated to the context-based render entry point. The elapsed time used to
         * advance the wave position comes from the render loop's context (a monotonic delta shared
         * by every visualizer) instead of a private System.nanoTime() measurement, which is what
         * makes the animation travel at a consistent speed no matter what frame rate the
         * application happens to be achieving (Issue #129, design doc §4.5).
         *
         * @param context Everything needed to render this frame.
         */
        @Override
        public void renderFrame(VisualizerContext context) {
            Graphics2D graphics = context.getGraphics();

            // Issue #129/#131: work out how far along in the gradient we are, based on the time
            // that has actually elapsed since our previous frame. The context hands us the raw
            // delta; we still clamp it ourselves so a long stall (GC pause, debugger breakpoint,
            // window occlusion) can't produce a huge catch-up jump when rendering resumes:
            float elapsedSeconds = (float) context.getDeltaTimeSeconds();
            if (elapsedSeconds > MAX_FRAME_DELTA_SECONDS) {
                elapsedSeconds = MAX_FRAME_DELTA_SECONDS;
            }
            if (elapsedSeconds < 0) {
                elapsedSeconds = 0; // defensive; a delta between two monotonic timestamps shouldn't go backwards
            }

            // Grab our configuration values:
            int limit = wavelength;
            int speed = waveSpeed;

            // Note that we don't simply increment by one here, we want to increment by our
            // "speed" config field scaled by elapsed time. This allows the user to set a value
            // higher than one to make the animation "move" more rapidly, at a rate that is
            // independent of the achieved frame rate:
            gradientPosition += speed * elapsedSeconds / NOMINAL_FRAME_SECONDS;
            if (gradientPosition >= (limit * 2)) {
                gradientPosition %= (limit * 2);
            }
            int position = (int) gradientPosition;

            // If our gradient is horizontal, fill from left to right. Issue #129: the old code
            // drew the second tile explicitly and then started its tiling loop on that same
            // tile, drawing it twice. One tile up front, then loop for the rest:
            if (direction == DIRECTION.HORIZONTAL) {
                graphics.drawImage(buffer, -position, 0, null);
                for (int x = buffer.getWidth() - position; x < width; x += buffer.getWidth()) {
                    graphics.drawImage(buffer, x, 0, null);
                }
            }

            // Otherwise, fill from top to bottom:
            else {
                graphics.drawImage(buffer, 0, -position, null);
                for (int y = buffer.getHeight() - position; y < height; y += buffer.getHeight()) {
                    graphics.drawImage(buffer, 0, y, null);
                }
            }
        }

        @Override
        public void stop() {
            gradientPrecompute = null;
            buffer.flush();
            buffer = null;
        }

        /**
         * Computes a Color that is in between the given start and end, using the given blend.
         * The blend value is a float from 0.0 to 1.0 indicating the distance between start (0.0)
         * and end (1.0) colours. Examples:
         * <ul>
         * <li>interpolateColor(Black,White,0.0) : returns Black</li>
         * <li>interpolateColor(Black,White,1.0) : returns White</li>
         * <li>interpolateColor(Black,White,0.5) : returns Grey</li>
         * </ul>
         * Implementation note: stolen from StackOverflow.
         *
         * @param startColor The starting colour for the interpolation
         * @param endColor   The ending colour for the interpolation
         * @param blend      The position between start and end to interpolate (0=start, 1=end)
         * @return The interpolated color.
         */
        private Color interpolateColor(Color startColor, Color endColor, float blend) {
            // Make sure "blend" is in the range we expect and require:
            blend = (blend > 1.0) ? 1.0f : blend;
            blend = (blend < 0.0) ? 0.0f : blend;

            // Take the inverse of the blend:
            float inverse_blend = 1 - blend;

            // The new RGB components will be partway between the start and the end values:
            float red = startColor.getRed() * inverse_blend + endColor.getRed() * blend;
            float green = startColor.getGreen() * inverse_blend + endColor.getGreen() * blend;
            float blue = startColor.getBlue() * inverse_blend + endColor.getBlue() * blend;

            // It seems occasionally we get a value that is slightly over 255, which causes
            // an IllegalArgumentException. Clip values to the expected range.
            red = (red > 255) ? 255 : red;
            green = (green > 255) ? 255 : green;
            blue = (blue > 255) ? 255 : blue;

            return new Color((float) red / 255, (float) green / 255, (float) blue / 255);
        }
    }

    /**
     * The AlbumArtVisualizer looks for album or track images in the same directory as whatever
     * audio file is being played. We start by looking for a file with the same filename as the
     * audio track, but with a jpg or png extension. If that is not present, we look for a file
     * named album.png or album.jpg in the same directory.
     * <p>
     * If a track image or an album image is found, it is shown using the configuration
     * properties for this extension in application settings. Otherwise, a plain black
     * screen.
     * </p>
     * <p>
     * Note that this extension supports visualizer overrides. So, you don't have to pick
     * it as the default visualizer. Just enable "visualizer override" in settings, and
     * if a track or album image is detected, it will automatically activate this visualizer.
     * </p>
     *
     * @author scorbo2
     * @since 2024-04-03
     */
    public static class AlbumArtVisualizer extends VisualizationManager.Visualizer implements UIReloadable {

        private static final Logger logger = Logger.getLogger(AlbumArtVisualizer.class.getName());

        private static final String NAME = "Album art";
        private static final String OVERSIZE_PROP = "Visualizers.Album Art.oversizeImage";
        private static final String SPEED_PROP = "Visualizers.Album Art.scrollSpeed";
        private static final String BOUNCE_ZONE_PROP = "Visualizers.Album Art.bounceZone";
        private static final String BOUNCE_EASING_STRENGTH_PROP = "Visualizers.Album Art.easingStrength";

        /**
         * Issue #135: the widest/tallest any single axis of the scroller's fitted image is
         * allowed to become. ImageScroller pins one axis of the source to the display dimension
         * and lets the other axis follow the source's aspect ratio, with no bounds of its own,
         * so this cap is what stops extreme aspect ratios (a 1x2000 sliver, a 2000x1 strip)
         * from driving multi-gigabyte allocations. 16384px is far beyond any legitimate album
         * art or panorama, while keeping the worst-case allocation (cap x display dimension x
         * 4 bytes) survivable even on 4K+ displays.
         */
        private static final int MAX_SCROLLER_FIT_DIMENSION = 16384;

        public enum OversizeHandling {
            SCALE_TO_FIT("Scale to fit screen"),
            STRETCH_TO_FIT("Stretch to fit screen"),
            OVERFLOW_AND_PAN("Overflow and slow scroll");

            private final String label;

            OversizeHandling(String label) {
                this.label = label;
            }

            @Override
            public String toString() {
                return label;
            }
        }

        // Cross-thread reference fields. The render loop, the image loader thread (setImageData/
        // reset/publishPlaceholder) and the EDT (initialize) all touch these, and this class
        // holds no locks, so each is individually volatile. Without it the render loop may keep
        // observing a stale reference forever - most visibly, continuing to draw the full-size
        // image that setImageData() just replaced with the placeholder after a rejected scroller
        // handoff, because the only other publication point (isLoadInProgress below) is read
        // later in renderFrame() than image itself. The plain width/height/oversizeHandling
        // fields stay plain deliberately: a stale read of those costs at most one cosmetically
        // wrong frame, never a missed publication of the image itself.
        private volatile File sourceFile;
        int width;
        int height;
        private OversizeHandling oversizeHandling;
        volatile BufferedImage image;
        // Assigned once on the EDT by initialize(), then read by the loader thread in
        // setImageData() and by the render loop; volatile makes that read correct without
        // relying on an undocumented happens-before chain through the loader's Thread.start():
        private volatile ImageScroller imageScroller;
        // Issue #135: this flag's entire lifecycle belongs to asyncImageLoad()/loadAndPublish():
        // it is set when the loader thread starts and cleared in that thread's finally block,
        // unconditionally. Never clear it anywhere else - a flag stuck at true permanently
        // wedges the visualizer (see loadAndPublish() for the full story).
        private volatile boolean isLoadInProgress;

        // Issue #129: pre-scaled render cache. The source image used to be resampled to the
        // destination size on every single frame; we now scale it once per track/size/mode
        // change and blit the result at integer offsets thereafter. updateRenderCache() and
        // the blit offsets are render-thread confined, but releaseRenderCache() also runs
        // from reset(), which the image loader thread (setImageData) and the EDT (initialize/
        // stop via setTrackInfo) can invoke. Those cross-thread invalidations are
        // unsynchronized and best-effort: worst case is a harmless double flush and one
        // wasted rebuild. Unlike the volatile image/sourceFile/imageScroller references
        // above, none of these carries a publication guarantee, and none needs one:
        private BufferedImage renderCacheImage;
        private BufferedImage renderCacheSource; // identity of the source the cache was built from
        private int renderCacheWidth;            // window width the cache was built for
        private int renderCacheHeight;           // window height the cache was built for
        private OversizeHandling renderCacheMode;
        private int renderCacheX;                // integer blit offset for the cached image
        private int renderCacheY;

        public AlbumArtVisualizer() {
            super(NAME);
            oversizeHandling = OversizeHandling.SCALE_TO_FIT;
        }

        @Override
        public void initialize(int width, int height) {
            // We won't get image details until we get a renderFrame() message, so just blank out for now:
            if (imageScroller == null) {
                imageScroller = new ImageScroller(createBlankImage(width, height), width, height);
            }
            if (image != null) {
                reset();
                isLoadInProgress = false;
            }
            this.width = width;
            this.height = height;
            reloadUI();
        }

        private BufferedImage createBlankImage(int w, int h) {
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, w, h);
            g.dispose();
            return img;
        }

        // Not currently using these setters, but we could wire them up with AppProperties maybe...
        public void setBounceZoneRatio(float ratio) {
            if (imageScroller != null) {
                imageScroller.setBounceZoneRatio(Math.max(0.01f, Math.min(0.5f, ratio)));
            }
        }

        public void setMinSpeedRatio(float ratio) {
            if (imageScroller != null) {
                imageScroller.setMinSpeedRatio(Math.max(0.0f, Math.min(1.0f, ratio)));
            }
        }

        public void setEasingPower(ImageScroller.EasingStrength strength) {
            if (imageScroller != null) {
                imageScroller.setEasingStrength(strength);
            }
        }

        public void setScrollSpeed(ImageScroller.ScrollSpeed speed) {
            if (imageScroller != null) {
                imageScroller.setScrollSpeed(speed);
            }
        }

        @Override
        public void reloadUI() {
            AbstractProperty oversizedProp = AppConfig.getInstance().getPropertiesManager().getProperty(OVERSIZE_PROP);
            AbstractProperty scrollProp = AppConfig.getInstance().getPropertiesManager().getProperty(SPEED_PROP);
            AbstractProperty zoneProp = AppConfig.getInstance().getPropertiesManager().getProperty(BOUNCE_ZONE_PROP);
            AbstractProperty easingProp = AppConfig.getInstance().getPropertiesManager()
                                                   .getProperty(BOUNCE_EASING_STRENGTH_PROP);
            if (!(oversizedProp instanceof EnumProperty) ||
                !(scrollProp instanceof EnumProperty) ||
                !(zoneProp instanceof DecimalProperty) ||
                !(easingProp instanceof EnumProperty)) {
                logger.warning("AlbumArtVisualizer: our properties are of the wrong type!");
                return;
            }

            // We can't use instanceof to pre-check these class casts because of type erasure, but eh, it'll be fine.
            //noinspection unchecked
            oversizeHandling = ((EnumProperty<OversizeHandling>)oversizedProp).getSelectedItem();
            //noinspection unchecked
            setScrollSpeed(((EnumProperty<ImageScroller.ScrollSpeed>)scrollProp).getSelectedItem());
            setBounceZoneRatio((float)((DecimalProperty)zoneProp).getValue());
            //noinspection unchecked
            setEasingPower(((EnumProperty<ImageScroller.EasingStrength>)easingProp).getSelectedItem());
        }

        public List<AbstractProperty> getProperties() {
            List<AbstractProperty> props = new ArrayList<>();
            props.add(LabelProperty.createLabel("Visualizers.Album Art.label",
                    "<html>The " + NAME + " visualizer looks for a an image file<br>" +
                            "for the current track or the current album. If it finds<br>" +
                            "one, the image is displayed for visualization.<br><br>" +
                            "Try putting an album.png or album.jpg in your music folder!<br>" +
                            "Or, an image file with the same name as an audio track.<br>" +
                            "  Example: some_track.mp3 and some_track.png</html>"));
            props.add(new EnumProperty<OversizeHandling>(OVERSIZE_PROP, "Oversized images:", oversizeHandling));
            props.add(new EnumProperty<ImageScroller.ScrollSpeed>(SPEED_PROP, "Scroll speed:",
                                                                  ImageScroller.ScrollSpeed.SLOW));

            AbstractProperty prop = new DecimalProperty(BOUNCE_ZONE_PROP, "Bounce zone size:", 0.06, 0.01,
                                                        0.49, 0.01);
            prop.setHelpText(
                "<html>Percentage of image width/height to<br>use as the \"bounce zone\"<br>(For acceleration/deceleration)</html>");
            props.add(prop);
            prop = new EnumProperty<ImageScroller.EasingStrength>(BOUNCE_EASING_STRENGTH_PROP, "Easing strength:",
                                                                  ImageScroller.EasingStrength.QUADRATIC);
            prop.setHelpText("Strength of acceleration/deceleration");
            props.add(prop);

            return props;
        }

        /**
         * Invoked internally by our image loading thread, so we don't block the rendering
         * thread when loading track or album images.
         * <p>
         * Issue #135: note that this method does <b>not</b> clear {@link #isLoadInProgress}.
         * That used to happen on the third line of this method, which meant any throwable
         * escaping the loader thread before this point (or anywhere inside it) left the flag
         * stuck at true forever. The flag's lifecycle now belongs entirely to
         * {@link #loadAndPublish(File)}, whose finally block guarantees it is cleared.
         * </p>
         *
         * @param image The loaded image.
         */
        private void setImageData(BufferedImage image) {
            reset();
            this.image = image;
            imageScroller.setImage(image);
        }

        @Override
        public boolean isSupportsFileTriggers() {
            return true;
        }

        /**
         * We will volunteer to override whatever the current visualizer is IF the given
         * track has either an album image or a track image available. An album image is
         * an image file in the same directory as the given audio file, and the album
         * image must be named "album.jpg" or "album.png". That image applies to every
         * track in the same directory. Alternatively, you can set a track image for a
         * given audio file, by creating an image with the same name as the audio file
         * but with a "jpg" or a "png" extension. For example, if your audio track is
         * called "some_track.mp3", then a track image will be looked for with the name
         * "some_track.jpg" or "some_track.png". If no such image files are found, then
         * we return false here.
         *
         * @param trackInfo Metadata and source file information for the new track. The
         *                  visualization manager will invoke this method once whenever
         *                  the current track changes to the next one. Might be null
         *                  if the audio has stopped.
         * @return true if we found an album image or a track image for the given audio file.
         */
        @Override
        public boolean hasOverride(VisualizationTrackInfo trackInfo) {
            if (trackInfo != null && trackInfo.getSourceFile() != null && trackInfo.getSourceFile().exists()) {
                return findImage(trackInfo.getSourceFile()) != null;
            }
            return false;
        }

        @Override
        public void renderFrame(VisualizerContext context) {
            Graphics2D g = context.getGraphics();
            VisualizationTrackInfo trackInfo = context.getTrackInfo();
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, width, height);

            // Has the source file changed since our last render?
            if (trackInfo != null && !Objects.equals(sourceFile, trackInfo.getSourceFile())) {
                reset();
                sourceFile = trackInfo.getSourceFile();
            }

            if (image != null) {
                // If the image dimensions are very small, just ignore it:
                // (see asyncImageLoad below for details... this is a bit goofy but handles image load issues)
                if (image.getWidth() < 5 && image.getHeight() < 5) {
                    return;
                }

                // Issue #129: the stretch-to-fit and scale-to-fit paths used to resample the
                // source image on every single frame, even when nothing had changed. We now
                // scale the source once (whenever the track, window size, or mode changes) and
                // blit the cached result at integer offsets:
                boolean canUseRenderCache = oversizeHandling == OversizeHandling.STRETCH_TO_FIT
                                            || oversizeHandling == OversizeHandling.SCALE_TO_FIT
                                            || (image.getWidth() <= width && image.getHeight() <= height);
                if (canUseRenderCache) {
                    updateRenderCache(image);
                    if (renderCacheImage != null) {
                        g.drawImage(renderCacheImage, renderCacheX, renderCacheY, null);
                    }
                }

                // Otherwise, the image is oversized for scroll-and-pan mode: hand it to the scroller:
                else {
                    releaseRenderCache(); // not used in this mode; don't hold onto the memory
                    imageScroller.renderFrame(g);
                }
            }

            // otherwise, fire off a worker thread to load it:
            else {
                if (!isLoadInProgress && sourceFile != null) {
                    asyncImageLoad(findImage(sourceFile));
                }
            }
        }

        private void reset() {
            releaseRenderCache(); // Issue #129: don't hold onto scaled copies of a dead image
            if (image != null) {
                image.flush();
                image = null;
                sourceFile = null;
            }
        }

        /**
         * Issue #129: (re)builds the pre-scaled render cache if the source image, the window
         * size, or the oversize mode has changed since the last build. Invoked from the render
         * thread only, so all cache state stays confined to that thread.
         *
         * @param source The raw loaded image to scale from.
         */
        private void updateRenderCache(BufferedImage source) {
            boolean isStale = renderCacheImage == null
                              || renderCacheSource != source
                              || renderCacheWidth != width
                              || renderCacheHeight != height
                              || renderCacheMode != oversizeHandling;
            if (!isStale) {
                return;
            }

            releaseRenderCache();
            renderCacheSource = source;
            renderCacheWidth = width;
            renderCacheHeight = height;
            renderCacheMode = oversizeHandling;

            int targetWidth;
            int targetHeight;
            if (oversizeHandling == OversizeHandling.STRETCH_TO_FIT) {
                // Stretch the source to fill the window, ignoring its aspect ratio:
                targetWidth = width;
                targetHeight = height;
                renderCacheX = 0;
                renderCacheY = 0;
            }
            else {
                // Scale to fit, centered. This is the same math the old per-frame code used;
                // we just compute it once instead of every frame:
                float zoomFactor;
                float imgAspect = (float) source.getWidth() / (float) source.getHeight();
                float myAspect = (float) width / (float) height;
                if (imgAspect >= 1.0) {
                    if (myAspect >= imgAspect) {
                        zoomFactor = (float) height / source.getHeight();
                    }
                    else {
                        zoomFactor = (float) width / source.getWidth();
                    }
                }
                else {
                    if (myAspect <= imgAspect) {
                        zoomFactor = (float) width / source.getWidth();
                    }
                    else {
                        zoomFactor = (float) height / source.getHeight();
                    }
                }

                if (zoomFactor <= 0.0) {
                    zoomFactor = 1;
                }

                targetWidth = (int) (source.getWidth() * zoomFactor);
                targetHeight = (int) (source.getHeight() * zoomFactor);
                renderCacheX = (width / 2) - (targetWidth / 2);
                renderCacheY = (height / 2) - (targetHeight / 2);
            }

            if (targetWidth <= 0 || targetHeight <= 0) {
                // Degenerate source aspect ratio: the old code's drawImage() call would have
                // drawn nothing in this case, so we cache nothing and draw nothing:
                return;
            }

            renderCacheImage = scaleImage(source, targetWidth, targetHeight);
        }

        /**
         * Issue #129: scales the given source image to the given target size, once. We pay the
         * resampling cost once per track/size change instead of once per frame, which is also
         * what makes it affordable to use high-quality interpolation hints here (the same ones
         * ImageScroller uses internally) rather than Java2D's blocky nearest-neighbour default.
         *
         * @param source       The image to scale.
         * @param targetWidth  Desired width of the result.
         * @param targetHeight Desired height of the result.
         * @return A new image containing the scaled source.
         */
        private BufferedImage scaleImage(BufferedImage source, int targetWidth, int targetHeight) {
            // Preserve the source's image type, so that any alpha it carries is composited
            // exactly as it was when we drew the raw source onto the (black) background.
            // One exception: TYPE_CUSTOM can't be reconstructed (the BufferedImage constructor
            // throws IllegalArgumentException for it), so we fall back to ARGB, which carries
            // any alpha the source had anyway:
            int sourceType = (source.getType() == BufferedImage.TYPE_CUSTOM)
                             ? BufferedImage.TYPE_INT_ARGB
                             : source.getType();
            BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, sourceType);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
            g.dispose();
            return scaled;
        }

        /**
         * Issue #129: releases the pre-scaled render cache, freeing its memory.
         */
        private void releaseRenderCache() {
            if (renderCacheImage != null) {
                renderCacheImage.flush();
                renderCacheImage = null;
            }
            renderCacheSource = null;
        }

        /**
         * Issue #135: kicks off the asynchronous image loader for the given file.
         * <p>
         * The loader thread is named ("AlbumArt image loader") so that if anything ever does
         * escape it, the resulting log entry says what died instead of an anonymous
         * "Thread-0". The {@code isLoadInProgress} flag is set here and cleared exclusively
         * in {@link #loadAndPublish(File)}'s finally block.
         * </p>
         *
         * @param imageFile The image file to load, or null if there is nothing to load.
         */
        private void asyncImageLoad(File imageFile) {
            isLoadInProgress = true;
            Thread loaderThread = new Thread(() -> loadAndPublish(imageFile), "AlbumArt image loader");
            loaderThread.start();
        }

        /**
         * Issue #135: the entire body of the image loader thread. Three guarantees live here:
         * <ol>
         * <li>{@link #loadImageWithFallback(File)} never throws for any Exception-family
         * failure - corrupt files, unchecked decoder exceptions, and out-of-bounds aspect
         * ratios all degrade to the tiny placeholder image.</li>
         * <li>Neither can this thread die from the handoff into {@link ImageScroller}. That
         * handoff is the only Exception-family failure left below, and it is answered with
         * {@link #publishPlaceholder()} rather than allowed to escape: an uncaught throw there
         * leaves the scroller holding the old image while {@code this.image} already points at
         * the new one, and the thread that was supposed to reconcile them is a dead "AlbumArt
         * image loader" in the log.</li>
         * <li>The finally block clears {@code isLoadInProgress} unconditionally, even if the
         * JVM throws an {@link Error} (e.g. OOM while allocating a legitimately enormous
         * image). That flag used to be cleared only inside {@link #setImageData(BufferedImage)},
         * the last statement of the loader, so any throwable escaping before that point left
         * it stuck at true forever: renderFrame()'s retry gate
         * ({@code !isLoadInProgress && sourceFile != null}) would never fire again, and
         * nothing short of an application restart could revive the visualizer.</li>
         * </ol>
         *
         * @param imageFile The image file to load. May be null.
         */
        private void loadAndPublish(File imageFile) {
            try {
                setImageData(loadImageWithFallback(imageFile));
            }
            catch (RuntimeException re) {
                // The load itself has already absorbed everything it can, so this is the scroller
                // handoff. Log the offender and fall back, rather than leaving a half-published
                // image pair for renderFrame() to draw:
                logger.warning("AlbumArtVisualizer: loaded track image " + imageFile
                               + " but could not hand it to the image scroller: " + re);
                publishPlaceholder();
            }
            finally {
                isLoadInProgress = false;
            }
        }

        /**
         * Last-resort publish path, used when handing a real image to the {@link ImageScroller}
         * threw. Publishing the placeholder leaves the visualizer in a defined state instead of an
         * inconsistent one: renderFrame() ignores images under 5x5, so this track renders the plain
         * background, and - same reason {@link #loadImageWithFallback(File)} uses it - a non-null
         * image means the loader is not re-invoked every single frame.
         */
        private void publishPlaceholder() {
            try {
                setImageData(createPlaceholderImage());
            }
            catch (RuntimeException re) {
                // A 2x2 image cannot plausibly upset a scroller, so reaching here means the
                // scroller itself is the problem, not the image. There is no sensible fourth
                // fallback - log it and let the render loop carry on with whatever the scroller
                // currently holds:
                logger.warning("AlbumArtVisualizer: the placeholder image was rejected too;"
                    + " this track will render without artwork: " + re);
            }
        }

        /**
         * Issue #135: loads the given image file, falling back to the tiny placeholder image
         * if anything at all goes wrong. Every failure path logs a WARNING naming the
         * offending file.
         * <p>
         * We catch {@link IOException} as well as {@link RuntimeException}: the declared
         * {@code throws IOException} on {@link ImageUtil#loadImage(File)} is a lie of
         * omission - ImageIO decoders (and any third-party codec registered through the
         * ImageIO SPI) are allowed to throw unchecked exceptions on malformed or truncated
         * input. Before issue #135, such an exception escaped the loader thread and wedged
         * the visualizer for the rest of the session.
         * </p>
         * <p>
         * Images whose aspect ratio would make {@link ImageScroller} build an absurd
         * allocation are treated exactly like corrupt files: WARNING plus placeholder.
         * </p>
         *
         * @param imageFile The image file to load. May be null.
         * @return The loaded image, or the placeholder if it could not be loaded or is not
         *         safe to hand to the image scroller.
         */
        private BufferedImage loadImageWithFallback(File imageFile) {
            if (imageFile == null) {
                return createPlaceholderImage();
            }
            try {
                logger.info("Loading track image: " + imageFile.getAbsolutePath());
                BufferedImage image = ImageUtil.loadImage(imageFile);
                if (!isSafeForScroller(image.getWidth(), image.getHeight(), width, height)) {
                    logger.warning("AlbumArtVisualizer: track image " + imageFile.getAbsolutePath() + " (" +
                                   image.getWidth() + "x" + image.getHeight() +
                                   ") has an extreme aspect ratio; ignoring it.");
                    return createPlaceholderImage();
                }
                return image;
            }
            catch (IOException ioe) {
                logger.warning("AlbumArtVisualizer: unable to load track image " + imageFile.getAbsolutePath() +
                               ": " + ioe.getMessage());
            }
            catch (RuntimeException re) {
                // Unchecked decoder failures on malformed/truncated files (issue #135).
                // Appending the exception itself (toString) covers unchecked exceptions
                // whose getMessage() is null.
                logger.warning("AlbumArtVisualizer: failed to decode track image " + imageFile.getAbsolutePath() +
                               ": " + re);
            }
            return createPlaceholderImage();
        }

        /**
         * Issue #135: the tiny fallback image used whenever a track/album image cannot be
         * loaded or is not safe to display. We default to a very small image. This seems
         * goofy, but setting this is preferable to "null" in the case that something goes
         * wrong, because otherwise we'd end up calling the loader over and over every time
         * renderFrame() is invoked, in the case of an image that can't be loaded. So, default
         * to a very small image, and renderFrame() ignores such small images. That way we
         * only hit the loader code once (no per-frame retry storm).
         */
        private BufferedImage createPlaceholderImage() {
            return new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        }

        /**
         * Issue #135: rejects images that would make {@link ImageScroller#setImage(BufferedImage)}
         * build an absurd (or outright impossible) allocation. The scroller's fit computation
         * (swing-extras 3.0.0) scales one axis of the source to exactly match the display and
         * lets the other axis follow the source's aspect ratio, with no bounds of its own: a
         * 1x2000 source in a 1920x1080 window makes it attempt a 1920x3840000 BufferedImage,
         * which dies with {@link NegativeArraySizeException} once the byte count overflows an
         * int. Musicplayer must stay robust regardless of whether that scroller bug is ever
         * fixed upstream, hence this musicplayer-local check.
         * <p>
         * This predicate mirrors the scroller's computation and rejects anything whose fit
         * dimensions fall outside (0, {@link #MAX_SCROLLER_FIT_DIMENSION}]. It is deliberately
         * a pure, static function of the four dimensions, so it can be unit-tested without
         * threads or a display (issue #135, "What" item 5).
         * </p>
         *
         * @param sourceWidth   Width of the source image, in pixels.
         * @param sourceHeight  Height of the source image, in pixels.
         * @param displayWidth  Width of the display window, in pixels.
         * @param displayHeight Height of the display window, in pixels.
         * @return true if the scroller would produce sane fit dimensions for this
         *         source/display combination.
         */
        static boolean isSafeForScroller(int sourceWidth, int sourceHeight,
                                         int displayWidth, int displayHeight) {
            if (sourceWidth <= 0 || sourceHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) {
                return false;
            }

            // Mirror ImageScroller.setImage()'s branch structure exactly: landscape sources
            // (wider than tall) are fitted by height; everything else, by width.
            double fitWidth;
            double fitHeight;
            if (sourceWidth > sourceHeight) {
                fitWidth = sourceWidth * ((double) displayHeight / sourceHeight);
                fitHeight = displayHeight;
            }
            else {
                fitWidth = displayWidth;
                fitHeight = sourceHeight * ((double) displayWidth / sourceWidth);
            }

            return fitWidth >= 1.0 && fitWidth <= MAX_SCROLLER_FIT_DIMENSION
                    && fitHeight >= 1.0 && fitHeight <= MAX_SCROLLER_FIT_DIMENSION;
        }

        @Override
        public void stop() {
            reset();
        }

        /**
         * Looks for an album image or a track image for the given audio file.
         * We will prioritize a track image if one exists, and fall back to
         * an album image if there is no track image. If no image exists,
         * we return null. We prioritize png over jpg, so if both exist,
         * we'll use the png to avoid compression artifacts.
         *
         * @param audioFile The audio file in question.
         * @return A track image, or album image, or null if nothing was found.
         */
        private File findImage(File audioFile) {
            File parentDir = audioFile.getParentFile();
            File albumImageJpg = new File(parentDir, "album.jpg");
            File albumImagePng = new File(parentDir, "album.png");
            File trackImageJpg = new File(parentDir, createFilename(audioFile.getName(), "jpg"));
            File trackImagePng = new File(parentDir, createFilename(audioFile.getName(), "png"));
            if (trackImagePng.exists()) {
                return trackImagePng;
            }
            if (trackImageJpg.exists()) {
                return trackImageJpg;
            }
            if (albumImagePng.exists()) {
                return albumImagePng;
            }
            if (albumImageJpg.exists()) {
                return albumImageJpg;
            }
            return null;
        }

        /**
         * Takes any file name, strips off its extension, and returns an equivalent filename
         * with the new given extension. For example:
         * <pre>createFilename("some_file.mp3", "png");</pre>
         * This will return "some_file.png".
         * <p>
         * If the input filename has no extension, we'll just tack the given extension onto it.
         * </p>
         *
         * @param basename     The base name of the input file.
         * @param newExtension The new extension to use, replacing the old extension.
         * @return A new filename.
         */
        private String createFilename(String basename, String newExtension) {
            // Special case files with no extension:
            if (!basename.contains(".")) {
                return basename + "." + newExtension;
            }

            // Otherwise, strip off the last extension and add the new one:
            String newName = basename.substring(0, basename.lastIndexOf("."));
            return newName + "." + newExtension;
        }
    }

    /**
     * The reference audio-reactive visualizer for MusicPlayer 5.0 (Issue #132).
     * <p>
     * A classic graphic equalizer: one vertical bar per frequency band (32 bars with the standard
     * analysis - see {@code SpectrumAnalyzer.DEFAULT_BAND_COUNT} - but the bar count adapts to
     * whatever {@link AudioAnalysis#getBandCount()} reports), centered on the horizontal mid-line
     * of the screen and mirrored above and below it.
     * </p>
     * <p>
     * This visualizer exists as much for developers as for users. It is the canonical, in-repo
     * example of the 5.0 audio-reactive contract ({@link VisualizerContext} + {@link AudioAnalysis})
     * and the worked example behind the "Audio-reactive visualizers" section of
     * {@code docs/developer_exercise3.md}. If you are writing your own audio-reactive visualizer,
     * copy from this class.
     * </p>
     *
     * <h2>Patterns demonstrated</h2>
     * <ul>
     * <li>Overriding {@link VisualizationManager.Visualizer#renderFrame(VisualizerContext)} - the
     * 5.0 render entry point - instead of the deprecated legacy two-argument method.</li>
     * <li>Pulling the spectrum via {@link AudioAnalysis#getSpectrum(float[])} into a caller-owned,
     * pre-allocated array, so the per-frame read path is allocation-free (design doc §4.2).</li>
     * <li>Branching on {@link AudioAnalysis#isAvailable()} and rendering a defined standby frame
     * when no analysis is ready, instead of black-screening (design doc §3.7).</li>
     * <li>Frame-rate-independent motion: the bar decay envelope is driven by
     * {@link VisualizerContext#getDeltaTimeSeconds()}, not by per-frame increments (design doc
     * §4.5).</li>
     * <li>Deliberately cheap rendering: a black fill plus N axis-aligned {@code fillRect} calls per
     * frame - no gradients, no antialiasing hints, no offscreen buffers. Simple fills are the
     * cheapest thing Java2D does (design doc §2.2), and keeping the frame cost this low is what
     * makes the reactive behavior the obvious thing on screen.</li>
     * <li>User-configurable appearance via a {@link ColorProperty} published through
     * {@link ExtraVisualizers#createConfigProperties()}, re-read live on UI reload.</li>
     * </ul>
     *
     * @author scorbo2
     * @since 2026-12-23
     */
    public static class SpectrumBarsVisualizer extends VisualizationManager.Visualizer implements UIReloadable {

        public static final String NAME = "Spectrum bars";
        private static final Logger logger = Logger.getLogger(SpectrumBarsVisualizer.class.getName());

        private static final String BAR_COLOR_PROP = "Visualizers.Spectrum Bars.barColor";
        private static final String LABEL_PROP = "Visualizers.Spectrum Bars.label";

        /**
         * Bar color used until (or unless) a configured value can be read. Serves as the field
         * initializer, the fallback when the properties infrastructure isn't reachable (e.g. a bare
         * unit-test context with no {@link AppConfig}), and the default registered with the
         * {@link ColorProperty} itself.
         */
        private static final Color DEFAULT_BAR_COLOR = Color.GREEN;

        /**
         * A full-scale bar reaches this fraction of the available half-height (the distance from
         * the center line to the top or bottom of the screen). The remaining margin keeps
         * full-energy bars from touching the screen edges, which reads as clipping rather than
         * as a design choice.
         */
        private static final float MAX_HEIGHT_RATIO = 0.9f;

        /**
         * Each bar occupies this percentage of its horizontal slot; the remainder is the gap
         * between bars. A percentage (rather than a fixed pixel gap) keeps the proportions right
         * at any resolution or bar count.
         */
        private static final int BAR_WIDTH_PERCENT = 80;

        /**
         * Bars never fall below this fraction of full scale, so the display always shows the
         * shape of the equalizer - even in silence, with no analysis data, or with playback
         * stopped. This is the "defined silent frame" half of the graceful-degradation contract
         * (design doc §3.7): the visualizer renders <em>something</em> at all times.
         */
        private static final float IDLE_LEVEL = 0.03f;

        /**
         * Release rate of the decay envelope: the fraction of full-scale energy a bar sheds per
         * second once its peak has passed. 1.5 means a full-scale bar takes about 0.67 seconds to
         * fall to silence. Tuning knob - higher feels snappier, lower feels more fluid.
         */
        private static final float DECAY_PER_SECOND = 1.5f;

        /**
         * Clamp on the per-frame delta, so a long stall (GC pause, debugger breakpoint, window
         * occlusion) can't produce a huge catch-up jump when rendering resumes. Same pattern -
         * different threshold - as {@code RollingWaveVisualizer}.
         */
        private static final double MAX_DELTA_SECONDS = 0.1;

        private Color barColor = DEFAULT_BAR_COLOR;

        /**
         * Scratch arrays, sized to the current band count and reused every frame. They are
         * render-thread confined (the visualization thread is the only caller of renderFrame), and
         * they are (re)allocated only when the band count changes - never per frame.
         */
        private float[] spectrumBuffer;
        private float[] displayLevels;

        public SpectrumBarsVisualizer() {
            super(NAME);
        }

        public List<AbstractProperty> getProperties() {
            List<AbstractProperty> props = new ArrayList<>();
            props.add(LabelProperty.createLabel(LABEL_PROP,
                    "<html>The " + NAME + " visualizer is a classic graphic equalizer:<br>" +
                            "one bar per frequency band, mirrored above and below the center line<br>" +
                            "of the screen, driven live by the current track's spectrum analysis.</html>"));
            props.add(new ColorProperty(BAR_COLOR_PROP, "Bar color:", ColorSelectionType.SOLID)
                          .setSolidColor(DEFAULT_BAR_COLOR));
            return props;
        }

        /**
         * Note that the width/height parameters are deliberately ignored. New-style visualizers
         * take their dimensions from the per-frame {@link VisualizerContext} instead (as
         * {@code StandardVisualizer} does), which stays correct across window resizes and moves to
         * a different-resolution monitor. The only thing this visualizer needs at initialize time
         * is its configured appearance.
         */
        @Override
        public void initialize(int width, int height) {
            barColor = loadBarColorFromConfig();
        }

        /**
         * Re-reads the configured bar color, so a change made in application settings takes effect
         * on the next UI reload without requiring the visualizer to be swapped out. Invoked on the
         * EDT (via ReloadUIAction) while the render thread may be reading {@code barColor}: that's
         * a benign race - it's a single reference assignment, and the worst case is one frame drawn
         * in the old color - which is the same best-effort pattern {@code AlbumArtVisualizer} uses
         * for its own settings.
         */
        @Override
        public void reloadUI() {
            barColor = loadBarColorFromConfig();
        }

        /**
         * Renders one frame of the equalizer.
         * <p>
         * This is the heart of the reference implementation, and it is deliberately short. The
         * full per-frame story is: clear the background, pull the current spectrum into our own
         * array, run the decay envelope, draw the bars. Everything expensive was decided once,
         * elsewhere (see the class comment).
         * </p>
         */
        @Override
        public void renderFrame(VisualizerContext context) {
            Graphics2D g = context.getGraphics();
            int width = context.getWidth();
            int height = context.getHeight();

            // Black background: the classic equalizer look. It's also the right technical choice -
            // Java2D has no additive blend mode, but bright colors over black read as additive to
            // the eye anyway (design doc §4.10).
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, width, height);

            AudioAnalysis audio = context.getAudio();
            int bandCount = audio.getBandCount();
            if (bandCount < 1) {
                // The contract guarantees >= 1, so this is purely defensive: a defined do-nothing
                // frame (black background already painted) rather than a division-by-zero deeper
                // in the geometry math.
                return;
            }
            ensureScratchBuffers(bandCount);

            // THE audio-reactive branch (design doc §3.7). When real analysis data exists, pull it
            // into our pre-allocated array - that single call is the entire "input" side of this
            // visualizer. When it doesn't (decode pass still running, playback stopped, no track),
            // zero the buffer explicitly: the envelope below then releases every bar toward its
            // idle level, which is the defined standby frame. (Without the explicit zeroing, a
            // track that stops mid-song would leave the last frame's spectrum sitting in the
            // buffer, and the bars would freeze at those stale values forever.)
            if (audio.isAvailable()) {
                audio.getSpectrum(spectrumBuffer);
            }
            else {
                Arrays.fill(spectrumBuffer, 0f);
            }

            updateDisplayLevels(context.getDeltaTimeSeconds());
            drawBars(g, width, height, bandCount);
        }

        @Override
        public void stop() {
            // Release the scratch arrays. renderFrame() re-allocates them via
            // ensureScratchBuffers() if the visualizer is ever started again, so stop() stays a
            // pure cleanup step with no hidden re-initialization obligations.
            spectrumBuffer = null;
            displayLevels = null;
        }

        /**
         * (Re)sizes the scratch arrays if the band count has changed since last time. The band
         * count is stable for the lifetime of one analysis, but can legitimately differ between
         * tracks, so it is re-checked every frame. The check is a length comparison - essentially
         * free - and allocation only happens on an actual change, which keeps the per-frame path
         * allocation-free (design doc §4.2).
         *
         * @param bandCount The band count reported by {@link AudioAnalysis#getBandCount()}.
         */
        private void ensureScratchBuffers(int bandCount) {
            if (spectrumBuffer == null || spectrumBuffer.length != bandCount) {
                spectrumBuffer = new float[bandCount];
                displayLevels = new float[bandCount];
            }
        }

        /**
         * Advances the fast-attack / slow-release envelope that sits between the raw spectrum and
         * the drawn bars. Raw per-frame spectrum data is jittery; this envelope is what makes the
         * display read as a musical instrument rather than a flickering barcode: bars snap up
         * instantly on transients (attack), then fall at a fixed, frame-rate-independent rate
         * (release).
         * <p>
         * The release rate is multiplied by the context's delta time rather than applied per
         * frame, which is what makes the decay look identical at 20 fps and 60 fps (design doc
         * §4.5). The delta is clamped so a long stall can't produce a huge one-frame drop.
         * </p>
         *
         * @param rawDeltaSeconds Seconds elapsed since the previous frame, as supplied by
         *                        {@link VisualizerContext#getDeltaTimeSeconds()}.
         */
        private void updateDisplayLevels(double rawDeltaSeconds) {
            double deltaSeconds = Math.min(Math.max(rawDeltaSeconds, 0.0), MAX_DELTA_SECONDS);
            float decayAmount = (float) (DECAY_PER_SECOND * deltaSeconds);

            for (int band = 0; band < displayLevels.length; band++) {
                float target = spectrumBuffer[band];
                if (target >= displayLevels[band]) {
                    // Attack: a rising band is tracked instantly, so transients read as sharp.
                    displayLevels[band] = target;
                }
                else {
                    // Release: fall at a fixed rate per second, but never below the current target
                    // (a band whose energy is still rising must not be dragged down by the release).
                    displayLevels[band] = Math.max(target, displayLevels[band] - decayAmount);
                }
            }
        }

        /**
         * Draws the bars: one centered, mirrored rectangle per band. Each bar is a vertical rect
         * straddling the horizontal center line, with its half-height proportional to the band's
         * displayed energy - so the whole display is symmetric about that line, the way a classic
         * centered equalizer is.
         *
         * @param g         The frame's graphics. Never disposed here: the render loop owns it.
         * @param width     Width of the render surface, in pixels.
         * @param height    Height of the render surface, in pixels.
         * @param bandCount Number of bands (and therefore bars) to draw.
         */
        private void drawBars(Graphics2D g, int width, int height, int bandCount) {
            int centerY = height / 2;
            float maxHalfHeight = centerY * MAX_HEIGHT_RATIO;

            // Geometry: divide the width into one slot per band, and use most of each slot for the
            // bar itself. Note that no rendering hints are set: axis-aligned fillRect is the
            // cheapest thing Java2D does, and antialiasing would only add cost here.
            int slotWidth = width / bandCount;
            int barWidth = Math.max(1, (slotWidth * BAR_WIDTH_PERCENT) / 100);

            g.setColor(barColor);
            for (int band = 0; band < bandCount; band++) {
                // The idle floor guarantees a visible stub even in total silence (design doc §3.7);
                // the 1px minimum floor guarantees the stub survives tiny render surfaces.
                float level = Math.max(displayLevels[band], IDLE_LEVEL);
                float halfHeight = Math.max(1.0f, level * maxHalfHeight);

                int x = (band * slotWidth) + ((slotWidth - barWidth) / 2);
                int top = (int) Math.round(centerY - halfHeight);
                int bottom = (int) Math.round(centerY + halfHeight);
                g.fillRect(x, top, barWidth, bottom - top);
            }
        }

        /**
         * Reads the configured bar color, falling back to {@link #DEFAULT_BAR_COLOR} if the
         * property is missing, the wrong type, or the whole properties infrastructure is
         * unreachable (which is the normal state in a bare unit-test context, where no
         * {@link AppConfig} has been built). A visualizer should degrade, not detonate, over a
         * cosmetic setting.
         *
         * @return The configured bar color, or the default.
         */
        private Color loadBarColorFromConfig() {
            try {
                AbstractProperty prop = AppConfig.getInstance().getPropertiesManager().getProperty(BAR_COLOR_PROP);
                if (prop instanceof ColorProperty colorProperty) {
                    return colorProperty.getSolidColor();
                }
                logger.warning("SpectrumBarsVisualizer: expected a ColorProperty for '" + BAR_COLOR_PROP
                               + "' but found " + (prop == null ? "nothing" : prop.getClass().getName())
                               + "; using the default bar color.");
            }
            catch (RuntimeException re) {
                logger.warning("SpectrumBarsVisualizer: unable to read bar color from config ("
                               + re.getMessage() + "); using the default bar color.");
            }
            return DEFAULT_BAR_COLOR;
        }
    }
}
