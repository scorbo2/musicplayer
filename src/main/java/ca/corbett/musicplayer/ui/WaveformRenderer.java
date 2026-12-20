package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.AudioData;

import javax.swing.SwingUtilities;
import java.awt.image.BufferedImage;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Rasterizes waveform images off the Event Dispatch Thread.
 * <p>
 * Waveform rendering is inherently serialized: rendering the same track twice produces the
 * same image, and only the most recent result is ever worth showing. Rather than spawning a
 * throwaway {@link Thread} for every refresh request, this class owns exactly one daemon
 * worker and keeps at most a single request queued behind the one that is in flight. A newer
 * request simply overwrites the pending one, so a flood of refresh requests can never build
 * up a backlog.
 * </p>
 * <p>
 * Two guarantees that callers can rely on:
 * </p>
 * <ul>
 * <li><b>Nothing can latch.</b> The completion callback is always invoked on the EDT for a
 * render that actually starts, even when the render itself throws. The previous
 * implementation only cleared its "busy" flag on the happy path, so a single unexpected
 * exception could disable waveform refreshes for the remainder of the session.</li>
 * <li><b>No wasted work.</b> A request whose {@code keepGoing} guard goes false is dropped
 * before rendering begins, instead of being rendered in full and then discarded by the
 * caller's staleness check.</li>
 * </ul>
 * <p>
 * The {@link AudioLoadCoordinator} worker is deliberately <em>not</em> reused for this. That
 * worker blocks on a monitor between load requests, is interrupted as part of load
 * cancellation, and is idle for the entire duration of a waveform build (the decoding happens
 * on a {@link WaveformBuildThread}). Sharing it would couple two things with very different
 * cancellation semantics in order to save nothing.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-18
 */
public final class WaveformRenderer {

    private static final Logger logger = Logger.getLogger(WaveformRenderer.class.getName());
    private static final String WORKER_THREAD_NAME = "musicplayer-waveform-render";

    private static WaveformRenderer instance;

    /**
     * Turns the peak buckets of an {@link AudioData} into an image. Extracted behind an
     * interface purely so that tests can observe scheduling behaviour without dragging in
     * {@code AppConfig} or the AWT rasterizer.
     */
    @FunctionalInterface
    interface Rasterizer {
        BufferedImage render(AudioData data);
    }

    /**
     * A single render request.
     *
     * @param data The data to rasterize. It may legitimately produce a null image if no peak
     *             buckets have been collected yet, which is normal early in a track's life.
     * @param keepGoing Consulted immediately before rendering. Returning false drops the
     *                  request silently, letting a caller abandon work that a track change
     *                  has already made obsolete.
     * @param onComplete Invoked on the EDT for every render that starts, with the resulting
     *                   image, or with null if rendering failed.
     */
    public record RenderRequest(AudioData data, BooleanSupplier keepGoing, Consumer<BufferedImage> onComplete) {
        public RenderRequest {
            Objects.requireNonNull(data, "A render request needs audio data to render");
            Objects.requireNonNull(onComplete, "A render request needs somewhere to deliver its result");
            keepGoing = keepGoing == null ? () -> true : keepGoing;
        }
    }

    /** Guards {@code pendingRequest} and {@code running}, and doubles as the worker's wait monitor. */
    private final Object lock = new Object();

    /** The most recently submitted request, or null. Submissions overwrite this: latest wins. */
    private final AtomicReference<RenderRequest> pendingRequest = new AtomicReference<>();

    private final Rasterizer rasterizer;
    private final Thread worker;
    private volatile boolean running = true;

    private WaveformRenderer() {
        this(AudioData::generateWaveformImageSnapshot);
    }

    /** For testing only: swaps in a stub rasterizer so scheduling can be observed in isolation. */
    WaveformRenderer(Rasterizer rasterizer) {
        this.rasterizer = rasterizer;
        worker = new Thread(this::processRequests, WORKER_THREAD_NAME);
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized WaveformRenderer getInstance() {
        if (instance == null) {
            instance = new WaveformRenderer();
        }

        return instance;
    }

    /**
     * Submits a render request. If a render is already in flight this becomes the single
     * pending request; submitting again before the worker picks it up replaces it. Calling
     * this repeatedly is cheap and is expected - it is how coalescing happens.
     */
    public void requestRender(RenderRequest request) {
        Objects.requireNonNull(request, "Cannot submit a null render request");

        if (!running) {
            return;
        }

        // Deliberately set outside the lock: the worker re-reads this field while holding the
        // lock, and the notifyAll() below closes the (harmless) window where it might otherwise
        // have gone to sleep without seeing our submission.
        pendingRequest.set(request);
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /**
     * Discards a request that is still waiting behind the in-flight render, so the worker can
     * return to idle rather than performing work that is already known to be obsolete. Any
     * render currently in progress runs to completion; its result is simply ignored by the
     * caller's staleness check.
     */
    public void cancelPending() {
        pendingRequest.set(null);
    }

    /**
     * Stops the worker and releases its resources. Requests submitted afterwards are ignored.
     * Safe to call more than once.
     */
    public void shutdown() {
        synchronized (lock) {
            running = false;
            pendingRequest.set(null);
            lock.notifyAll();
        }
        worker.interrupt();
    }

    private void processRequests() {
        while (running) {
            RenderRequest request = waitForNextRequest();

            // Either we were shut down, or a cancelPending() raced us to the request. Either
            // way there is nothing to do, so loop and let the while condition decide our fate.
            if (request == null) {
                continue;
            }

            try {
                renderAndDeliver(request);
            }
            catch (RuntimeException exc) {
                // A misbehaving guard must not be allowed to take the worker down with it, or
                // every subsequent waveform render in the application would silently stop.
                logger.log(Level.WARNING, "Unexpected error while rendering a waveform", exc);
            }
        }
    }

    private RenderRequest waitForNextRequest() {
        synchronized (lock) {
            while (running && pendingRequest.get() == null) {
                try {
                    lock.wait();
                }
                catch (InterruptedException ignored) {
                    Thread.interrupted();
                }
            }

            if (!running) {
                return null;
            }

            // May still be null if cancelPending() slipped in between the check above and here.
            return pendingRequest.getAndSet(null);
        }
    }

    private void renderAndDeliver(RenderRequest request) {
        // Drop requests that went stale while we were waiting. Rendering them would burn
        // cycles producing an image that the caller is certain to throw away.
        if (!request.keepGoing().getAsBoolean()) {
            return;
        }

        BufferedImage image = renderSafely(request.data());

        // Note that we post rather than invoke: the callback must never run re-entrantly on
        // our worker, regardless of which thread happens to call us. Any failure from the
        // callback itself lands on the EDT and is out of our hands by then.
        SwingUtilities.invokeLater(() -> request.onComplete().accept(image));
    }

    /**
     * Renders, converting any failure into a null image. We log and carry on rather than
     * propagating, so that a caller is never left waiting on a result that will never arrive.
     */
    private BufferedImage renderSafely(AudioData data) {
        try {
            return rasterizer.render(data);
        }
        catch (RuntimeException exc) {
            logger.log(Level.WARNING, "Unable to render waveform image", exc);
            return null;
        }
    }
}