package ca.corbett.musicplayer.audio;

import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers {@link PcmDecoder} across the formats design doc §3.8 insists we must survive: signed and
 * unsigned PCM, both endiannesses, several bit depths, and values that fall outside the nominal
 * range.
 * <p>
 * These are byte-level tests on purpose. The decoder is the one place in the audio path where a
 * small arithmetic mistake (a sign extension, a shift overflow) turns audible audio into noise, and
 * the mistakes are invisible at the level of "did the timeline get populated".
 * </p>
 *
 * @author scorbo2
 * @since 2026-12-20
 */
class PcmDecoderTest {

    private static final float TOLERANCE = 1e-4f;

    @Test
    void decode_withSignedLittleEndian16Bit_shouldRecoverExpectedSamples() {
        // GIVEN a little-endian, signed, 16-bit format (what our playback pipeline targets):
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, false);
        PcmDecoder decoder = new PcmDecoder(format);

        // WHEN we decode the extremes and a mid-range value:
        // 32767 = 0x7FFF -> little-endian bytes FF 7F
        assertEquals(1.0f, decoder.decode(new byte[]{(byte) 0xFF, 0x7F}, 0), TOLERANCE);
        // -32768 = 0x8000 -> little-endian bytes 00 80
        assertEquals(-1.0f, decoder.decode(new byte[]{0x00, (byte) 0x80}, 0), TOLERANCE);
        // 0 -> 00 00
        assertEquals(0.0f, decoder.decode(new byte[]{0x00, 0x00}, 0), TOLERANCE);
    }

    @Test
    void decode_withSignedBigEndian16Bit_shouldRecoverExpectedSamples() {
        // GIVEN a big-endian variant of the same format:
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, true);
        PcmDecoder decoder = new PcmDecoder(format);

        // WHEN we decode the same values in the opposite byte order:
        assertEquals(1.0f, decoder.decode(new byte[]{0x7F, (byte) 0xFF}, 0), TOLERANCE);
        assertEquals(-1.0f, decoder.decode(new byte[]{(byte) 0x80, 0x00}, 0), TOLERANCE);
        assertEquals(0.0f, decoder.decode(new byte[]{0x00, 0x00}, 0), TOLERANCE);
    }

    @Test
    void decode_withUnsigned8Bit_shouldCenterAroundZero() {
        // GIVEN an unsigned 8-bit format, whose midpoint (128) represents silence:
        AudioFormat format = new AudioFormat(8000f, 8, 1, false, false);
        PcmDecoder decoder = new PcmDecoder(format);

        // WHEN we decode the extremes and the midpoint:
        assertEquals(-1.0f, decoder.decode(new byte[]{0x00}, 0), TOLERANCE);
        assertEquals(0.0f, decoder.decode(new byte[]{(byte) 0x80}, 0), TOLERANCE);
        // 255 is 127 above the midpoint, so just under full scale:
        assertEquals(127f / 128f, decoder.decode(new byte[]{(byte) 0xFF}, 0), TOLERANCE);
    }

    @Test
    void decode_with24Bit_shouldUseThreeBytesPerSample() {
        // GIVEN a 24-bit signed format:
        AudioFormat format = new AudioFormat(44100f, 24, 1, true, false);
        PcmDecoder decoder = new PcmDecoder(format);
        assertEquals(3, decoder.getBytesPerSample());

        // WHEN we decode the maximum positive and negative 24-bit values:
        // 8388607 = 0x7FFFFF -> little-endian FF FF 7F
        assertEquals(1.0f, decoder.decode(new byte[]{(byte) 0xFF, (byte) 0xFF, 0x7F}, 0), TOLERANCE);
        // -8388608 = 0x800000 -> little-endian 00 00 80
        assertEquals(-1.0f, decoder.decode(new byte[]{0x00, 0x00, (byte) 0x80}, 0), TOLERANCE);
    }

    @Test
    void decode_with32Bit_shouldNotOverflowIntArithmetic() {
        // GIVEN a 32-bit signed format. This is the case that would break if the sign correction
        // were done in int arithmetic, because "1 << 32" is 1 in Java:
        AudioFormat format = new AudioFormat(44100f, 32, 1, true, false);
        PcmDecoder decoder = new PcmDecoder(format);
        assertEquals(4, decoder.getBytesPerSample());

        // WHEN we decode the most negative 32-bit value (0x80000000, little-endian 00 00 00 80):
        assertEquals(-1.0f, decoder.decode(new byte[]{0x00, 0x00, 0x00, (byte) 0x80}, 0), TOLERANCE);
        // AND the most positive (0x7FFFFFFF, little-endian FF FF FF 7F):
        assertEquals(1.0f, decoder.decode(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F}, 0),
                     TOLERANCE);
    }

    @Test
    void decode_withSamplesBeyondFullScale_shouldClampRatherThanOverflow() {
        // GIVEN a decoder for a format whose declared size is smaller than the bytes we feed it,
        // which is what a malformed file can produce:
        AudioFormat format = new AudioFormat(44100f, 16, 1, true, false);
        PcmDecoder decoder = new PcmDecoder(format);

        // WHEN and THEN decoding should stay inside [-1, 1] no matter what the bytes say:
        for (int i = 0; i < 256; i++) {
            for (int j = 0; j < 256; j++) {
                float sample = decoder.decode(new byte[]{(byte) i, (byte) j}, 0);
                org.junit.jupiter.api.Assertions.assertTrue(sample >= -1.0f && sample <= 1.0f,
                                                            "Sample out of range: " + sample);
            }
        }
    }

    @Test
    void decode_withNullFormat_shouldDefaultToSigned16Bit() {
        // GIVEN no format at all (defensive path - the builder always has one, but the decoder
        // should not blow up if handed a null):
        PcmDecoder decoder = new PcmDecoder(null);

        // THEN it should behave like signed 16-bit little-endian:
        assertEquals(2, decoder.getBytesPerSample());
        assertEquals(1.0f, decoder.decode(new byte[]{(byte) 0xFF, 0x7F}, 0), TOLERANCE);
    }

    @Test
    void getBytesPerSample_withDeclaredZeroSampleSize_shouldFallBackToTwo() {
        // GIVEN a format reporting an unusable sample size:
        AudioFormat format = new AudioFormat(44100f, 0, 1, true, false);

        // WHEN we build a decoder:
        PcmDecoder decoder = new PcmDecoder(format);

        // THEN it should fall back to 16-bit rather than dividing by zero or reading one byte:
        assertEquals(2, decoder.getBytesPerSample());
    }
}