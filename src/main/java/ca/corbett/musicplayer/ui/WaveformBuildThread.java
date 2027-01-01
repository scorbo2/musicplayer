package ca.corbett.musicplayer.ui;

import ca.corbett.musicplayer.audio.AudioUtil;
import ca.corbett.musicplayer.audio.SpectrumAnalyzer;
import ca.corbett.musicplayer.audio.SpectrumTimeline;
import ca.corbett.musicplayer.audio.WaveformPeaks;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Background worker that decodes source audio into compact waveform peaks and - as of Issue #131 -
 * a {@link SpectrumTimeline} as well, from the <em>same</em> decode pass. One pass, two outputs
 * (design doc §3.2): the PCM is already being decoded here for the waveform peaks, so the spectrum
 * analysis taps the same chunks instead of opening (and decoding) the file a second time.
 */
public class WaveformBuildThread extends Thread {

    private static final Logger logger = Logger.getLogger(WaveformBuildThread.class.getName());

    /**
     * Number of source frames the read buffer can hold. Bounds the per-chunk allocation, and with
     * it the size of the interleaved spectrum buffer fed to the analyzer.
     */
    private static final int CHUNK_FRAMES = 2048;

    /**
     * Upper bound on the channel count we will analyze, matching
     * {@link SpectrumTimelineBuilder}'s bound. Real-world audio stops at 7.1; anything beyond this
     * is a malformed header, and honoring it would inflate every per-frame buffer without bound.
     * Peaks are still collected for such a file - only the spectrum analysis is skipped.
     */
    private static final int MAX_ANALYZED_CHANNELS = 32;

    private final File sourceFile;
    private final WaveformPeaks peaks;

    /** Issue #131: optional spectrum output. Null means "peaks only". */
    private final SpectrumTimeline spectrumTimeline;
    private final BooleanSupplier keepGoing;
    private final Runnable onUpdate;

    /**
     * Issue #131: set when the timeline hits its storage ceiling, so the read loop can stop
     * feeding the analyzer instead of computing FFTs nobody will ever read. Only ever touched by
     * this thread's {@link #run()}.
     */
    private boolean spectrumCeilingReached;

    public WaveformBuildThread(File sourceFile,
                               WaveformPeaks peaks,
                               SpectrumTimeline spectrumTimeline,
                               BooleanSupplier keepGoing,
                               Runnable onUpdate) {
        super("musicplayer-waveform-builder");
        this.sourceFile = sourceFile;
        this.peaks = peaks;
        this.spectrumTimeline = spectrumTimeline;
        this.keepGoing = keepGoing == null ? () -> true : keepGoing;
        this.onUpdate = onUpdate == null ? () -> { } : onUpdate;
        setDaemon(true);
        setPriority(Thread.MIN_PRIORITY);
    }

    private static int decodeSample(byte[] buffer, int offset, int bytesPerSample, boolean bigEndian, boolean signedPcm) {
        int sample = 0;
        if (bigEndian) {
            for (int i = 0; i < bytesPerSample; i++) {
                sample = (sample << 8) | (buffer[offset + i] & 0xff);
            }
        }
        else {
            for (int i = bytesPerSample - 1; i >= 0; i--) {
                sample = (sample << 8) | (buffer[offset + i] & 0xff);
            }
        }

        int bits = bytesPerSample * 8;
        if (signedPcm) {
            int signBit = 1 << (bits - 1);
            if ((sample & signBit) != 0) {
                sample -= 1 << bits;
            }
        }
        else {
            sample -= 1 << (bits - 1);
        }
        return sample;
    }

    private static short toPeakMagnitude(int sample, int sampleSizeInBits) {
        long abs = Math.abs((long) sample);
        if (sampleSizeInBits > 16) {
            abs >>= (sampleSizeInBits - 16);
        }
        else if (sampleSizeInBits > 0 && sampleSizeInBits < 16) {
            abs <<= (16 - sampleSizeInBits);
        }
        return (short) Math.min(Short.MAX_VALUE, abs);
    }

    @Override
    public void run() {
        if (sourceFile == null || peaks == null) {
            return;
        }

        try (AudioInputStream stream = AudioUtil.openPlaybackStream(sourceFile)) {
            AudioFormat format = stream.getFormat();
            int channels = Math.max(1, format.getChannels());
            int sampleSizeInBits = format.getSampleSizeInBits() > 0 ? format.getSampleSizeInBits() : 16;
            int bytesPerSample = Math.max(1, (sampleSizeInBits + 7) / 8);
            int frameSize = Math.max(bytesPerSample * channels, format.getFrameSize());
            boolean bigEndian = format.isBigEndian();
            boolean signedPcm = AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding());
            int framesPerBucket = Math.max(1, peaks.getFramesPerBucket());
            byte[] buffer = new byte[frameSize * CHUNK_FRAMES];
            short[] maxAbs = new short[channels];
            int frameCount = 0;
            int updateCounter = 0;

            // Issue #131: set up the spectrum side of this decode pass, if one was requested.
            // The analyzer consumes interleaved normalized samples and downmixes internally, so
            // we only need one float buffer per chunk. A malformed header claiming an absurd
            // channel count would inflate that buffer (and every FFT) without bound, so such a
            // stream gets peaks only - the spectrum is best-effort, the waveform is not:
            SpectrumAnalyzer spectrumAnalyzer = null;
            float[] spectrumChunk = null;
            float fullScale = 1.0f;
            SpectrumAnalyzer.WindowListener windowListener = null;
            if (spectrumTimeline != null) {
                float streamSampleRate = format.getSampleRate();
                if (channels > MAX_ANALYZED_CHANNELS) {
                    logger.warning("Stream declares " + channels + " channels, which is more than we analyze;"
                        + " collecting waveform peaks only, no spectrum timeline");
                }
                else if (Float.isNaN(streamSampleRate) || streamSampleRate <= 0f) {
                    // Same guard the standalone SpectrumTimelineBuilder applies: a stream with no
                    // usable sample rate cannot be mapped to playback positions meaningfully.
                    logger.warning("Stream reports no usable sample rate (" + streamSampleRate
                        + "); collecting waveform peaks only, no spectrum timeline");
                }
                else {
                    spectrumAnalyzer = new SpectrumAnalyzer(streamSampleRate,
                                                            channels,
                                                            SpectrumAnalyzer.DEFAULT_FFT_SIZE,
                                                            spectrumTimeline.getBandCount(),
                                                            spectrumTimeline.getFramesPerWindow());
                    spectrumChunk = new float[CHUNK_FRAMES * channels];
                    // Same normalization convention as the dedicated PcmDecoder: divide by the
                    // magnitude of the most negative representable value, i.e. 2^(bits-1):
                    fullScale = (float) Math.pow(2, sampleSizeInBits - 1);
                    windowListener = (bands, level) -> {
                        if (!spectrumTimeline.addWindow(bands, level)) {
                            spectrumCeilingReached = true;
                        }
                    };
                }
            }

            int bytesRead;
            while ((bytesRead = stream.read(buffer)) > 0) {
                if (!keepGoing.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    return;
                }

                int frames = bytesRead / frameSize;
                int idx = 0;
                for (int f = 0; f < frames; f++) {
                    int frameStart = idx;
                    for (int ch = 0; ch < channels; ch++) {
                        int sample = decodeSample(buffer, idx, bytesPerSample, bigEndian, signedPcm);
                        idx += bytesPerSample;
                        short abs = toPeakMagnitude(sample, sampleSizeInBits);
                        if (abs > maxAbs[ch]) {
                            maxAbs[ch] = abs;
                        }

                        // Issue #131: tap the same decoded sample for the spectrum side. Writing
                        // it straight into the interleaved buffer means the analyzer's channel
                        // walk lines up with what we wrote, no second decode anywhere:
                        if (spectrumAnalyzer != null) {
                            float normalized = Math.max(-1.0f, Math.min(1.0f, sample / fullScale));
                            spectrumChunk[f * channels + ch] = normalized;
                        }
                    }
                    idx = frameStart + frameSize;

                    frameCount++;
                    if (frameCount >= framesPerBucket) {
                        peaks.addBucket(maxAbs);
                        maxAbs = new short[channels];
                        frameCount = 0;
                        updateCounter++;
                        if (updateCounter >= 24) {
                            updateCounter = 0;
                            onUpdate.run();
                        }
                    }
                }

                // Issue #131: hand the completed chunk to the analyzer. Skipped once the timeline
                // has hit its storage ceiling - the remaining audio is decoded for peaks only,
                // because no more spectrum windows can be stored:
                if (spectrumAnalyzer != null && !spectrumCeilingReached) {
                    spectrumAnalyzer.process(spectrumChunk, 0, frames * channels, windowListener);
                }
            }

            if (frameCount > 0) {
                peaks.addBucket(maxAbs);
            }
            peaks.setComplete(true);
            if (spectrumTimeline != null) {
                // Only reached if the stream was consumed to the end (cancellation returns above),
                // which is exactly when the spectrum data may be called complete. A timeline that
                // hit its ceiling is reported complete by the timeline itself (see setComplete):
                spectrumTimeline.setComplete(true);
            }
            onUpdate.run();
        }
        catch (IOException ex) {
            logger.log(Level.FINE, "Waveform build aborted for {0}: {1}", new Object[]{sourceFile.getName(), ex.getMessage()});
        }
    }
}

