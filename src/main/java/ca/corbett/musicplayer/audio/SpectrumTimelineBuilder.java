package ca.corbett.musicplayer.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Background worker that decodes an audio stream into a {@link SpectrumTimeline}.
 * <p>
 * This is the "decode-pass extension" from design doc §8.2 step 3, in testable-isolation form. It
 * reads the stream in bounded chunks, decodes each frame with {@link PcmDecoder} using the
 * stream's <em>actual</em> {@link AudioFormat} (sample rate, channel count, frame size, endianness,
 * signedness - design doc §3.8 is emphatic that we must not assume a fixed layout), downmixes to
 * mono, and hands the samples to a {@link SpectrumAnalyzer}. Each completed window is appended to
 * the timeline.
 * </p>
 * <p>
 * The threading model deliberately mirrors {@link ca.corbett.musicplayer.ui.WaveformBuildThread}:
 * a daemon thread at {@link Thread#MIN_PRIORITY}, a chunked read loop, and cancellation through a
 * {@code keepGoing}-style supplier checked between chunks.
 * </p>
 * <p>
 * <strong>Note on live wiring:</strong> the live playback path does <em>not</em> use this class.
 * Since Issue #131 the spectrum is built by
 * {@link ca.corbett.musicplayer.ui.WaveformBuildThread} as a second output of the existing waveform
 * decode pass, so that one decode produces both the peaks and the timeline (design doc §3.2).
 * This class remains the standalone, stream-in/timeline-out form of the same pipeline - useful for
 * analyzing a stream that isn't going through the player, and kept under test as the reference for
 * how the inline path behaves.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
public class SpectrumTimelineBuilder extends Thread {

    private static final Logger logger = Logger.getLogger(SpectrumTimelineBuilder.class.getName());

    /**
     * Number of frames decoded per read. Bounded so that a malformed or enormous file cannot turn
     * into an unbounded allocation or worker backlog (design doc §6).
     */
    private static final int CHUNK_FRAMES = 4096;

    /**
     * Upper bound on the size of a single decode buffer, in bytes. Keeps the per-chunk allocation
     * predictable regardless of what the stream's frame size claims to be.
     */
    private static final int MAX_CHUNK_BYTES = 256 * 1024;

    /**
     * Upper bound on the channel count we will analyze. Real-world audio stops at 7.1; anything
     * beyond this is a malformed header, and honoring it would let a bad file inflate every
     * per-frame buffer without bound.
     */
    private static final int MAX_SUPPORTED_CHANNELS = 32;

    private final AudioInputStream audioStream;
    private final SpectrumTimeline timeline;
    private final BooleanSupplier keepGoing;

    /** Set when the timeline hits its window ceiling, so the read loop can stop early. */
    private boolean ceilingReached;

    /**
     * Creates a builder for the given stream and timeline.
     *
     * @param audioStream The decoded PCM stream to analyze. The builder takes ownership and closes
     *                    it when finished, whether it succeeded or failed.
     * @param timeline    The timeline to append windows to. Must not be null, and must have been
     *                    constructed with the same band count and frames-per-window the analyzer
     *                    will use.
     * @param keepGoing   Checked between chunks; when it returns false, the build stops and the
     *                    timeline is <em>not</em> marked complete, because the data is partial.
     *                    A null supplier is treated as "always keep going".
     */
    public SpectrumTimelineBuilder(AudioInputStream audioStream, SpectrumTimeline timeline,
                                   BooleanSupplier keepGoing) {
        super("musicplayer-spectrum-builder");
        this.audioStream = audioStream;
        this.timeline = timeline;
        this.keepGoing = (keepGoing == null) ? () -> true : keepGoing;
        this.ceilingReached = false;
        setDaemon(true);
        setPriority(Thread.MIN_PRIORITY);
    }

    @Override
    public void run() {
        if (audioStream == null || timeline == null) {
            return;
        }

        try {
            // Only mark the timeline complete if the stream was actually consumed to the end (or
            // the storage ceiling was reached, which is equally terminal for a reader). A build
            // that was cancelled partway through leaves partial data behind, and reporting that
            // as complete would let a consumer trust a truncated spectrum.
            if (decodeStream()) {
                timeline.setComplete(true);
            }
        }
        catch (IOException ex) {
            logger.log(Level.FINE, "Spectrum build aborted: {0}", ex.getMessage());
        }
        catch (RuntimeException ex) {
            // A malformed stream can produce anything here. Swallow it rather than letting an
            // uncaught exception kill a MIN_PRIORITY worker thread with only a stack trace to
            // show for it; the timeline is simply left incomplete, which is the honest state.
            logger.log(Level.WARNING, "Spectrum build failed on malformed audio: " + ex, ex);
        }
        finally {
            closeQuietly();
        }
    }

    /**
     * Reads and analyzes the stream.
     *
     * @return {@code true} if the stream ran to its end, or the window ceiling was reached (also
     *         terminal - no further data is coming either way); {@code false} if the build was
     *         cancelled and the stored data is therefore partial.
     * @throws IOException If the underlying stream fails mid-read.
     */
    private boolean decodeStream() throws IOException {
        AudioFormat format = audioStream.getFormat();

        // A stream with no usable sample rate cannot be analyzed meaningfully. Decline up front
        // rather than letting the analyzer reject it deeper in the call stack.
        float sampleRate = format.getSampleRate();
        if (Float.isNaN(sampleRate) || sampleRate <= 0f) {
            logger.log(Level.WARNING, "Stream reports no usable sample rate ({0}); skipping analysis", sampleRate);
            return false;
        }

        int declaredChannels = format.getChannels();
        int channels = Math.min(MAX_SUPPORTED_CHANNELS, Math.max(1, declaredChannels));
        if (declaredChannels > MAX_SUPPORTED_CHANNELS) {
            logger.log(Level.WARNING,
                       "Stream declares {0} channels, which is more than we analyze; truncating to {1}",
                       new Object[]{declaredChannels, MAX_SUPPORTED_CHANNELS});
        }

        PcmDecoder decoder = new PcmDecoder(format);
        int frameSize = resolveFrameSize(format, decoder, channels);

        // The chunk allocation below is sized from frameSize, so a header claiming a frame larger
        // than the entire chunk budget would allocate an unbounded buffer - or overflow the size
        // arithmetic. Decline up front: a stream this malformed cannot be analyzed meaningfully
        // anyway, and an honest refusal beats a baffling NegativeArraySizeException (or an
        // OutOfMemoryError, which is an Error and would slip past the catch in run()).
        if (frameSize > MAX_CHUNK_BYTES) {
            logger.log(Level.WARNING,
                       "Stream declares a frame size ({0} bytes) larger than the chunk budget ({1} bytes); "
                           + "skipping analysis",
                       new Object[]{frameSize, MAX_CHUNK_BYTES});
            return false;
        }

        // The timeline maps playback position to window index using its own sample rate, while the
        // analyzer groups frequencies using the stream's. If those disagree, every position lookup
        // is quietly wrong, so say so loudly rather than rendering plausible-looking garbage.
        if (Math.abs(sampleRate - timeline.getSampleRate()) > 0.5f) {
            logger.log(Level.WARNING,
                       "Stream sample rate ({0}) does not match timeline sample rate ({1}); "
                           + "position-to-window mapping will be inaccurate",
                       new Object[]{sampleRate, timeline.getSampleRate()});
        }

        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(sampleRate,
                                                         channels,
                                                         SpectrumAnalyzer.DEFAULT_FFT_SIZE,
                                                         timeline.getBandCount(),
                                                         timeline.getFramesPerWindow());

        // Size the chunks from a byte budget rather than a raw frame count, so a bogus frame size
        // cannot inflate the allocations. frameSize is guaranteed to cover every channel (see
        // resolveFrameSize) and guaranteed to fit the budget (checked above), so bounding the byte
        // buffer bounds the sample buffer too.
        int chunkFrames = Math.max(1, Math.min(CHUNK_FRAMES, MAX_CHUNK_BYTES / frameSize));
        byte[] byteChunk = new byte[chunkFrames * frameSize];
        float[] sampleChunk = new float[chunkFrames * channels];
        SpectrumAnalyzer.WindowListener listener = this::appendWindow;

        int bytesRead;
        while (true) {
            if (!isStillRelevant()) {
                return false;
            }
            if (ceilingReached) {
                return true;
            }

            bytesRead = audioStream.read(byteChunk);
            if (bytesRead <= 0) {
                return true;
            }

            int framesDecoded = decodeChunk(byteChunk, bytesRead, frameSize, channels, decoder, sampleChunk);
            analyzer.process(sampleChunk, 0, framesDecoded * channels, listener);
        }
    }

    /**
     * Returns the number of bytes per frame, guaranteed to be large enough to hold every channel.
     * <p>
     * A malformed header can report a frame size smaller than its own channel count implies. Using
     * that value would have the decoder read past the end of a frame, so we take the larger of the
     * two. This also keeps the chunk allocation bound meaningful.
     * </p>
     */
    private static int resolveFrameSize(AudioFormat format, PcmDecoder decoder, int channels) {
        int minimumFrameSize = decoder.getBytesPerSample() * channels;
        int declaredFrameSize = format.getFrameSize();
        return Math.max(minimumFrameSize, Math.max(1, declaredFrameSize));
    }

    /**
     * Decodes as many whole frames as the bytes read allow, writing interleaved normalized samples.
     *
     * @return The number of complete frames decoded. Any trailing partial frame is discarded: a
     *         half-frame cannot be decoded, and inventing samples for it would corrupt the tail
     *         of the analysis.
     */
    private static int decodeChunk(byte[] byteChunk, int bytesRead, int frameSize, int channels,
                                   PcmDecoder decoder, float[] sampleChunk) {
        int frames = bytesRead / frameSize;
        int bytesPerSample = decoder.getBytesPerSample();

        for (int frame = 0; frame < frames; frame++) {
            int frameOffset = frame * frameSize;
            int sampleOffset = frame * channels;
            for (int channel = 0; channel < channels; channel++) {
                sampleChunk[sampleOffset + channel] = decoder.decode(byteChunk, frameOffset + channel * bytesPerSample);
            }
        }
        return frames;
    }

    /**
     * Appends one analyzed window to the timeline, noting when the storage ceiling is hit so the
     * read loop can stop instead of decoding audio nobody will ever read.
     */
    private void appendWindow(float[] bands, float level) {
        if (!timeline.addWindow(bands, level)) {
            ceilingReached = true;
        }
    }

    private boolean isStillRelevant() {
        return keepGoing.getAsBoolean() && !isInterrupted();
    }

    private void closeQuietly() {
        try {
            audioStream.close();
        }
        catch (IOException ex) {
            logger.log(Level.FINEST, "Unable to close audio stream: {0}", ex.getMessage());
        }
    }
}