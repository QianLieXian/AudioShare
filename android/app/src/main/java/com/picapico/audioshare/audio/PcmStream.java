package com.picapico.audioshare.audio;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Little-endian PCM16 wire protocol shared by USB and TCP connections. */
public final class PcmStream {
    public static final int MAX_PACKET_BYTES = 2 * 1024 * 1024;
    private static final int SUPPORTED_CHANNELS = 0x18fc;

    private PcmStream() { }

    public static int readInt(InputStream input) throws IOException {
        return Integer.reverseBytes(new DataInputStream(input).readInt());
    }

    public static int normalizeChannelMask(int mask) {
        // The PC already selected/mixed these mono samples. Some Android HALs
        // reject a lone FRONT_RIGHT or FRONT_CENTER; Android's mono mask is 4.
        return mask == 0x4 || mask == 0x8 || mask == 0x10 ? 0x4 : mask;
    }

    public static void validateFormat(int sampleRate, int mask) throws IOException {
        if (sampleRate < 4000 || sampleRate > 192000 || mask == 0
                || (mask & ~SUPPORTED_CHANNELS) != 0) {
            throw new IOException("Invalid PCM format: rate=" + sampleRate + " mask=" + mask);
        }
    }

    public static int readFrameLength(InputStream input, int frameSize) throws IOException {
        int length = readInt(input);
        if (frameSize <= 0 || length < 0 || length > MAX_PACKET_BYTES || length % frameSize != 0) {
            throw new IOException("Invalid PCM packet length: " + length + " frameSize=" + frameSize);
        }
        return length;
    }

    public static void writeFully(AudioOutputEngine engine, byte[] buffer, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int written = engine.write(buffer, offset, length - offset);
            if (written <= 0 || written > length - offset) {
                throw new IOException("Audio write failed: code=" + written + " offset=" + offset);
            }
            offset += written;
        }
    }

    public static int peak16(byte[] buffer, int length) {
        int peak = 0;
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((buffer[i] & 0xff) | (buffer[i + 1] << 8));
            peak = Math.max(peak, Math.abs(sample));
        }
        return peak;
    }
}
