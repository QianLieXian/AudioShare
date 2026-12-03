package com.picapico.audioshare;

import com.picapico.audioshare.audio.AudioOutputEngine;
import com.picapico.audioshare.audio.PcmPacketQueue;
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

    @Test public void v2FramesAreBoundedByTimeAndPcmAlignment() throws Exception {
        assertEquals(5, PcmStream.V2_COMMAND);
        assertEquals(0xa2, PcmStream.V2_READY);
        int maximum = PcmStream.v2MaximumBytes(48000, 4);
        assertEquals(3840, maximum);
        assertEquals(3840, PcmStream.readFrameLength(new ByteArrayInputStream(le(3840)), 4, maximum));
        for (int invalid : new int[]{-4, 3, maximum + 4, PcmStream.MAX_PACKET_BYTES}) {
            try {
                PcmStream.readFrameLength(new ByteArrayInputStream(le(invalid)), 4, maximum);
                fail("accepted over-limit or misaligned realtime packet");
            } catch (IOException expected) { }
        }
        assertEquals(0, PcmStream.readFrameLength(new ByteArrayInputStream(le(0)), 4, maximum));
    }

    @Test public void realtimeQueueDropsOldestAndCopiesFromReusableReadBuffer() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(2, 4, 60_000);
        byte[] input = {1, 0, 0, 0};
        queue.offer(input, 4, System.nanoTime());
        input[0] = 2; queue.offer(input, 4, System.nanoTime());
        input[0] = 3; queue.offer(input, 4, System.nanoTime());
        input[0] = 4;
        byte[] out = new byte[4];
        assertEquals(4, queue.take(out));
        assertEquals(2, out[0]);
        assertEquals(4, queue.take(out));
        assertEquals(3, out[0]);
        assertEquals(1, queue.getDropped());
    }

    @Test public void realtimeQueueAlsoBoundsTotalSampleBytes() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(5, 8, 60_000, 10);
        queue.offer(new byte[]{1, 0, 0, 0, 0, 0}, 6, System.nanoTime());
        queue.offer(new byte[]{2, 0, 0, 0, 0, 0}, 6, System.nanoTime());
        byte[] out = new byte[8];
        assertEquals(6, queue.take(out));
        assertEquals(2, out[0]);
        assertEquals(1, queue.getDropped());
    }

    @Test public void realtimeQueueIgnoresExpiredFramesAndClosesWithError() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(3, 4, 500);
        long now = System.nanoTime();
        queue.offer(new byte[]{7, 0, 0, 0}, 4, now - 1_000_000_000);
        queue.offer(new byte[]{9, 0, 0, 0}, 4, now);
        byte[] out = new byte[4];
        assertEquals(4, queue.take(out));
        assertEquals(9, out[0]);
        assertEquals(1, queue.getDropped());
        IOException failure = new IOException("broken");
        queue.close(failure);
        try {
            queue.take(out);
            fail("expected reader error");
        } catch (IOException visible) {
            assertSame(failure, visible);
        }
    }

    @Test public void surroundFallbackKeepsStereoOrderAndClampsInPlace() {
        final int mask = 0xfc;
        byte[] frames = {8, 0, (byte) 0xf8, (byte) 0xff, 0, 0, 0, 0, 0, 0, 0, 0,
                (byte) 0xff, 0x7f, 0, (byte) 0x80, 0, 0, 0, 0, (byte) 0xff, 0x7f, 0, (byte) 0x80};
        assertEquals(8, PcmStream.downmixToStereo(frames, frames.length, mask));
        assertArrayEquals(new byte[]{8, 0, (byte) 0xf8, (byte) 0xff,
                (byte) 0xff, 0x7f, 0, (byte) 0x80}, java.util.Arrays.copyOf(frames, 8));
    }

    @Test public void peakDistinguishesSilenceAndSignedPcm() {
        assertEquals(0, PcmStream.peak16(new byte[8], 8));
        assertEquals(32768, PcmStream.peak16(new byte[]{0, (byte)0x80, (byte)0xff, 0x7f}, 4));
    }
}
