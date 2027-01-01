package ca.corbett.musicplayer.audio;

import ca.corbett.extras.audio.WaveformConfig;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.ui.AppTheme;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A wrapper class to encapsulate a single audio clip.
 * The current pipeline keeps this object lightweight:
 * source file identity + parsed metadata + compact waveform peaks.
 * Playback streams directly from the source file and waveform data is
 * generated asynchronously by {@link ca.corbett.musicplayer.ui.WaveformBuildThread}.
 *
 * @author scorbo2
 * @since 2025-03-23
 */
public class AudioData {

    private static final Logger logger = Logger.getLogger(AudioData.class.getName());
    private static final int DEFAULT_WAVEFORM_CHANNELS = 2;
    private static final float DEFAULT_WAVEFORM_SAMPLE_RATE = 44100f;
    private static final int DEFAULT_WAVEFORM_FRAMES_PER_BUCKET = 512;

    /**
     * Issue #131: hop size for spectrum windows. Matches the two-argument
     * {@link SpectrumAnalyzer}'s default (FFT size / 2), so a timeline built here agrees with an
     * analyzer configured from the same defaults.
     */
    private static final int DEFAULT_SPECTRUM_FRAMES_PER_WINDOW = SpectrumAnalyzer.DEFAULT_FFT_SIZE / 2;

    private final File sourceFile;
    private BufferedImage waveformImage;
    private AudioMetadata metadata;
    private final int durationSeconds;
    private final WaveformPeaks waveformPeaks;

    /**
     * Issue #131: the time-indexed spectrum analysis for this track, built by the same decode
     * pass that fills {@link #waveformPeaks} (one decode, two outputs - design doc §3.2). Created
     * empty here and populated incrementally by
     * {@link ca.corbett.musicplayer.ui.WaveformBuildThread}.
     */
    private final SpectrumTimeline spectrumTimeline;

    /**
     * Lightweight constructor used by the new streaming pipeline.
     */
    public AudioData(File sourceFile) {
        this.sourceFile = sourceFile;
        this.metadata = AudioMetadata.fromFile(sourceFile);
        this.durationSeconds = Math.max(0, this.metadata.getDurationSeconds());
        this.waveformPeaks = createWaveformPeaks(sourceFile);
        this.spectrumTimeline = createSpectrumTimeline(sourceFile);
    }

    private static WaveformPeaks createWaveformPeaks(File sourceFile) {
        try (AudioInputStream audioInputStream = AudioSystem.getAudioInputStream(sourceFile)) {
            AudioFormat format = audioInputStream.getFormat();
            int channels = format.getChannels() > 0 ? format.getChannels() : DEFAULT_WAVEFORM_CHANNELS;
            float sampleRate = format.getSampleRate() > 0 ? format.getSampleRate() : DEFAULT_WAVEFORM_SAMPLE_RATE;
            return new WaveformPeaks(channels, sampleRate, DEFAULT_WAVEFORM_FRAMES_PER_BUCKET);
        } catch (Exception ex) {
            logger.log(Level.WARNING,
                    "Unable to determine audio format for waveform peak initialization, using defaults for "
                            + sourceFile,
                    ex);
            return new WaveformPeaks(
                    DEFAULT_WAVEFORM_CHANNELS,
                    DEFAULT_WAVEFORM_SAMPLE_RATE,
                    DEFAULT_WAVEFORM_FRAMES_PER_BUCKET);
        }
    }

    /**
     * Issue #131: creates the (empty) spectrum timeline for this track.
     * <p>
     * The sample rate here must agree with what the decode pass sees, because the timeline maps
     * playback positions to window indices using it. That agreement holds by construction: the
     * decode stream comes from {@link AudioUtil#openPlaybackStream}, which preserves the source's
     * sample rate and channel count (it only normalizes encoding/width), so probing the source
     * format here - the same probe the waveform peaks use - is sufficient.
     * </p>
     */
    private static SpectrumTimeline createSpectrumTimeline(File sourceFile) {
        try (AudioInputStream audioInputStream = AudioSystem.getAudioInputStream(sourceFile)) {
            AudioFormat format = audioInputStream.getFormat();
            float sampleRate = format.getSampleRate() > 0 ? format.getSampleRate() : DEFAULT_WAVEFORM_SAMPLE_RATE;
            return new SpectrumTimeline(SpectrumAnalyzer.DEFAULT_BAND_COUNT,
                                        sampleRate,
                                        DEFAULT_SPECTRUM_FRAMES_PER_WINDOW);
        } catch (Exception ex) {
            logger.log(Level.WARNING,
                    "Unable to determine audio format for spectrum timeline initialization, using defaults for "
                            + sourceFile,
                    ex);
            return new SpectrumTimeline(
                    SpectrumAnalyzer.DEFAULT_BAND_COUNT,
                    DEFAULT_WAVEFORM_SAMPLE_RATE,
                    DEFAULT_SPECTRUM_FRAMES_PER_WINDOW);
        }
    }

    public int getDurationSeconds() {
        if (durationSeconds > 0) {
            return durationSeconds;
        }
        if (metadata != null && metadata.getDurationSeconds() > 0) {
            return metadata.getDurationSeconds();
        }
        long est = waveformPeaks.getDurationMillisEstimate();
        return (int) (est / 1000L);
    }

    public File getSourceFile() {
        return sourceFile;
    }

    /**
     * Makes a best attempt to parse metadata out of our source file
     * and return it in the form of a Metadata instance. In the case of
     * an MP3 file, this will be whatever we could parse out of the id3
     * tag (if present). Otherwise, this will be what we could cobble
     * together from the file itself.
     *
     * @return An AudioMetadata instance, which may or may not contain good info.
     */
    public AudioMetadata getMetadata() {
        if (metadata == null) {
            metadata = AudioMetadata.fromFile(sourceFile);
        }
        return metadata;
    }

    /**
     * Gets the waveform image that we generated for this audio clip, or
     * generates one if we haven't done that yet.
     *
     * @return A BufferedImage using the waveform prefs from app config.
     */
    public BufferedImage getWaveformImage() {
        if (waveformImage == null) {
            waveformImage = generateWaveformImageSnapshot();
        }
        return waveformImage;
    }

    public WaveformPeaks getWaveformPeaks() {
        return waveformPeaks;
    }

    /**
     * Issue #131: returns the spectrum timeline for this track. The returned instance is populated
     * incrementally by the decode pass (see {@link #getWaveformPeaks()} for the sibling data), so
     * readers must treat its contents - and its completeness flag - as in-flux until the build
     * finishes.
     */
    public SpectrumTimeline getSpectrumTimeline() {
        return spectrumTimeline;
    }

    /**
     * Generates a fresh waveform image from whichever backing data is currently available.
     * This is synchronized so callers can safely invoke it from a background thread.
     */
    public synchronized BufferedImage generateWaveformImageSnapshot() {
        if (waveformPeaks.getBucketCount() > 0) {
            return generateWaveformImage(waveformPeaks.snapshotByChannel(), waveformPeaks.getFramesPerBucket());
        }
        return null;
    }

    /**
     * Invoked internally to generate the waveform image for our audio data.
     *
     * @return A BufferedImage representing our audio, or null if we have no audio.
     */
    private BufferedImage generateWaveformImage(int[][] audioData, int frameMultiplier) {
        BufferedImage waveform = null;
        if (audioData == null) {
            return waveform;
        }
        WaveformConfig config = getWaveformConfig();

        // Make sure our audio channel indexes make sense:
        int topChannelIndex = Math.max(config.getTopChannelIndex(), 0);
        int btmChannelIndex = Math.max(config.getBottomChannelIndex(), 0);
        topChannelIndex = (topChannelIndex >= audioData.length) ? audioData.length - 1 : topChannelIndex;
        btmChannelIndex = (btmChannelIndex >= audioData.length) ? audioData.length - 1 : btmChannelIndex;

        // Determine the horizontal sampling scale we will use in both passes.
        int xScale = Math.max(1, config.getCompression().getXValue() / Math.max(1, frameMultiplier));
        int width = Math.max(1, audioData[0].length / xScale);
        if (width > config.getWidthLimit().getLimit()) {
            width = config.getWidthLimit().getLimit();
            xScale = Math.max(1, audioData[0].length / config.getWidthLimit().getLimit());
            logger.log(Level.INFO, "AudioUtil: scaling waveform image down to fit X limit of {2} (you can change this in settings).",
                       new Object[]{config.getCompression().getXValue(), xScale, config.getWidthLimit().getLimit()});
        }

        // Go through the data and find our highest y values using the final xScale:
        int averagedSample1 = 0;
        int averagedSample2 = 0;
        int averagedSampleCount = 0;
        int maxY1 = 0;
        int maxY2 = 0;
        for (int i = 0; i < audioData[0].length; i++) {
            int sample1 = Math.abs(audioData[topChannelIndex][i] / config.getCompression().getYValue());
            int sample2 = Math.abs(audioData[btmChannelIndex][i] / config.getCompression().getYValue());

            averagedSample1 += sample1;
            averagedSample2 += sample2;
            averagedSampleCount++;
            if (averagedSampleCount >= xScale) {
                averagedSample1 /= averagedSampleCount;
                averagedSample2 /= averagedSampleCount;

                maxY1 = Math.max(averagedSample1, maxY1);
                maxY2 = Math.max(averagedSample2, maxY2);
                averagedSample1 = 0;
                averagedSample2 = 0;
                averagedSampleCount = 0;
            }
        }

        int height = maxY1 + maxY2;
        height = (height <= 0) ? 100 : height; // height can be zero if there's no audio data.
        int verticalMargin = 0; // (int)((maxY1+maxY2)*0.1); // disabling margin for now
        int centerY = maxY1 + verticalMargin;
        waveform = new BufferedImage(width, height + (verticalMargin * 2), BufferedImage.TYPE_INT_RGB);

        // Flood the blank image with our background colour and get ready to draw on it:
        Graphics2D graphics = waveform.createGraphics();
        graphics.setColor(config.getBgColor());
        graphics.fillRect(0, 0, width, height + (verticalMargin * 2));

        // Now generate the waveform:
        int previousSample1 = 0;
        int previousSample2 = 0;
        int x = 0;
        for (int sample = 0; sample < audioData[0].length && x < width; sample++) {
            averagedSample1 += Math.abs(audioData[topChannelIndex][sample] / config.getCompression().getYValue());
            averagedSample2 += Math.abs(audioData[btmChannelIndex][sample] / config.getCompression().getYValue());
            averagedSampleCount++;

            if (averagedSampleCount >= xScale) {
                averagedSample1 /= averagedSampleCount;
                averagedSample2 /= averagedSampleCount;

                graphics.setColor(config.getFillColor());
                graphics.drawLine(x, centerY, x, centerY - averagedSample1);
                graphics.drawLine(x, centerY, x, centerY + averagedSample2);

                if (config.isOutlineEnabled()) {
                    graphics.setColor(config.getOutlineColor());
                    for (int lineI = 0; lineI < config.getOutlineThickness(); lineI++) {
                        graphics.drawLine(x - 1, centerY - previousSample1 - lineI, x, centerY - averagedSample1 - lineI);
                        graphics.drawLine(x - 1, centerY + previousSample2 + lineI, x, centerY + averagedSample2 + lineI);
                    }
                }

                previousSample1 = averagedSample1;
                previousSample2 = averagedSample2;
                averagedSample1 = 0;
                averagedSample2 = 0;
                averagedSampleCount = 0;
                x++;
            }
        }

        if (config.isBaselineEnabled()) {
            int thickness = Math.max(1, config.getBaselineThickness() / 2);
            graphics.setColor(config.getBaselineColor());
            for (int y = centerY - thickness; y <= centerY + thickness; y++) {
                graphics.drawLine(0, y, width, y);
            }
        }

        graphics.dispose();

        return waveform;
    }

    /**
     * Talks to AppConfig to get the current waveform settings, and returns
     * a WaveformConfig corresponding to those settings. Each time this method
     * is invoked, a new WaveformConfig will be generated based on latest
     * AppConfig settings.
     *
     * @return A WaveformConfig driven by user preferences in AppConfig.
     */
    private WaveformConfig getWaveformConfig() {
        WaveformConfig config = null;

        // User wants to use the config from the current app theme:
        if (AppConfig.getInstance().useWaveformFromAppTheme()) {
            AppTheme.Theme theme = AppConfig.getInstance().getAppTheme();
            config = theme.getWaveformConfig() == null ? new WaveformConfig() : theme.getWaveformConfig();
        }

        // User wants to override the current app theme with custom settings:
        else {
            config = new WaveformConfig();
            config.setCompression(AppConfig.getInstance().getWaveformResolution());
            config.setWidthLimit(AppConfig.getInstance().getWaveformWidthLimit());
            config.setBgColor(AppConfig.getInstance().getWaveformBgColor());
            config.setFillColor(AppConfig.getInstance().getWaveformFillColor());
            config.setOutlineColor(AppConfig.getInstance().getWaveformOutlineColor());
            config.setOutlineThickness(AppConfig.getInstance().getWaveformOutlineWidth());
            config.setBaselineEnabled(false);
        }

        return config;
    }

}
