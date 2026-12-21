package ca.corbett.musicplayer.audio;

import javax.sound.sampled.AudioFormat;

/**
 * Decodes raw PCM bytes into normalized samples in the range [-1.0, 1.0].
 * <p>
 * This exists so that the spectrum analysis path does not have to care what the underlying
 * decoder handed us. Design doc §3.8 is blunt about why: audio files are untrusted input, and
 * an implementation must handle mono/stereo/more, different sample rates, signed and unsigned
 * PCM, both endiannesses, and partial frames - without assuming a fixed layout.
 * </p>
 * <p>
 * A decoder instance is bound to one {@link AudioFormat} and is not thread-safe. Callers should
 * create one per decode pass (typically inside
 * {@link SpectrumTimelineBuilder#run()}) rather than sharing it across threads.
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
final class PcmDecoder {

    /**
     * Beyond four bytes per sample the shift-based decode below would overflow an int, and no
     * format our playback pipeline can produce (see {@link AudioUtil#openPlaybackStream}) needs
     * more than that.
     */
    private static final int MAX_SUPPORTED_BYTES_PER_SAMPLE = 4;

    private final int bytesPerSample;
    private final boolean bigEndian;
    private final boolean signed;

    /** The magnitude of the most negative representable value, i.e. 2^(bits-1). */
    private final double fullScale;

    /**
     * Creates a decoder for the given format.
     *
     * @param format The format of the stream we are decoding. A null or zero sample size is
     *               treated as 16-bit signed, matching the playback pipeline's target format.
     */
    PcmDecoder(AudioFormat format) {
        int sampleSizeInBits = 16;
        if (format != null && format.getSampleSizeInBits() > 0) {
            sampleSizeInBits = format.getSampleSizeInBits();
        }
        this.bytesPerSample = Math.min(MAX_SUPPORTED_BYTES_PER_SAMPLE,
                                       Math.max(1, (sampleSizeInBits + 7) / 8));
        this.bigEndian = (format != null) && format.isBigEndian();
        this.signed = (format == null) || !AudioFormat.Encoding.PCM_UNSIGNED.equals(format.getEncoding());
        this.fullScale = Math.pow(2, sampleSizeInBits - 1);
    }

    /**
     * Returns the number of bytes one sample occupies in this decoder's format. Callers use this
     * to walk the channels inside a frame.
     */
    int getBytesPerSample() {
        return bytesPerSample;
    }

    /**
     * Decodes the sample that starts at the given byte offset.
     *
     * @param buffer The buffer holding the encoded frame.
     * @param offset The byte offset of the first byte of this sample.
     * @return The sample as a float in [-1.0, 1.0]. Values that decode outside that range (which
     *         a malformed file can produce) are clamped rather than passed through.
     * @throws IndexOutOfBoundsException If the sample does not fit entirely inside the buffer.
     */
    float decode(byte[] buffer, int offset) {
        int rawBytes = 0;
        if (bigEndian) {
            for (int i = 0; i < bytesPerSample; i++) {
                rawBytes = (rawBytes << 8) | (buffer[offset + i] & 0xff);
            }
        }
        else {
            for (int i = bytesPerSample - 1; i >= 0; i--) {
                rawBytes = (rawBytes << 8) | (buffer[offset + i] & 0xff);
            }
        }

        // Widen to a long before doing any sign correction. "1 << 32" is 1 in Java (shift counts
        // are taken mod 32), so doing this in int arithmetic silently corrupts 32-bit samples.
        int bits = bytesPerSample * 8;
        long value = rawBytes & 0xFFFFFFFFL;
        if (signed) {
            if ((value & (1L << (bits - 1))) != 0) {
                value -= (1L << bits);
            }
        }
        else {
            // Unsigned PCM is stored with its midpoint at zero, so shift it down.
            value -= (1L << (bits - 1));
        }

        float normalized = (float) (value / fullScale);
        return Math.max(-1.0f, Math.min(1.0f, normalized));
    }
}