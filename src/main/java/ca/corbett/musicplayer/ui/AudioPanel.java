package ca.corbett.musicplayer.ui;

import ca.corbett.extras.MessageUtil;
import ca.corbett.extras.audio.PlaybackListener;
import ca.corbett.extras.audio.PlaybackThread;
import ca.corbett.extras.image.ImagePanel;
import ca.corbett.extras.image.ImagePanelConfig;
import ca.corbett.musicplayer.actions.ReloadUIAction;
import ca.corbett.musicplayer.audio.AudioData;
import ca.corbett.musicplayer.audio.AudioMetadata;
import ca.corbett.musicplayer.audio.AudioUtil;

import javax.sound.sampled.LineUnavailableException;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Represents the audio panel, which presents a visual representation of the currently loaded
 * track, along with controls like next, prev, play, pause, and so on. Our list of control
 * buttons also reaches out to the extension manager so that extensions can register additional
 * action buttons for us to display on our control panel.
 *
 * @author scorbo2
 * @since 2025-03-23
 */
public class AudioPanel extends JPanel implements UIReloadable {

    private final static Logger logger = Logger.getLogger(AudioPanel.class.getName());

    public static final int WAVEFORM_HEIGHT = 140;

    private MessageUtil messageUtil;
    private static AudioPanel instance;
    private final Timer resizeTimer;

    public enum PanelState {
        IDLE, PLAYING, PAUSED
    }

    private volatile AudioData audioData;
    private PlaybackThread playbackThread;
    private float playbackPosition; // 0f==start, 1f==end

    // The most recent track info snapshot handed to the visualization window, or null if the
    // window is not currently displaying one. Only ever accessed on the EDT. The snapshot
    // itself is immutable, so it is safe for the visualization thread to read it from its
    // render loop (Issue #107):
    private VisualizationTrackInfo publishedTrackInfo;
    private volatile long currentRequestId;
    private volatile long activePlaybackRequestId;
    private volatile long playbackGeneration;

    // Issue #131: the visualizer-facing views of the currently loaded track, published to the
    // visualization thread through a single volatile reference (same pattern as publishedTrackInfo /
    // Issue #107). One reference for the whole set, not one per view: VisualizerData is immutable,
    // so the render loop reads it once per frame and cannot pair this track's spectrum with the
    // previous track's waveform - which is exactly what two sibling volatile fields allowed, since
    // the EDT had to write them one after the other. The initial instance is deliberately neutral
    // (no timeline, no peaks), so getVisualizerData() is never null:
    private volatile VisualizerData visualizerData = VisualizerData.neutral();

    private float markPosition;

    private final ImagePanel imagePanel;
    private BufferedImage waveformImage;

    // Monotonically increasing counter used to discard waveform renders that were submitted for
    // an older set of waveform settings. Incremented on the EDT each time a settings-driven
    // regeneration is requested (Issue #123). Every render result carries the generation it was
    // submitted under, and is only applied if that is still the latest generation - this stops an
    // in-flight render for stale settings from flashing on screen after a newer one has been
    // requested. It is read by the render worker (keepGoing guard) and by the EDT (apply guard),
    // so it must be volatile:
    private volatile long waveformReloadGeneration;

    private final List<AudioPanelListener> panelListeners;
    private PanelState panelState;

    private AudioPanel() {
        // Create and configure our image panel properties.
        // These settings are strictly internal and cannot be overridden by clients:
        ImagePanelConfig imagePanelProperties = ImagePanelConfig.createDefaultProperties();
        imagePanelProperties.setDisplayMode(ImagePanelConfig.DisplayMode.STRETCH);
        imagePanelProperties.setEnableMouseDragging(false);
        imagePanelProperties.setEnableZoomOnMouseClick(false);
        imagePanelProperties.setEnableZoomOnMouseWheel(false);
        imagePanel = new ImagePanel((BufferedImage) null, imagePanelProperties);
        imagePanel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                handleImagePanelClick(e);
            }
        });
        imagePanel.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                resizeTimer.restart();
            }
        });

        resizeTimer = new Timer(100, new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                redrawWaveform();
            }
        });
        resizeTimer.setRepeats(false);
        resizeTimer.setCoalesce(false);

        // Misc:
        setPreferredSize(new Dimension(400, WAVEFORM_HEIGHT));
        panelState = PanelState.IDLE;
        playbackPosition = 0f;
        markPosition = 0f;
        currentRequestId = 0L;
        activePlaybackRequestId = 0L;
        playbackGeneration = 0L;
        publishedTrackInfo = null;
        panelListeners = new ArrayList<>();

        // Lay out the UI:
        initComponents();

        // Register to receive reloadUI events:
        ReloadUIAction.getInstance().registerReloadable(this);

        // Listen for metadata edits made elsewhere in the app (ID3 editor, lyrics editor),
        // so we can republish an updated snapshot to the visualization window (Issue #107):
        AudioMetadata.addChangeListener(this::metadataChanged);
    }

    public static AudioPanel getInstance() {
        if (instance == null) {
            instance = new AudioPanel();
        }

        return instance;
    }

    /**
     * Invoked from AudioPanelIdleAnimation
     *
     * @param image An image to set in this panel.
     */
    public void setIdleImage(BufferedImage image) {
        imagePanel.setImage(image);
    }

    /**
     * Registers an AudioPanelListener to receive events from this panel.
     *
     * @param listener The new listener to register.
     */
    public void addAudioPanelListener(AudioPanelListener listener) {
        panelListeners.add(listener);
    }

    /**
     * Unregisters a listener from this panel.
     *
     * @param listener The listener to unregister.
     */
    public void removeAudioPanelListener(AudioPanelListener listener) {
        panelListeners.remove(listener);
    }

    public AudioData getAudioData() {
        return audioData;
    }

    public void setAudioData(AudioData data) {
        if (data == null) {
            currentRequestId = 0L;
        }
        setAudioDataInternal(data);
    }

    public boolean applyLoadedAudioData(long requestId, AudioData data) {
        if (!AudioLoadCoordinator.getInstance().isCurrentRequest(requestId)) {
            return false;
        }

        setAudioDataInternal(data);
        currentRequestId = requestId;
        return true;
    }

    public void playRequest(long requestId) {
        if (audioData == null || currentRequestId != requestId || !AudioLoadCoordinator.getInstance().isCurrentRequest(requestId)) {
            return;
        }

        play();
    }

    /**
     * Asks the background renderer to rasterize the waveform for the given request.
     * <p>
     * Requests are coalesced by {@link WaveformRenderer}, so it is both safe and cheap to call
     * this repeatedly: at most one render is in flight and at most one is queued, and any
     * queued request is replaced by the most recent one. We no longer track "in progress" and
     * "pending" flags of our own, because the renderer's single-slot queue is exactly the same
     * mechanism with far fewer ways to get it wrong.
     * </p>
     *
     * @param requestId The request that this refresh is being made on behalf of.
     */
    public void refreshWaveformForRequest(long requestId) {
        if (!isRenderableRequest(requestId)) {
            return;
        }

        AudioData dataToRender = audioData;
        WaveformRenderer.getInstance().requestRender(new WaveformRenderer.RenderRequest(
                dataToRender,
                () -> isRenderableRequest(requestId),
                image -> applyRenderedWaveform(requestId, dataToRender, image)));
    }

    /**
     * Returns true if the given request still describes the track we are showing, and is
     * therefore worth rendering (or worth applying a previously rendered image for).
     */
    private boolean isRenderableRequest(long requestId) {
        return audioData != null
            && currentRequestId == requestId
            && AudioLoadCoordinator.getInstance().isCurrentRequest(requestId);
    }

    /**
     * Applies a freshly rendered waveform image. Invoked on the EDT by {@link WaveformRenderer}.
     *
     * @param requestId The request the render was made for.
     * @param renderedFor The data that was actually rendered, used to spot a track change.
     * @param image The rendered image, or null if there was nothing to render.
     */
    private void applyRenderedWaveform(long requestId, AudioData renderedFor, BufferedImage image) {
        // A null image just means no peak buckets had been collected yet, which is entirely
        // normal early in a track's life. Nothing to draw, so nothing to do.
        if (image == null) {
            return;
        }

        // Only apply it if nothing has superseded this render since we submitted it:
        if (audioData == renderedFor && isRenderableRequest(requestId)) {
            waveformImage = image;
            redrawWaveform();
        }
    }

    private void setAudioDataInternal(AudioData data) {
        // If we already had data, make sure we're stopped:
        if (audioData != null || panelState != PanelState.IDLE) {
            // stop() publishes a null track info snapshot, so the visualization window stops
            // displaying the old track (Issue #107):
            stop(false);
            audioData = null;
        }

        // Any render still queued belongs to the track we just threw away, so drop it rather
        // than let the worker render an image we are never going to display.
        WaveformRenderer.getInstance().cancelPending();

        // If the new data is null, switch on the idle animation:
        if (data == null) {
            // Issue #131: drop the visualizer-facing views too, so a visualizer can never see
            // the unloaded track's waveform lingering behind the idle animation:
            visualizerData = VisualizerData.neutral();
            AudioPanelIdleAnimation.getInstance().go();
            return;
        }

        AudioPanelIdleAnimation.getInstance().stop();
        waveformImage = data.getWaveformImage();
        audioData = data;

        // Issue #131: publish one immutable snapshot of the new track's visualizer-facing views.
        // The analysis starts in the STOPPED state, which reads as neutral/unavailable until
        // playback begins - exactly the "not available yet" behavior design doc §3.7 calls for,
        // since the decode pass that populates the timeline has only just been scheduled:
        visualizerData = new VisualizerData(
            new SpectrumAudioAnalysis(data.getSpectrumTimeline()),
            new WaveformPeaksAccess(data.getWaveformPeaks()));

        markPosition = 0f;
        playbackPosition = 0f;
        redrawWaveform();
        NowPlayingPanel.getInstance().setNowPlaying(data);

        // Build a fresh, immutable snapshot for the newly loaded track (Issue #107). We
        // deliberately do not publish it to the visualization window here: as before, the
        // window only picks up track info on the first playback progress tick, or on a
        // metadata change while it is already displaying this track:
        VisualizationTrackInfo newTrackInfo = new VisualizationTrackInfo.Builder()
            .sourceFile(data.getSourceFile())
            .artist(data.getMetadata().getAuthor())
            .title(data.getMetadata().getTitle())
            .album(data.getMetadata().getAlbum())
            .currentTimeSeconds(0)
            .totalTimeSeconds(audioData.getDurationSeconds())
            .build();
        fireAudioLoadedEvent(newTrackInfo);
    }

    /**
     * If an audio clip is already loaded into the AudioPanel, this method will play it.
     * If the audio panel has nothing, we'll ask the Playlist for whatever is selected,
     * and then load and play that. If the playlist is empty, then this does nothing.
     */
    public void play() {

        // If we're already playing, just ignore this:
        if (panelState == PanelState.PLAYING) {
            return;
        }

        // If we're paused, we can resume:
        if (panelState == PanelState.PAUSED) {
            pause(); // hitting pause() again while paused is treated as a "resume"
            return;
        }

        // If we don't already have audio data loaded, ask our playlist
        // for whatever is currently selected:
        if (audioData == null) {
            if (Playlist.getInstance().hasSelection()) {
                Playlist.getInstance().loadSelected();
            } else {
                Playlist.getInstance().loadNext();
            }
        }

        // If it's still null, we got nothing, so there's nothing to play:
        if (audioData == null) {
            return;
        }

        // Set starting offset if set:
        long startOffset = 0;
        if (markPosition > 0f) {
            startOffset = positionToMillis(markPosition);
        }

        internalPlay(currentRequestId, startOffset);
    }

    public void next() {
        if (panelState != PanelState.IDLE) {
            stop();
        }
        Playlist.getInstance().loadNext();
    }

    public void prev() {
        if (panelState != PanelState.IDLE) {
            stop();
        }
        Playlist.getInstance().loadPrev();
    }

    /**
     * Pauses playing, if playback was in progress, or unpauses it if it was paused.
     * In the paused state, you can also resume by calling play().
     * <p>
     * Implementation note: if we're playing, all this method really does is update
     * the markPosition to the latest play position of the playback thread. Then
     * we stop and delete the playback thread. When we "resume" later, we're really
     * creating a new playback thread and giving it the markPosition from the last one.
     * But while the panel is in the paused state, the user can left click anywhere
     * on our waveform to move the mark position somewhere else. In that case, we
     * will "resume" from that mark position and not from the last play position
     * of the previous thread. This is a deliberate choice on my part as I find
     * it to be the least surprising behaviour. Basically we always want to "resume"
     * from the mark position, whether it was explicitly set by the user or
     * calculated by us when the pause button was hit.
     * </p>
     * <p>
     *     Note: if the current player state is IDLE, this does nothing.
     * </p>
     */
    public void pause() {
        // Wonky case maybe, but let's avoid NullPointerExceptions if someone tries
        // to pause us when nothing is loaded:
        if (audioData == null) {
            return;
        }

        final long durationMillis = getDurationMillis();

        // If we were already paused, treat this as "resume":
        if (panelState == PanelState.PAUSED) {
            long startOffset = positionToMillis(markPosition);
            internalPlay(currentRequestId, startOffset);
            return;
        }

        // If we were playing, treat this as a "pause":
        if (panelState == PanelState.PLAYING) {
            panelState = PanelState.PAUSED;
            playbackGeneration++;
            activePlaybackRequestId = 0L;
            playbackThread.stop();
            markPosition = millisToPosition(playbackThread.getCurrentOffset(), durationMillis);
            playbackThread = null;
            // Issue #131: freeze the spectrum where it was. setPlaybackState commits the position
            // as of this instant, so a visualizer keeps rendering the last known frame instead of
            // snapping back to the previous 250 ms tick:
            SpectrumAudioAnalysis analysis = currentAudioAnalysis();
            if (analysis != null) {
                analysis.setPlaybackState(PlaybackState.PAUSED);
            }
            redrawWaveform();
        }
    }

    /**
     * Stops playing, if playback was in progress, or does nothing if it wasn't.
     * This can be invoked programmatically, and is also invoked from the stop button,
     * if the control panel is visible and the user clicks it.
     */
    public void stop() {
        stop(true);
    }

    private void stop(boolean cancelPendingLoads) {
        panelState = PanelState.IDLE;
        playbackGeneration++;
        activePlaybackRequestId = 0L;
        // Issue #131: stopped playback is deliberately "unavailable" to visualizers - all reads
        // report neutral zeros until the next play commits a position again:
        SpectrumAudioAnalysis analysis = currentAudioAnalysis();
        if (analysis != null) {
            analysis.setPlaybackState(PlaybackState.STOPPED);
        }
        if (playbackThread != null) {
            playbackThread.stop();
            playbackThread = null;
        }

        if (cancelPendingLoads) {
            AudioLoadCoordinator.getInstance().cancelPendingRequests();
        }

        publishTrackInfo(null);
        setPlaybackPosition(0);
        markPosition = 0f; // arbitrary decision - "stop" should clear any current mark position
        redrawWaveform();
        fireStateChangedEvent();
    }

    /**
     * Returns the current state of this panel.
     * <ul>
     * <li><b>IDLE</b> - neither playing nor recording.
     * <li><b>PLAYING</b> - currently playing audio.
     * <li><b>RECORDING</b> - currently recording audio.
     * </ul>
     *
     * @return One of the PanelState enum values as described above.
     */
    public PanelState getPanelState() {
        return panelState;
    }

    /**
     * Returns the immutable visualizer-facing snapshot of the currently loaded track: its audio
     * analysis, its waveform view, and the generation identifying them as belonging to one track.
     * Never null - before the first track is loaded (and after a stop/clear) it is a neutral
     * snapshot whose views report unavailability and return zeros, per the
     * {@link AudioAnalysis} contract.
     * <p>
     * This is deliberately the <em>only</em> accessor for that data. Handing out the analysis and
     * the waveform through separate getters would invite callers to read them separately, which is
     * precisely how a render frame ends up showing one track's spectrum behind another track's
     * waveform: each reference is volatile and consistent on its own, but two reads of two
     * references are not a pair. Read this once per frame instead - see
     * {@link VisualizationThread}, which does exactly that and copies the values into the
     * {@link VisualizerContext} it builds.
     * </p>
     *
     * @return The current snapshot. Never null.
     */
    public VisualizerData getVisualizerData() {
        return visualizerData;
    }

    /**
     * Returns the playback-side handle for the currently published track's analysis - the object
     * this panel <em>drives</em> with position ticks and state transitions, as opposed to the
     * read-only view visualizers receive inside {@link VisualizerContext}.
     *
     * @return The analysis to drive, or null if the published view is not one we know how to drive.
     */
    private SpectrumAudioAnalysis currentAudioAnalysis() {
        return driveableAnalysisOf(visualizerData);
    }

    /**
     * Extracts the concrete analysis this panel can drive from a published snapshot.
     * <p>
     * The snapshot types its audio view as the {@link AudioAnalysis} interface, while the mutators
     * ({@code updatePosition}, {@code setPlaybackState}) exist only on the concrete
     * {@link SpectrumAudioAnalysis}. This panel creates every instance it publishes, so the match is
     * expected to succeed; it is written as a pattern-match returning null anyway, because the
     * deferred live-tap design (design doc §9) could one day publish something else, and skipping a
     * position tick with a log line beats a ClassCastException in the playback path.
     * </p>
     * <p>
     * Package-private and static, for the same reason {@link #isRenderStillCurrent} is: constructing
     * an AudioPanel pulls in the whole Swing UI, which a unit test must not do.
     * </p>
     *
     * @param data The currently published snapshot. Must not be null.
     * @return The analysis to drive, or null if the snapshot's view is not driveable here.
     */
    static SpectrumAudioAnalysis driveableAnalysisOf(VisualizerData data) {
        AudioAnalysis published = data.getAudio();
        if (published instanceof SpectrumAudioAnalysis analysis) {
            return analysis;
        }
        logger.warning("Published visualizer audio view is a " + published.getClass().getName()
            + ", which this panel cannot drive; skipping a playback update");
        return null;
    }

    /**
     * Returns the pixel dimensions of the current audio waveform image, if there is one, or
     * null otherwise.
     *
     * @return A Dimension object representing the size of the waveform image, or null.
     */
    public Dimension getWaveformDimensions() {
        Dimension dim = null;

        if (imagePanel.getImage() != null) {
            dim = new Dimension(imagePanel.getImage().getWidth(), imagePanel.getImage().getHeight());
        }

        return dim;
    }

    /**
     * Invoked internally to lay out all UI components.
     */
    private void initComponents() {
        setLayout(new BorderLayout());
        add(imagePanel, BorderLayout.CENTER);
        add(NowPlayingPanel.getInstance(), BorderLayout.NORTH);
        add(ControlPanel.getInstance(), BorderLayout.SOUTH);
    }

    /**
     * Renders a visible vertical tracking line overtop of the current waveform to indicate
     * the current playback position. If the playback position is 0, this will simply render
     * the waveform itself with no tracking line.
     *
     * @param pos From 0 - 1, indicating the percentage of the image width (eg. 0.5 == middle).
     */
    private void setPlaybackPosition(float pos) {
        // If we have no waveform or audio data, reset to 0 and we're done:
        if (waveformImage == null || audioData == null) {
            playbackPosition = 0f;
            return;
        }

        // Keep it in range:
        playbackPosition = (pos < 0f) ? 0 : Math.min(pos, 1f);

        redrawWaveform();
    }

    /**
     * Clears the current waveform image.
     */
    public void clear() {
        if (panelState != PanelState.IDLE) {
            stop();
        }
        audioData = null;
        waveformImage = null;
        redrawWaveform();
    }

    @Override
    public void reloadUI() {
        regenerateWaveformImage();
    }

    /**
     * Forces a regeneration of the waveform currently on display, for example after the user
     * changes the waveform settings (colours, resolution, width limit and so on) in the settings
     * dialog.
     * <p>
     * The rasterization itself happens off the EDT on the shared {@link WaveformRenderer} worker,
     * and the resulting image is applied on the EDT once it is ready. This method therefore
     * returns immediately and does <em>not</em> guarantee that the waveform image has been updated
     * by the time it returns. That was the bug in Issue #123: the full waveform used to be rendered
     * synchronously on the EDT, which froze the UI for long tracks or high-resolution settings - a
     * hard block of well over a second in the worst case.
     * </p>
     * <p>
     * Requests are coalesced by the renderer (latest wins), so it is both safe and cheap to call
     * this repeatedly. Results for a track that has since been replaced are discarded.
     * </p>
     */
    public void regenerateWaveformImage() {
        // Capture the track we are regenerating for, so the background render and its guards all
        // operate against one stable reference rather than re-reading the field later:
        AudioData dataToRender = audioData;
        if (dataToRender == null) {
            return;
        }

        // Stamp this request with the current reload generation. If another regeneration is
        // requested before this one completes, the generation moves on and this result is dropped
        // instead of flashing stale settings on screen (Issue #123):
        long generationForThisRender = ++waveformReloadGeneration;

        WaveformRenderer.getInstance().requestRender(new WaveformRenderer.RenderRequest(
            dataToRender,
            // Drop the request before rendering it if the track has been swapped out, or if a newer
            // settings change has already superseded it:
            () -> isRenderStillCurrent(audioData, waveformReloadGeneration, dataToRender, generationForThisRender),
            image -> applyReloadedWaveform(dataToRender, generationForThisRender, image)));
    }

    /**
     * Applies a waveform image produced by a settings-driven regeneration. Invoked on the EDT by
     * {@link WaveformRenderer}. The image is only applied if the track we rendered is still the one
     * on display, and no newer regeneration request has superseded it.
     *
     * @param renderedFor         The track this image was rendered for.
     * @param submittedGeneration The reload generation this render was submitted under.
     * @param image               The rendered image, or null if there was nothing to render.
     */
    private void applyReloadedWaveform(AudioData renderedFor, long submittedGeneration, BufferedImage image) {
        // A null image just means there were no peak buckets to render yet, which is normal early
        // in a track's life. Nothing to draw, so nothing to do:
        if (image == null) {
            return;
        }

        // Only apply it if nothing has superseded this render since we submitted it:
        if (isRenderStillCurrent(audioData, waveformReloadGeneration, renderedFor, submittedGeneration)) {
            waveformImage = image;
            redrawWaveform();
        }
    }

    /**
     * Answers the single question that governs whether a waveform render is still worth keeping:
     * has anything superseded it since it was submitted? A render is superseded if the track it was
     * made for is no longer the one on display, or if a newer settings-driven regeneration has
     * moved the reload generation on (Issue #123). This is the one source of truth for that
     * decision, shared by the pre-render {@code keepGoing} guard and the post-render apply check.
     *
     * @param displayedTrack    The track currently on display, or null if the panel is empty.
     * @param currentGeneration The panel's current waveform reload generation.
     * @param submittedTrack    The track the render in question was submitted for.
     * @param submittedGeneration The reload generation the render was submitted under.
     * @return True if the render is still current and should be rendered and/or applied.
     */
    static boolean isRenderStillCurrent(AudioData displayedTrack, long currentGeneration,
                                        AudioData submittedTrack, long submittedGeneration) {
        return displayedTrack == submittedTrack && currentGeneration == submittedGeneration;
    }

    /**
     * Re-draws the current waveform, if there is one, or clears the panel if not.
     * If you want to force a recalculation of the waveform image, use regenerateWaveform instead.
     */
    private void redrawWaveform() {
        // If we have no waveform image, we're done here:
        if (waveformImage == null || audioData == null) {
            imagePanel.setImage(null);
            return;
        }

        BufferedImage buf = new BufferedImage(imagePanel.getWidth(),
                imagePanel.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = (Graphics2D) buf.createGraphics();
        graphics.drawImage(waveformImage, 0, 0, buf.getWidth(), buf.getHeight(), null);

        // Add the playback position if not at the extreme edges:
        if (playbackPosition > 0.01f && playbackPosition < 0.99f) {
            int x = (int) (buf.getWidth() * playbackPosition);
            graphics.setColor(Color.RED);
            graphics.setXORMode(Color.GREEN);
            graphics.drawLine(x, 0, x, buf.getHeight());
            graphics.drawLine(x + 1, 0, x + 1, buf.getHeight());
        }

        // Draw the marker position if any:
        if (markPosition > 0f) {
            int x = (int) (imagePanel.getWidth() * markPosition);
            graphics.setColor(Color.BLACK);
            graphics.setXORMode(Color.WHITE);
            graphics.drawLine(x, 0, x, imagePanel.getHeight());
        }

        graphics.dispose();
        imagePanel.setImage(buf);
    }

    private void handleImagePanelClick(MouseEvent e) {
        // Ignore this click if we're currently playing or if we have no audio data:
        if (panelState == PanelState.PLAYING || audioData == null) {
            return;
        }

        // If we're not paused, you can right click to clear the current marker:
        // (if we are paused, we want to resume play from that marker)
        if (panelState != PanelState.PAUSED) {
            // Clear previous mark point or selection:
            markPosition = 0f;
        }

        // If it was a left click, set the new mark point:
        if (e.getButton() == MouseEvent.BUTTON1) {
            markPosition = e.getX() / (float) imagePanel.getWidth();
        }

        // Redraw with these settings:
        redrawWaveform();
    }

    /**
     * Notifies all listeners that an audio clip has been loaded into this panel.
     *
     * @param trackInfo Information about the track that was loaded
     */
    private void fireAudioLoadedEvent(VisualizationTrackInfo trackInfo) {
        for (AudioPanelListener listener : panelListeners) {
            listener.audioLoaded(this, trackInfo);
        }
    }

    /**
     * Publishes a new track info snapshot to the visualization window, and remembers it as
     * the current one. Pass null to indicate that nothing is currently playing.
     * <p>
     * This must be invoked on the EDT. The visualization thread receives the snapshot through
     * a volatile reference, so it is safe for it to read the snapshot from its render loop
     * (Issue #107).
     * </p>
     *
     * @param info The snapshot to publish, or null for nothing playing.
     */
    private void publishTrackInfo(VisualizationTrackInfo info) {
        publishedTrackInfo = info;
        VisualizationWindow.getInstance().setTrackInfo(info);
    }

    /**
     * Handles metadata edits made elsewhere in the app - such as the ID3 editor or the lyrics
     * editor - which are broadcast by AudioMetadata. If the edited track is the one the
     * visualization window is currently displaying, we publish an updated snapshot so the
     * change becomes visible there. May be invoked from any thread (AudioMetadata fires change
     * events on whichever thread called saveMetadata), so it defers its work to the EDT if
     * needed.
     *
     * @param changed The metadata that was changed.
     */
    private void metadataChanged(AudioMetadata changed) {
        // Everything below touches EDT-owned state (audioData, publishedTrackInfo), but
        // AudioMetadata doesn't promise us the EDT - so hop over if we're not already there
        // (Issue #107):
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> metadataChanged(changed));
            return;
        }

        if (audioData == null || publishedTrackInfo == null) {
            return; // nothing loaded, or the window is not displaying anything
        }
        if (!Objects.equals(publishedTrackInfo.getSourceFile(), changed.getSourceFile())) {
            return; // the edited track is not the one being displayed
        }

        // Publish an updated snapshot, carrying over the current playback time from the
        // snapshot we're updating (Issue #107):
        publishTrackInfo(new VisualizationTrackInfo.Builder(publishedTrackInfo)
            .title(changed.getTitle())
            .artist(changed.getAuthor())
            .album(changed.getAlbum())
            .build());
    }

    /**
     * Notifies all listeners that our state has changed.
     */
    private void fireStateChangedEvent() {
        for (AudioPanelListener listener : panelListeners) {
            listener.stateChanged(this, panelState);
        }
    }

    /**
     * Invoked internally when playing or resuming play from a paused state.
     *
     * @param startOffset The offset from which to begin playing.
     */
    private void internalPlay(long startOffset) {
        internalPlay(currentRequestId, startOffset);
    }

    private void internalPlay(long requestId, long startOffset) {
        try {
            panelState = PanelState.PLAYING;
            long generation = ++playbackGeneration;
            activePlaybackRequestId = requestId;

            // Issue #131: move the visualizer-facing analysis into PLAYING and seed it with the
            // start offset, so the spectrum is position-correct from the very first frame - even
            // when resuming from a mark position or seeking, neither of which waits for the first
            // 250 ms progress tick. Doing this before AudioUtil.play() also means the playback
            // listener's first updateProgress() can never land on a STOPPED analysis:
            SpectrumAudioAnalysis analysis = currentAudioAnalysis();
            if (analysis != null) {
                analysis.updatePosition(startOffset);
                analysis.setPlaybackState(PlaybackState.PLAYING);
            }

            playbackThread = AudioUtil.play(audioData, startOffset, createPlaybackListener(requestId, generation));
            fireStateChangedEvent();
        } catch (IOException | LineUnavailableException exc) {
            getMessageUtil().error("Playback error", "Problem playing audio: " + exc.getMessage(), exc);
            playbackThread = null;
            panelState = PanelState.IDLE;
            SpectrumAudioAnalysis failedAnalysis = currentAudioAnalysis();
            if (failedAnalysis != null) {
                failedAnalysis.setPlaybackState(PlaybackState.STOPPED);
            }
            fireStateChangedEvent();
        }
    }

    private PlaybackListener createPlaybackListener(long requestId, long generation) {
        // Issue #131: capture the analysis belonging to this playback. The listener is created
        // from internalPlay(), immediately after setAudioDataInternal() has published the views
        // for this track, and the requestId/generation guard below already dies on any track
        // change - capturing the reference here just makes the pairing explicit and immune to a
        // replacement racing in between the guard check and the position update:
        final SpectrumAudioAnalysis analysisForThisPlayback = currentAudioAnalysis();

        return new PlaybackListener() {
            @Override
            public void started() {
            }

            @Override
            public void stopped(PlaybackThread.StopReason stopReason) {
                runIfCurrentOnEdt(requestId, generation, () -> {
                    // If we stopped because we ran out of audio data, hit next()
                    if (panelState == PanelState.PLAYING && stopReason != PlaybackThread.StopReason.INTERRUPTED) {
                        next();
                    }
                });
            }

            @Override
            public boolean updateProgress(long curMillis, long totalMillis) {
                if (!isCurrentPlayback(requestId, generation) || audioData == null) {
                    return false;
                }

                // Issue #131: feed the millisecond position straight into the visualizer-facing
                // analysis. This is the value that used to be truncated to whole seconds for the
                // track info snapshot (design doc §2.4: far too coarse for audio reactivity);
                // the analysis keeps the full precision and interpolates between ticks itself.
                // Thread-safe by construction (synchronized mutator, immutable snapshot publish),
                // and the render thread is the only reader:
                if (analysisForThisPlayback != null) {
                    analysisForThisPlayback.updatePosition(curMillis);
                }

                long safeTotal = totalMillis > 0 ? totalMillis : getDurationMillis();
                float pos = millisToPosition(curMillis, safeTotal);

                runIfCurrentOnEdt(requestId, generation, () -> {
                    setPlaybackPosition(pos);

                    // Build a new immutable snapshot for this progress tick (Issue #107). We
                    // seed it from the last snapshot we published - if any - so that metadata
                    // edits made during playback are not lost, and fall back to the loaded
                    // track's metadata for the very first tick:
                    VisualizationTrackInfo.Builder builder = (publishedTrackInfo == null)
                        ? new VisualizationTrackInfo.Builder()
                              .sourceFile(audioData.getSourceFile())
                              .title(audioData.getMetadata().getTitle())
                              .artist(audioData.getMetadata().getAuthor())
                              .album(audioData.getMetadata().getAlbum())
                        : new VisualizationTrackInfo.Builder(publishedTrackInfo);
                    publishTrackInfo(builder
                        .currentTimeSeconds((int) (curMillis / 1000))
                        .totalTimeSeconds(audioData.getDurationSeconds())
                        .build());
                });
                return true;
            }
        };
    }

    private long getDurationMillis() {
        if (audioData == null) {
            return 1L;
        }

        int seconds = audioData.getDurationSeconds();
        if (seconds <= 0 && audioData.getMetadata() != null) {
            seconds = audioData.getMetadata().getDurationSeconds();
        }
        return Math.max(1L, seconds * 1000L);
    }

    private long positionToMillis(float pos) {
        float clamped = Math.max(0f, Math.min(pos, 1f));
        return (long) (clamped * getDurationMillis());
    }

    private float millisToPosition(long millis, long totalMillis) {
        long safeTotal = Math.max(1L, totalMillis);
        float raw = (float) millis / (float) safeTotal;
        return Math.max(0f, Math.min(raw, 1f));
    }

    private void runIfCurrentOnEdt(long requestId, long generation, Runnable task) {
        Runnable guardedTask = () -> {
            if (!isCurrentPlayback(requestId, generation)) {
                return;
            }
            task.run();
        };

        if (SwingUtilities.isEventDispatchThread()) {
            guardedTask.run();
        }
        else {
            SwingUtilities.invokeLater(guardedTask);
        }
    }

    private boolean isCurrentPlayback(long requestId, long generation) {
        return playbackGeneration == generation
            && activePlaybackRequestId == requestId
            && currentRequestId == requestId;
    }

    private MessageUtil getMessageUtil() {
        if (messageUtil == null) {
            messageUtil = new MessageUtil(this, logger);
        }
        return messageUtil;
    }
}
