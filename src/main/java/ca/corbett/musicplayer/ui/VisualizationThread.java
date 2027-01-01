package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.extensions.MusicPlayerExtensionManager;

import javax.swing.JFrame;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Graphics2D;
import java.awt.Toolkit;
import java.awt.image.BufferStrategy;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Worker thread for the visualization window.
 *
 * @author scorbo2
 * @since 2017-12-05
 */
public class VisualizationThread implements Runnable {

    private static final Logger logger = Logger.getLogger(VisualizationThread.class.getName());

    /**
     * Issue #129: how often the bouncing text overlay is re-rendered, in nanoseconds.
     * Measured with elapsed time rather than a nominal per-frame delay subtraction, so
     * slow frames can no longer stretch the "one second" refresh interval.
     */
    private static final long OVERLAY_REFRESH_INTERVAL_NANOS = 1_000_000_000L;

    /**
     * Issue #136: the "please stand by" pause symbol always uses this fixed 75% opacity.
     * AlphaComposite is immutable and thread-safe, so one shared instance serves every frame
     * instead of re-creating it (and re-looking it up in the JDK's internal composite cache)
     * on every paused frame.
     */
    private static final AlphaComposite PAUSED_COMPOSITE =
            AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.75f);

    public enum AnimationSpeed {
        LOW("Low", 90),
        MEDIUM("Medium", 45),
        HIGH("High", 25);

        public final String label;
        public final int delayMs;

        AnimationSpeed(String label, int delay) {
            this.label = label;
            this.delayMs = delay;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public enum VisualizerRotation {
        NEVER("Never", 0),
        ONE("1 minute", 1),
        TWO("2 minutes", 2),
        FIVE("5 minutes", 5),
        TEN("10 minutes", 10),
        FIFTEEN("15 minutes", 15),
        THIRTY("30 minutes", 30);

        private final String label;
        private final int minutes;

        VisualizerRotation(String label, int minutes) {
            this.label = label;
            this.minutes = minutes;
        }

        @Override
        public String toString() {
            return label;
        }

        public int getMinutes() {
            return minutes;
        }
    }

    private volatile boolean running;
    private final AnimationSpeed animationSpeed;

    // The currently displayed track info snapshot. Written on the EDT (via setTrackInfo) and
    // read from this thread's render loop, so the reference must be volatile (Issue #107).
    // The snapshot itself is immutable, so readers always see a consistent view:
    private volatile VisualizationTrackInfo trackInfo;
    private VisualizationManager.Visualizer effectiveVisualizer;
    private List<VisualizationManager.Visualizer> visualizerRotation;
    private File currentSongFile;
    private int width;
    private int height;
    private boolean textOverlayEnabled;
    private boolean hasWarnedOnFrameException;
    private boolean hasWarnedOnContentsLost;

    // Issue #136: cache of the text overlay's Composite, rebuilt only when the configured opacity
    // actually changes (opacity is config-driven and only moves on a settings reload). These are
    // render-thread confined: only run() reads or writes them, so no synchronization is needed.
    // The opacity sentinel starts at -1 (an impossible opacity) to force a first-frame build:
    private AlphaComposite overlayComposite;
    private float overlayCompositeOpacity = -1f;
    private JFrame visFrame;
    private volatile boolean isRenderingPaused;
    private boolean isFileTriggerActive;
    private int interruptedVisualizerIndex; // for file triggers

    /**
     * Creates a new VisualizationThread with values taken from AppConfig.
     */
    public VisualizationThread() {
        animationSpeed = AppConfig.getInstance().getVisualizationAnimationSpeed();
        running = false;
        isRenderingPaused = false;
        currentSongFile = null;
        textOverlayEnabled = AppConfig.getInstance().isVisualizerOverlayEnabled();
        effectiveVisualizer = null;
        visualizerRotation = new ArrayList<>();
        width = 1920; // completely arbitrary default
        height = 1080; // caller will override this with actual values
    }

    /**
     * Reports whether or not the text overlay is currently showing.
     *
     * @return Whether the text overlay is currently showing.
     */
    public boolean isTextOverlayEnabled() {
        return textOverlayEnabled;
    }

    /**
     * Provides a way to toggle the text overlay on/off. This will override the
     * setting from the preferences dialog without making the change permanent.
     * Really it's here so that we can have a hotkey in the VisualizationWindow
     * to temporarily turn it on or off without leaving the visualization.
     *
     * @param enabled Whether to toggle the text overlay on or off.
     */
    public void setTextOverlayEnabled(boolean enabled) {
        textOverlayEnabled = enabled;
    }

    /**
     * Updates the current track info. Pass null to indicate nothing is currently playing.
     * The given instance is treated as an immutable snapshot and is published to the render
     * loop via a volatile write (Issue #107). Whenever the current track changes, we check to
     * see if we need to swap out the current visualizer for a different one. This can happen
     * if "allow visualizer override" is enabled in application settings.
     *
     * @param info     TrackInfo for the currently playing track, or null for nothing playing.
     */
    public void setTrackInfo(VisualizationTrackInfo info) {
        trackInfo = info;

        // If we're not running, we're done here:
        if (!isRunning()) {
            currentSongFile = null;
            return;
        }

        // If the track has changed, we may need to swap out our current visualizer or swap it back:
        File songFile = (info == null) ? null : info.getSourceFile();
        if (!Objects.equals(songFile, currentSongFile) && AppConfig.getInstance().isAllowVisualizerOverride()) {
            currentSongFile = songFile;

            // Check our visualizers to see if any of them want to override the current one,
            // based on the new song file. We traverse the list backwards because load order matters!
            // We want user-supplied visualizers (loaded last) to be able to override the
            // built-in ones (loaded first), and not the other way around.
            boolean wasSwapped = false;
            List<VisualizationManager.Visualizer> visualizers = MusicPlayerExtensionManager.getInstance()
                                                                                           .getCustomVisualizers();
            for (int i = visualizers.size() - 1; i >= 0; i--) {
                VisualizationManager.Visualizer visualizer = visualizers.get(i);
                if (visualizer == effectiveVisualizer || !visualizer.isSupportsFileTriggers()) {
                    continue;
                }
                if (visualizer.hasOverride(trackInfo)) {
                    if (effectiveVisualizer != null) {
                        pauseRendering();
                        effectiveVisualizer.stop();
                    }
                    interruptedVisualizerIndex = getCurrentVisualizerIndex();
                    effectiveVisualizer = visualizer;
                    effectiveVisualizer.initialize(width, height);
                    isFileTriggerActive = true;
                    wasSwapped = true;
                    logger.info("Swapping out default visualizer for " + ((effectiveVisualizer == null) ? "null" : effectiveVisualizer.getName()));
                    break; // note we pick the first visualizer that volunteers, so load order matters here
                }
            }

            // If no one volunteered, then see if we need to switch back to the user-selected one:
            // (i.e. the previous track had an override but this one doesn't):
            if (!wasSwapped && isFileTriggerActive) {

                // If visualizer rotation is enabled, figure out which one we need to return to:
                boolean visualizerRotationEnabled = AppConfig.getInstance()
                                                             .getVisualizerRotation() != VisualizerRotation.NEVER;
                VisualizationManager.Visualizer visualizerToRestore;
                if (visualizerRotationEnabled) {
                    if (interruptedVisualizerIndex == -1 || interruptedVisualizerIndex >= visualizerRotation.size()) {
                        interruptedVisualizerIndex = 0;
                    }
                    visualizerToRestore = visualizerRotation.get(interruptedVisualizerIndex);
                }
                else {
                    visualizerToRestore = AppConfig.getInstance().getVisualizer();
                }

                if (effectiveVisualizer != visualizerToRestore) {
                    logger.info("Restoring default visualizer");
                    if (effectiveVisualizer != null) {
                        pauseRendering();
                        effectiveVisualizer.stop();
                    }
                    effectiveVisualizer = visualizerToRestore;
                    effectiveVisualizer.initialize(width, height);
                    isFileTriggerActive = false;
                }
            }

            isRenderingPaused = false;
        }
    }

    /**
     * Reports whether this thread is currently running (animating) or not. You can use
     * stop() to stop and kill the thread.
     *
     * @return Whether the thread is currently animating.
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Stops the current animation and terminates this thread.
     */
    public void stop() {
        running = false;
    }

    public void setSize(int w, int h) {
        width = w;
        height = h;
    }

    public void setVisFrame(JFrame frame) {
        visFrame = frame;
    }

    /**
     * Handles the animation loop until this thread is interrupted or terminated.
     */
    @Override
    public void run() {
        // visFrame is set from the EDT before this thread is started, and nulled again when
        // the visualization stops, so it can in principle be read as null here or mid-loop
        // (the in-loop retry carries the same guard). A null frame means there is nothing to
        // render into: refuse to start rather than dying with an uncaught NPE on the
        // dereference below.
        if (visFrame == null) {
            logger.log(Level.WARNING, "No visualization frame available; animation thread exiting without rendering.");
            return;
        }

        running = true;
        hasWarnedOnFrameException = false;
        hasWarnedOnContentsLost = false;

        // Get a handle on the buffer strategy (created by VisualizationWindow):
        BufferStrategy strategy = visFrame.getBufferStrategy();

        // Kludge alert: multi-monitor support is wonky. Seems the last entry contains the actual resolution.
        //   (the first entry contains width*2 x height instead of width x height)
        // This is made worse if your two monitors have different resolutions.
        // For example 1680x1050 and 1920x1080. The "default device" will claim to have 1680+1920 = 3600 width.
        // This might just be the case on my ancient dell laptop running linux version who knows what
        //
        // UPDATE: it doesn't do this on my newer laptop. I think we can pass in the width and height.
        //int deviceCount = env.getScreenDevices().length;
        //width = env.getScreenDevices()[deviceCount - 1].getDisplayMode().getWidth();
        //height = env.getScreenDevices()[deviceCount - 1].getDisplayMode().getHeight();
        int textBoxY = height - ((int) (height / 3));

        logger.log(Level.INFO, "VisualizationThread created; rendering at {0}x{1}", new Object[]{width, height});

        // Initialize the currently selected visualizer from application settings.
        // If visualizer override is enabled, this may change on us as we go, but that's okay.
        // See setTrackInfo.
        effectiveVisualizer = AppConfig.getInstance().getVisualizer();
        effectiveVisualizer.initialize(width, height);

        // Populate the list of Visualizers to rotate:
        visualizerRotation.clear();
        boolean excludeStandard = AppConfig.getInstance().isExcludeBlankVisualizerFromRotation();
        for (VisualizationManager.Visualizer vis : VisualizationManager.getAll()) {
            if (excludeStandard && (vis instanceof VisualizationManager.StandardVisualizer)) {
                continue;
            }
            if (vis.isSupportsFileTriggers()) {
                continue;
            }
            visualizerRotation.add(vis);
        }
        long lastVisualizerRotationMS = System.currentTimeMillis();
        int visualizerRotationIntervalMS = AppConfig.getInstance().getVisualizerRotation().getMinutes() * 60 * 1000;
        boolean visualizerRotationEnabled = AppConfig.getInstance().getVisualizerRotation() != VisualizerRotation.NEVER;
        if (visualizerRotationEnabled && visualizerRotation.size() > 1) {
            logger.info("Will rotate visualizers every " + AppConfig.getInstance().getVisualizerRotation());
        }
        else {
            if (visualizerRotation.size() == 1) {
                logger.info("Visualizer rotation disabled as there's only one visualizer.");
            }
            else {
                logger.info("Visualizer rotation disabled in app settings.");
            }
        }

        // we want to re-render the text overlay every 1s or so (if it's enabled).
        // Issue #136 follow-up: the bouncing position/direction state now lives in
        // BouncingTextOverlay, which keeps the physics testable without a window:
        BouncingTextOverlay bouncingOverlay = BouncingTextOverlay.randomWithin(width, height);
        BufferedImage textOverlay = null;
        VisualizationOverlay overlay = VisualizationOverlay.getInstance();
        // Issue #129: offsetting the baseline into the past forces an immediate first overlay
        // render. A zero baseline can't be trusted to read as "old enough", since nanoTime()
        // has an unspecified origin and could start below our one-second interval. Every
        // subsequent refresh is measured against actual elapsed time:
        long lastOverlayRenderNanos = System.nanoTime() - OVERLAY_REFRESH_INTERVAL_NANOS;

        // Issue #131: per-frame timing for the VisualizerContext. The delta baseline starts at
        // "now" so the first frame of the run reports (approximately) zero elapsed time:
        long lastFrameStartNanos = System.nanoTime();
        long frameCount = 0;

        // Animation loop:
        while (running) {
            // Issue #129: frame pacing uses a monotonic clock, so wall-clock adjustments
            // (NTP sync, the user changing the system time) can't stretch or compress frames:
            long frameStartTimeNanos = System.nanoTime();

            // Issue #131: this frame's elapsed time, measured off the same monotonic clock the
            // pacer uses. Note that the baseline advances on every loop iteration, including the
            // black "please stand by" frames rendered while paused, so a visualizer never sees a
            // giant catch-up delta after a pause. It can still see one after a true stall (GC
            // pause, debugger breakpoint), so visualizers that must not jump clamp it:
            double deltaTimeSeconds = (frameStartTimeNanos - lastFrameStartNanos) / 1_000_000_000.0;
            lastFrameStartNanos = frameStartTimeNanos;
            long thisFrameCount = frameCount++;

            // MPLAY-55: there's a very intermittent and hard to reproduce NPE here where
            //           the strategy can sometimes be null. This retry fires at most once
            //           per run(): a null strategy is either recovered here or the block
            //           below stops the loop, so this message cannot repeat within one run.
            if (strategy == null && visFrame != null) {
                logger.log(Level.INFO, "MPLAY-55 NPE avoidance triggered (strategy was null); retrying once.");
                strategy = visFrame.getBufferStrategy(); // try again, no idea why sometimes 1st time fails
            }
            if (strategy == null) {
                // The retry above didn't produce a strategy (or there is no frame to ask).
                // Dereferencing it would kill the thread with an uncaught NPE, so exit the
                // loop gracefully here, the same way a disposed window is handled below.
                // WARNING rather than FINE: this is the unexpected MPLAY-55 path, and at the
                // default log level (INFO) a FINE message would be invisible - the user would
                // just see a dead visualizer with no trace in the log. The loop breaks
                // immediately, so this can fire at most once per run:
                logger.log(Level.WARNING, "Buffer strategy still null after retry; stopping animation loop.");
                stop();
                break;
            }

            // Animate something.
            // Issue #117: if the visualization window has been disposed while we were between
            // frames (e.g. the user stopped the visualization), the frame's peer goes away and
            // the buffer strategy calls will throw IllegalStateException ("Component must have
            // a valid peer"). We guard this call (and the show() below) and exit the loop
            // gracefully instead of letting the exception blow up as an uncaught error:
            Graphics2D g;
            try {
                g = (Graphics2D) strategy.getDrawGraphics();
            }
            catch (IllegalStateException e) {
                logger.log(Level.FINE, "Visualization window went away; stopping animation loop.", e);
                stop();
                break;
            }
            // Take a single snapshot for the entire frame: the volatile reference can change
            // mid-frame (a progress tick or metadata edit landing between the visualizer call
            // and the overlay call), and we don't want a frame that mixes data from two
            // different moments in time (Issue #107):
            final VisualizationTrackInfo snapshot = trackInfo;

            // Any unexpected failure inside the frame pipeline (for example, a misbehaving
            // third-party visualizer) must not be allowed to kill our animation thread, so we
            // catch and log rather than propagate (Issue #107):
            boolean presentFrame = true;
            try {
                if (isRenderingPaused) {
                    g.setColor(Color.BLACK);
                    g.fillRect(0, 0, width, height); // please stand by
                } else {
                    // Issue #131: the render loop now hands the visualizer a per-frame context
                    // carrying everything it might need (audio analysis, waveform view, graphics
                    // configuration, timing) instead of a bare (Graphics2D, trackInfo) pair.
                    // Issue #133: the audio and waveform views arrive as ONE immutable snapshot
                    // behind ONE volatile read, so a frame can no longer pair this track's spectrum
                    // with the previous track's waveform - which the previous two-reads-per-frame
                    // shape allowed for as long as a track change raced the render. Still one cheap
                    // volatile read per frame, so a track change is picked up on the very next one:
                    VisualizerData visualizerData = AudioPanel.getInstance().getVisualizerData();
                    VisualizerContext context = new VisualizerContext(
                        g,
                        snapshot,
                        visualizerData.getAudio(),
                        visualizerData.getWaveform(),
                        visualizerData.getGeneration(),
                        g.getDeviceConfiguration(),
                        frameStartTimeNanos,
                        deltaTimeSeconds,
                        thisFrameCount,
                        width,
                        height);
                    effectiveVisualizer.renderFrame(context);
                }

                // Draw a "paused" symbol in the center if the media player is paused:
                if (AudioPanel.getInstance().getPanelState() == AudioPanel.PanelState.PAUSED) {
                    Composite oldComposite = g.getComposite();
                    g.setComposite(PAUSED_COMPOSITE); // Issue #136: shared constant, no per-frame allocation
                    g.setColor(Color.LIGHT_GRAY);
                    int centerX = (int) (width / 2d);
                    int centerY = (int) (height / 2d);
                    g.fillRect(centerX - 75, centerY - 80, 50, 160);
                    g.fillRect(centerX + 25, centerY - 80, 50, 160);
                    g.setComposite(oldComposite);
                }

                // Render the text overlay if needed:
                if (textOverlayEnabled) {
                    // Issue #129: refresh based on elapsed time, not a nominal per-frame delay
                    // subtraction. The old approach let slow frames stretch the supposed one
                    // second refresh interval:
                    long nowNanos = System.nanoTime();
                    if (nowNanos - lastOverlayRenderNanos >= OVERLAY_REFRESH_INTERVAL_NANOS) {
                        lastOverlayRenderNanos = nowNanos;
                        overlay.setTrackInfo(snapshot);
                        textOverlay = overlay.render();
                    }

                    if (textOverlay != null) {
                        int overlayBottom = height;
                        if (effectiveVisualizer.reserveBottomGutter()) {
                            overlayBottom = textBoxY;
                        }
                        bouncingOverlay.advanceAndBounce(width, overlayBottom,
                                                         textOverlay.getWidth(), textOverlay.getHeight());

                        // Display transparently if needed:
                        // Issue #136: cache the composite against the last-seen opacity rather than
                        // building a fresh AlphaComposite every frame. Float equality is safe here:
                        // the value comes straight from config and is either unchanged or replaced
                        // wholesale on a settings reload, so there is no partial-update tearing.
                        float overlayOpacity = overlay.getOpacity();
                        if (overlayOpacity != overlayCompositeOpacity) {
                            overlayComposite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, overlayOpacity);
                            overlayCompositeOpacity = overlayOpacity;
                        }
                        g.setComposite(overlayComposite);

                        g.drawImage(textOverlay, bouncingOverlay.getX(), bouncingOverlay.getY(), null);
                    }
                }

                // Issue #129: contentsLost() reports whether the draw buffer was lost since the
                // last getDrawGraphics() call (e.g. a display reconfiguration). Presenting a lost
                // buffer would show stale or garbage contents, so we skip show() for this frame;
                // the next iteration re-renders the full frame from scratch and presents that:
                if (strategy.contentsLost()) {
                    presentFrame = false;
                    // Issue #136: a persistently lost buffer would otherwise log once per frame
                    // (up to 40 warnings/sec at HIGH pacing), so warn only once per visualization,
                    // mirroring how hasWarnedOnFrameException limits the frame-exception log:
                    if (!hasWarnedOnContentsLost) {
                        hasWarnedOnContentsLost = true;
                        logger.warning("Buffer strategy contents lost; skipping presentation of this frame"
                            + " (this is only shown ONCE per visualization).");
                    }
                }
            }
            catch (RuntimeException e) {
                if (!hasWarnedOnFrameException) {
                    hasWarnedOnFrameException = true;
                    logger.log(Level.SEVERE,
                               "Unexpected error while rendering a visualization frame;"
                                   + " skipping to the next frame (this is only shown ONCE per visualization).",
                               e);
                }
            }
            finally {
                g.dispose();
            }

            if (presentFrame) {
                // Issue #117 (cont.): the window can also be disposed between getDrawGraphics()
                // and show(), so this call needs the same graceful handling:
                try {
                    strategy.show();
                }
                catch (IllegalStateException e) {
                    logger.log(Level.FINE, "Visualization window went away mid-frame; stopping animation loop.", e);
                    stop();
                    break;
                }
            }

            // There's a weird bug either in the JRE or possibly in the OS where lack of regular
            // mouse movement over the window will cause the priority of the thread to get ramped
            // down quite noticeably. This call to sync() magically stops that from happening.
            Toolkit.getDefaultToolkit().sync();

            try {
                // If we've exceeded our animationDelay time then there's no need to sleep:
                // Otherwise, sleep for the remainder of our animationDelay time between frames.
                // Issue #129: all pacing math is done off the monotonic clock (see
                // frameStartTimeNanos above), with nanosecond precision so the sleep is as
                // accurate as the platform allows:
                long remainingNanos = (frameStartTimeNanos + (animationSpeed.delayMs * 1_000_000L)) - System.nanoTime();
                if (remainingNanos > 0) {
                    Thread.sleep(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
                }
            } catch (InterruptedException ignored) {
                stop();
            }

            // Handle visualizer rotation if enabled:
            if (visualizerRotationEnabled && visualizerRotation.size() > 1 && !isFileTriggerActive) {
                long now = System.currentTimeMillis();
                if ((now - lastVisualizerRotationMS) > visualizerRotationIntervalMS) {
                    // A misbehaving visualizer must not be able to kill our animation thread
                    // here either (Issue #107):
                    VisualizationManager.Visualizer previousVisualizer = effectiveVisualizer;
                    try {
                        lastVisualizerRotationMS = now;
                        logger.info("Rotating to next visualizer");
                        int index = getCurrentVisualizerIndex() + 1;
                        if (index >= visualizerRotation.size()) {
                            index = 0;
                        }
                        effectiveVisualizer.stop();
                        effectiveVisualizer = visualizerRotation.get(index);
                        effectiveVisualizer.initialize(width, height);
                    }
                    catch (RuntimeException e) {
                        // The rotation failed somewhere mid-swap (most likely the new
                        // visualizer blew up during initialize), which can leave us holding a
                        // stopped visualizer and pointing at a half-initialized one. Restore
                        // the previous visualizer and re-initialize it so the render loop
                        // keeps something usable:
                        logger.log(Level.SEVERE, "Unexpected error while rotating visualizers; "
                            + "reverting to the previous visualizer.", e);
                        try {
                            effectiveVisualizer = previousVisualizer;
                            previousVisualizer.initialize(width, height);
                        }
                        catch (RuntimeException restoreFailed) {
                            logger.log(Level.SEVERE, "Could not restore the previous visualizer either; "
                                + "rotation disabled until next restart.", restoreFailed);
                        }
                    }
                }
            }
        }

        effectiveVisualizer.stop();
        effectiveVisualizer = null;
    }

    /**
     * Returns the index of the effective visualizer, or -1 if not found in the rotation.
     */
    private int getCurrentVisualizerIndex() {
        int index = -1;
        for (int i = 0; i < visualizerRotation.size(); i++) {
            if (visualizerRotation.get(i).name.equals(effectiveVisualizer.name)) {
                index = i;
                break;
            }
        }
        return index;
    }

    /**
     * Invoked internally if we need to temporarily pause rendering, for example to swap
     * out the current visualizer for a different one. Calling code must set
     * isRenderingPaused back to false once the new visualizer is in place!
     */
    private void pauseRendering() {
        // We don't want to stop() and initialize() visualizers that are in the process of rendering
        // something, because bad things like NPEs will happen. So, we set a flag here to stop sending
        // renderFrame() messages to whatever visualizer is active, then wait a short amount of time
        // to make sure that any renders currently in progress finish, before we proceed:
        isRenderingPaused = true;
        try {
            Thread.sleep(animationSpeed.delayMs * 2L); // sit out a frame or two
        }
        catch (InterruptedException ignored) {
        }
    }
}
