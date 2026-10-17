package com.picapico.audioshare;

import com.picapico.audioshare.audio.AudioOutputEngine;
import com.picapico.audioshare.audio.PcmStream;
import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import static org.junit.Assert.*;

public class PcmStreamTest {
    private static byte[] le(int value) {
        return new byte[]{(byte)value, (byte)(value >> 8), (byte)(value >> 16), (byte)(value >> 24)};
    }

    @Test public void fragmentedHeaderAndLittleEndianLength() throws Exception {
        InputStream fragmented = new ByteArrayInputStream(le(192000)) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(1, len));
            }
        };
        assertEquals(192000, PcmStream.readInt(fragmented));
        assertEquals(0, PcmStream.readFrameLength(new ByteArrayInputStream(le(0)), 4));
        assertEquals(4096, PcmStream.readFrameLength(new ByteArrayInputStream(le(4096)), 4));
    }

    @Test public void truncatedHeadersAreRejected() throws Exception {
        for (int length = 0; length < 4; length++) {
            try {
                PcmStream.readInt(new ByteArrayInputStream(new byte[length]));
                fail("accepted truncated integer");
            } catch (EOFException expected) { }
        }
    }

    @Test public void invalidPacketsCannotAllocateOrMisalignPcm() throws Exception {
        for (int length : new int[]{-1, Integer.MIN_VALUE, PcmStream.MAX_PACKET_BYTES + 4, 3, 6}) {
            try {
                PcmStream.readFrameLength(new ByteArrayInputStream(le(length)), 4);
                fail("accepted invalid length " + length);
            } catch (IOException expected) { }
        }
        assertEquals(PcmStream.MAX_PACKET_BYTES,
                PcmStream.readFrameLength(new ByteArrayInputStream(le(PcmStream.MAX_PACKET_BYTES)), 4));
    }

    @Test public void monoMasksPreserveWireChannelCount() throws Exception {
        for (int mask : new int[]{4, 8, 16}) assertEquals(4, PcmStream.normalizeChannelMask(mask));
        for (int mask : new int[]{12, 44, 204, 252, 6396}) {
            assertEquals(mask, PcmStream.normalizeChannelMask(mask));
            PcmStream.validateFormat(48000, mask);
        }
        for (int[] format : new int[][]{{0, 12}, {Integer.MAX_VALUE, 12}, {48000, 0}, {48000, -1}, {48000, 1}}) {
            try {
                PcmStream.validateFormat(format[0], format[1]);
                fail("accepted invalid format");
            } catch (IOException expected) { }
        }
    }

    private static class FakeEngine implements AudioOutputEngine {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        int result = 2;
        public boolean prepare(int rate, int count, int mask, int format, int size) { return true; }
        public void start() { }
        public int write(byte[] data, int offset, int size) {
            if (result <= 0) return result;
            int count = Math.min(result, size);
            received.write(data, offset, count);
            return count;
        }
        public void stop() { }
        public void release() { }
        public int getAudioSessionId() { return 1; }
    }

    @Test public void partialAudioWritesPreserveEveryByteInOrder() throws Exception {
        FakeEngine engine = new FakeEngine();
        byte[] pcm = {1, 2, 3, 4, 5, 6, 7, 8};
        PcmStream.writeFully(engine, pcm, pcm.length);
        assertArrayEquals(pcm, engine.received.toByteArray());
    }

    @Test public void failedAndStalledWritesEndSession() throws Exception {
        for (int result : new int[]{0, -1, -6}) {
            FakeEngine engine = new FakeEngine();
            engine.result = result;
            try {
                PcmStream.writeFully(engine, new byte[4], 4);
                fail("accepted failed write");
            } catch (IOException expected) { }
        }
    }

    @Test public void peakDistinguishesSilenceAndSignedPcm() {
        assertEquals(0, PcmStream.peak16(new byte[8], 8));
        assertEquals(32768, PcmStream.peak16(new byte[]{0, (byte)0x80, (byte)0xff, 0x7f}, 4));
    }
}
