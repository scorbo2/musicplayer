package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.AudioData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.swing.SwingUtilities;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the scheduling behaviour of {@link WaveformRenderer}: coalescing, staleness,
 * failure recovery and shutdown. The rasterizer is stubbed out throughout, so none of these
 * tests touch AppConfig, real audio decoding, or the AWT rasterizer.
 *
 * @author scorbo2
 * @since 2026-12-18
 */
class WaveformRendererTest {

    private static final long TIMEOUT_MILLIS = 5000;

    /** Sentinel, so we can tell "callback never ran" apart from "callback ran with null". */
    private static final BufferedImage UNSET = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);

    private AudioData audioData;
    private WaveformRenderer renderer;

    @BeforeEach
    void setUp() throws IOException {
        audioData = new AudioData(createShortWavFile());
    }

    @AfterEach
    void tearDown() {
        if (renderer != null) {
            renderer.shutdown();
        }
    }

    // -----------------------------------------------------------------------
    // Request validation
    // -----------------------------------------------------------------------

    @Test
    void constructor_withNullAudioData_shouldThrowNullPointerException() {
        // GIVEN a render request with no audio data:
        // WHEN and THEN we should be rejected up front, rather than failing on the worker:
        assertThrows(NullPointerException.class,
                     () -> new WaveformRenderer.RenderRequest(null, null, image -> { }));
    }

    @Test
    void constructor_withNullCallback_shouldThrowNullPointerException() {
        // GIVEN a render request with nowhere to deliver its result:
        // WHEN and THEN we should be rejected up front:
        assertThrows(NullPointerException.class,
                     () -> new WaveformRenderer.RenderRequest(audioData, null, null));
    }

    // -----------------------------------------------------------------------
    // Happy path
    // -----------------------------------------------------------------------

    @Test
    void requestRender_withValidData_shouldDeliverImageOnEdt() throws InterruptedException {
        // GIVEN a renderer that can happily produce an image:
        BufferedImage expected = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        renderer = new WaveformRenderer(data -> expected);

        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<BufferedImage> result = new AtomicReference<>(UNSET);
        AtomicBoolean ranOnEdt = new AtomicBoolean(false);

        // WHEN we submit a single render request:
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> {
            result.set(image);
            ranOnEdt.set(SwingUtilities.isEventDispatchThread());
            delivered.countDown();
        }));

        // THEN the callback should run on the EDT, carrying our image:
        assertTrue(delivered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "The callback was never invoked");
        assertSame(expected, result.get());
        assertTrue(ranOnEdt.get(), "The completion callback should run on the Event Dispatch Thread");
    }

    @Test
    void requestRender_withNullKeepGoing_shouldTreatRequestAsAlwaysRelevant() throws InterruptedException {
        // GIVEN a renderer with a request that supplies no keepGoing guard:
        BufferedImage expected = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        renderer = new WaveformRenderer(data -> expected);

        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<BufferedImage> result = new AtomicReference<>(UNSET);

        // WHEN we submit it:
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> {
            result.set(image);
            delivered.countDown();
        }));

        // THEN it should render rather than being silently dropped:
        assertTrue(delivered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "The callback was never invoked");
        assertSame(expected, result.get());
    }

    // -----------------------------------------------------------------------
    // Coalescing: latest request wins
    // -----------------------------------------------------------------------

    @Test
    void requestRender_withRapidRequests_shouldRenderOnlyTheMostRecentPendingRequest() throws IOException,
            InterruptedException {
        // GIVEN a renderer that blocks mid-render, so that work can queue up behind it:
        CountDownLatch firstRenderEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstRender = new CountDownLatch(1);
        CountDownLatch secondRenderCompleted = new CountDownLatch(1);

        AtomicInteger renderCalls = new AtomicInteger();
        List<AudioData> renderedData = Collections.synchronizedList(new ArrayList<>());

        renderer = new WaveformRenderer(data -> {
            renderedData.add(data);
            if (renderCalls.incrementAndGet() == 1) {
                firstRenderEntered.countDown();
                awaitQuietly(releaseFirstRender);
            }
            else {
                secondRenderCompleted.countDown();
            }
            return new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        });

        AudioData superseded = new AudioData(createShortWavFile());
        AudioData latest = new AudioData(createShortWavFile());

        // WHEN the worker is busy with the first request:
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> { }));
        assertTrue(firstRenderEntered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                   "The worker never reached the rasterizer");

        // AND we submit two further requests before it finishes:
        renderer.requestRender(new WaveformRenderer.RenderRequest(superseded, null, image -> { }));
        renderer.requestRender(new WaveformRenderer.RenderRequest(latest, null, image -> { }));

        // THEN releasing the worker should only cause the latest request to be rendered:
        releaseFirstRender.countDown();
        assertTrue(secondRenderCompleted.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                   "The coalesced request was never rendered");

        assertEquals(2, renderCalls.get(), "Expected one in-flight render plus one coalesced render");
        assertSame(latest, renderedData.get(1), "The pending request should have been replaced by the latest one");
        assertFalse(renderedData.contains(superseded), "The superseded request should never have been rendered");
    }

    @Test
    void cancelPending_withQueuedRequest_shouldDiscardItWithoutRendering() throws InterruptedException {
        // GIVEN a renderer that blocks mid-render, with a second request queued behind it:
        CountDownLatch firstRenderEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstRender = new CountDownLatch(1);

        AtomicInteger renderCalls = new AtomicInteger();
        renderer = new WaveformRenderer(data -> {
            if (renderCalls.incrementAndGet() == 1) {
                firstRenderEntered.countDown();
                awaitQuietly(releaseFirstRender);
            }
            return new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        });

        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> { }));
        assertTrue(firstRenderEntered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                   "The worker never reached the rasterizer");
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> { }));

        // WHEN we cancel the queued request and let the in-flight render finish:
        renderer.cancelPending();
        releaseFirstRender.countDown();
        settleWorker();

        // THEN only the in-flight render should have happened:
        assertEquals(1, renderCalls.get(), "A cancelled request should not be rendered");
    }

    // -----------------------------------------------------------------------
    // Staleness
    // -----------------------------------------------------------------------

    @Test
    void requestRender_withStaleRequest_shouldSkipRenderingEntirely() throws InterruptedException {
        // GIVEN a renderer whose request reports itself as no longer relevant:
        AtomicInteger renderCalls = new AtomicInteger();
        renderer = new WaveformRenderer(data -> {
            renderCalls.incrementAndGet();
            return new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        });

        CountDownLatch delivered = new CountDownLatch(1);

        // WHEN we submit it:
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, () -> false,
                                                                  image -> delivered.countDown()));

        // THEN we give the worker a chance to (incorrectly) process it:
        settleWorker();

        // AND it should not have been rendered, nor reported back:
        assertEquals(0, renderCalls.get(), "A stale request should not be rendered");
        assertEquals(1, delivered.getCount(), "A stale request should not invoke the completion callback");
    }

    // -----------------------------------------------------------------------
    // Failure handling (regression coverage for the pre-#108 latch bug)
    // -----------------------------------------------------------------------

    @Test
    void requestRender_whenRasterizerThrows_shouldDeliverNullAndKeepWorkerAlive() throws InterruptedException {
        // GIVEN a renderer whose first render blows up but whose second one succeeds:
        AtomicInteger renderCalls = new AtomicInteger();
        BufferedImage recovered = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        renderer = new WaveformRenderer(data -> {
            if (renderCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("Simulated rasterizer failure");
            }
            return recovered;
        });

        // WHEN the first render fails:
        CountDownLatch failureDelivered = new CountDownLatch(1);
        AtomicReference<BufferedImage> failureResult = new AtomicReference<>(UNSET);
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> {
            failureResult.set(image);
            failureDelivered.countDown();
        }));

        // THEN the caller should still be told about it, with a null image:
        assertTrue(failureDelivered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                   "A failed render must still notify the caller");
        assertNull(failureResult.get(), "A failed render should deliver a null image");

        // AND the worker should survive it, ready for the next request. This is the actual
        // regression being guarded: the old implementation only cleared its "busy" flag on
        // the happy path, so one exception here silently disabled every subsequent waveform
        // refresh for the remainder of the session.
        CountDownLatch recoveryDelivered = new CountDownLatch(1);
        AtomicReference<BufferedImage> recoveryResult = new AtomicReference<>(UNSET);
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> {
            recoveryResult.set(image);
            recoveryDelivered.countDown();
        }));

        assertTrue(recoveryDelivered.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                   "The worker should still be processing requests after a failure");
        assertSame(recovered, recoveryResult.get());
    }

    // -----------------------------------------------------------------------
    // Shutdown
    // -----------------------------------------------------------------------

    @Test
    void requestRender_afterShutdown_shouldBeIgnored() throws InterruptedException {
        // GIVEN a renderer that has been shut down:
        AtomicInteger renderCalls = new AtomicInteger();
        renderer = new WaveformRenderer(data -> {
            renderCalls.incrementAndGet();
            return new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        });
        renderer.shutdown();

        CountDownLatch delivered = new CountDownLatch(1);

        // WHEN we submit a request afterwards:
        renderer.requestRender(new WaveformRenderer.RenderRequest(audioData, null, image -> delivered.countDown()));

        // THEN it should be dropped rather than rendered:
        settleWorker();
        assertEquals(0, renderCalls.get(), "A shut down renderer should not render anything");
        assertEquals(1, delivered.getCount(), "A shut down renderer should not invoke the callback");
    }

    @Test
    void shutdown_calledTwice_shouldBeHarmless() {
        // GIVEN a renderer that has already been shut down:
        renderer = new WaveformRenderer(data -> new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB));
        renderer.shutdown();

        // WHEN and THEN shutting it down again should not throw:
        renderer.shutdown();
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Gives the worker a fair chance to pick up and finish outstanding work. Only needed for
     * assertions that something did <em>not</em> happen, where there is no completion signal
     * to wait on.
     */
    private static void settleWorker() throws InterruptedException {
        Thread.sleep(250);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        }
        catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Builds a short, silent, well-formed WAV file. {@link AudioData} only needs a readable
     * file to construct, and the rasterizer is stubbed in these tests, so the contents do not
     * matter beyond being valid enough to avoid a wall of logged warnings.
     */
    private static File createShortWavFile() throws IOException {
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, false);
        byte[] silence = new byte[44100 * 2]; // one second of 16-bit mono silence
        AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(silence), format, silence.length / 2);

        File file = File.createTempFile("musicplayer-waveform-test", ".wav");
        file.deleteOnExit();
        try {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, file);
        }
        finally {
            stream.close();
        }

        return file;
    }
}