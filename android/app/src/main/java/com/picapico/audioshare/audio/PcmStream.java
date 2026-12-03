package com.picapico.audioshare.audio;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Little-endian PCM16 wire protocol shared by USB and TCP connections. */
public final class PcmStream {
    public static final int V2_COMMAND = 5;
    public static final int V2_READY = 0xa2;
    public static final int LOSSLESS_COMMAND = 6;
    public static final int LOSSLESS_READY = 0xa3;
    public static final int MULAW_COMMAND = 7;
    public static final int MULAW_READY = 0xa4;

    public enum Mode {
        LEGACY(1, 0), REALTIME(V2_COMMAND, V2_READY),
        LOSSLESS(LOSSLESS_COMMAND, LOSSLESS_READY), MULAW(MULAW_COMMAND, MULAW_READY);

        public final int command;
        public final int ready;
        Mode(int command, int ready) { this.command = command; this.ready = ready; }

        public static Mode forCommand(int command) {
            switch (command) {
                case 1: return LEGACY;
                case V2_COMMAND: return REALTIME;
                case LOSSLESS_COMMAND: return LOSSLESS;
                case MULAW_COMMAND: return MULAW;
                default: return null;
            }
        }
    }
    public static final int MAX_PACKET_BYTES = 2 * 1024 * 1024;
    private static final int SUPPORTED_CHANNELS = 0x18fc;

    private PcmStream() { }

    public static int readInt(InputStream input) throws IOException {
        return Integer.reverseBytes((input instanceof DataInputStream
                ? (DataInputStream) input : new DataInputStream(input)).readInt());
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
        return readFrameLength(input, frameSize, MAX_PACKET_BYTES);
    }

    public static int v2MaximumBytes(int sampleRate, int frameSize) {
        // A sender typically emits 10 ms. At most 20 ms is accepted per packet.
        return ((sampleRate + 49) / 50) * frameSize;
    }

    public static int readFrameLength(InputStream input, int frameSize, int maxPacketBytes) throws IOException {
        int length = readInt(input);
        if (frameSize <= 0 || length < 0 || length > maxPacketBytes || length % frameSize != 0) {
            throw new IOException("Invalid PCM packet length: " + length + " frameSize=" + frameSize);
        }
        return length;
    }

    /** Preserve framing, but retain only the newest bytes of a large legacy PCM packet. */
    public static int readNewest(DataInputStream stream, byte[] buffer, int packetBytes) throws IOException {
        if (buffer.length == 0 || packetBytes < 0) throw new IllegalArgumentException("Invalid PCM buffer");
        int keep = Math.min(packetBytes, buffer.length);
        int discard = packetBytes - keep;
        while (discard > 0) {
            int chunk = Math.min(discard, buffer.length);
            stream.readFully(buffer, 0, chunk);
            discard -= chunk;
        }
        stream.readFully(buffer, 0, keep);
        return keep;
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

    /** Fallback for Android routes that cannot open a multichannel AudioTrack. */
    public static int downmixToStereo(byte[] pcm, int length, int channelMask) {
        int stride = Integer.bitCount(channelMask) * 2;
        if (stride < 6 || length < 0 || length > pcm.length || length % stride != 0) {
            throw new IllegalArgumentException("Invalid multichannel PCM for downmix");
        }
        int write = 0;
        for (int frame = 0; frame < length; frame += stride) {
            int left = 0, right = 0;
            int read = frame;
            for (int bits = channelMask; bits != 0; bits &= bits - 1) {
                int channel = Integer.lowestOneBit(bits);
                int x = (short) ((pcm[read] & 0xff) | (pcm[read + 1] << 8));
                read += 2;
                switch (channel) {
                    case 0x4: left += x * 256; break;
                    case 0x8: right += x * 256; break;
                    case 0x10: left += x * 181; right += x * 181; break;
                    case 0x20: left += x * 64; right += x * 64; break;
                    case 0x40: case 0x800: left += x * 181; break;
                    case 0x80: case 0x1000: right += x * 181; break;
                    default: break;
                }
            }
            int l = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, left / 256));
            int r = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, right / 256));
            pcm[write++] = (byte) l;
            pcm[write++] = (byte) (l >> 8);
            pcm[write++] = (byte) r;
            pcm[write++] = (byte) (r >> 8);
        }
        return write;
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
