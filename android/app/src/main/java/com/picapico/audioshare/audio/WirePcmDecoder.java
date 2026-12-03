package com.picapico.audioshare.audio;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Decodes bounded PCM v2/v3/v4 packets into caller-owned, interleaved PCM16 storage. */
public final class WirePcmDecoder implements AutoCloseable {
    private final PcmStream.Mode mode;
    private final int frameSize;
    private final int maximum;
    private final byte[] encoded;
    private final Inflater inflater;
    private final byte[] overflow = new byte[1];
    private final byte[] header = new byte[4];

    public WirePcmDecoder(PcmStream.Mode mode, int frameSize, int maximum) {
        if (mode == null || mode == PcmStream.Mode.LEGACY || frameSize < 2
                || frameSize % 2 != 0 || maximum < frameSize || maximum > PcmStream.MAX_PACKET_BYTES
                || maximum % frameSize != 0)
            throw new IllegalArgumentException("Invalid realtime PCM decoder configuration");
        this.mode = mode;
        this.frameSize = frameSize;
        this.maximum = maximum;
        if (mode == PcmStream.Mode.LOSSLESS) {
            inflater = new Inflater(true);
            encoded = new byte[maximum];
        } else {
            inflater = null;
            encoded = mode == PcmStream.Mode.MULAW ? new byte[maximum / 2] : null;
        }
    }

    public int read(DataInputStream input, byte[] pcm) throws IOException {
        if (pcm.length < maximum) throw new IllegalArgumentException("PCM decoder buffer is too small");
        int marker = readInt(input);
        if (marker == 0) return 0;
        switch (mode) {
            case REALTIME:
                validateRaw(marker);
                input.readFully(pcm, 0, marker);
                return marker;
            case LOSSLESS:
                if (marker < 0) {
                    if (marker < -maximum) throw new IOException("Oversized lossless raw packet");
                    int length = -marker;
                    validateRaw(length);
                    input.readFully(pcm, 0, length);
                    return length;
                }
                if (marker <= 4 || marker > maximum) throw new IOException("Invalid Deflate payload length");
                int length = readInt(input);
                validateRaw(length);
                int compressed = marker - 4;
                input.readFully(encoded, 0, compressed);
                inflate(pcm, length, compressed);
                return length;
            case MULAW:
                if (marker < 0 || marker > maximum / 2) throw new IOException("Invalid G.711 sample count");
                int decodedLength = marker * 2;
                validateRaw(decodedLength);
                input.readFully(encoded, 0, marker);
                for (int i = 0; i < marker; i++) {
                    int sample = muLawDecode(encoded[i] & 0xff);
                    pcm[2 * i] = (byte) sample;
                    pcm[2 * i + 1] = (byte) (sample >> 8);
                }
                return decodedLength;
            default: throw new IOException("Invalid realtime PCM mode");
        }
    }

    private int readInt(DataInputStream input) throws IOException {
        // A bulk 4-byte read avoids 4 independent reads on TCP/ADB sockets.
        input.readFully(header);
        return (header[0] & 0xff) | ((header[1] & 0xff) << 8)
                | ((header[2] & 0xff) << 16) | (header[3] << 24);
    }

    private void validateRaw(int length) throws IOException {
        if (length <= 0 || length > maximum || length % frameSize != 0)
            throw new IOException("Invalid decoded PCM length: " + length);
    }

    private void inflate(byte[] output, int expected, int compressed) throws IOException {
        inflater.reset();
        inflater.setInput(encoded, 0, compressed);
        int offset = 0;
        try {
            while (offset < expected && !inflater.finished()) {
                int count = inflater.inflate(output, offset, expected - offset);
                if (count == 0 && !inflater.finished())
                    throw new IOException("Incomplete Deflate PCM packet");
                offset += count;
            }
            if (offset != expected || (!inflater.finished() && inflater.inflate(overflow) != 0)
                    || !inflater.finished() || inflater.getRemaining() != 0)
                throw new IOException("Deflate PCM packet does not match declared length");
        } catch (DataFormatException e) {
            throw new IOException("Malformed Deflate PCM packet", e);
        }
    }

    public static int muLawDecode(int encoded) {
        int value = (~encoded) & 0xff;
        int magnitude = ((((value & 15) << 3) + 0x84) << ((value >> 4) & 7)) - 0x84;
        return (value & 0x80) == 0 ? magnitude : -magnitude;
    }

    @Override public void close() {
        if (inflater != null) inflater.end();
    }
}
