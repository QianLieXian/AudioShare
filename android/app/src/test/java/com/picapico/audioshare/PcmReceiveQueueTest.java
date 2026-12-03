package com.picapico.audioshare;

import com.picapico.audioshare.audio.PcmPacketQueue;
import com.picapico.audioshare.audio.PcmStream;
import com.picapico.audioshare.audio.WirePcmDecoder;
import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class PcmReceiveQueueTest {
    private static void publish(PcmPacketQueue queue, int value, int length) {
        PcmPacketQueue.Frame frame = queue.acquireForWrite();
        assertNotNull(frame);
        Arrays.fill(frame.bytes(), 0, length, (byte)value);
        queue.publish(frame, length, System.nanoTime());
    }

    @Test public void decoderBufferIsHandedOffAndNotOverwrittenWhilePlaying() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(1, 8, 5000);
        PcmPacketQueue.Frame decoded = queue.acquireForWrite();
        byte[] data = decoded.bytes();
        data[0] = 81;
        queue.publish(decoded, 4, System.nanoTime());
        PcmPacketQueue.Frame rendering = queue.takeFrame();
        assertSame(decoded, rendering);
        assertSame(data, rendering.bytes());
        for (int i = 0; i < 100; i++) publish(queue, i, 4);
        assertEquals(81, rendering.bytes()[0]);
        assertEquals(99, queue.snapshot().droppedByPressure);
        queue.release(rendering);
        PcmPacketQueue.Frame latest = queue.takeFrame();
        assertEquals(99, latest.bytes()[0]);
        queue.release(latest);
        try { queue.release(latest); fail("double release must not grow the pool"); }
        catch (IllegalArgumentException expected) { }
    }

    @Test public void catchUpTriggersOnlyOnOverflowAndPreservesRecentPcm() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(5, 20, 5000, 55, 35);
        for (int i = 1; i <= 5; i++) publish(queue, i, 10);
        assertEquals(0, queue.snapshot().droppedByPressure);
        assertEquals(50, queue.snapshot().queuedBytes);
        publish(queue, 6, 10);
        assertEquals(3, queue.snapshot().droppedByPressure);
        assertEquals(30, queue.snapshot().queuedBytes);
        assertEquals(50, queue.snapshot().peakBytes);
        for (int i = 4; i <= 6; i++) {
            PcmPacketQueue.Frame next = queue.takeFrame();
            assertEquals(i, next.bytes()[0]);
            queue.release(next);
        }
    }

    @Test public void transientPauseDropsPendingAndDecoderHeldFrames() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(5, 16, 5000);
        publish(queue, 1, 8);
        PcmPacketQueue.Frame midDecode = queue.acquireForWrite();
        queue.discardForPause();
        queue.discardWriteForPause(midDecode);
        assertEquals(2, queue.snapshot().droppedForPause);
        assertEquals(0, queue.snapshot().queuedBytes);
        publish(queue, 7, 8);
        PcmPacketQueue.Frame latest = queue.takeFrame();
        assertEquals(7, latest.bytes()[0]);
        queue.release(latest);
    }

    @Test public void closeUnblocksWaitingPlaybackAndReclaimsUnfinishedLease() throws Exception {
        PcmPacketQueue queue = new PcmPacketQueue(4, 20, 5000);
        PcmPacketQueue.Frame decoderOwned = queue.acquireForWrite();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            waiting.countDown();
            try {
                queue.takeFrame();
                failure.set(new AssertionError("expected pipeline read error"));
            } catch (IOException | InterruptedException e) {
                failure.set(e);
            }
        });
        waiter.start();
        assertTrue(waiting.await(2, TimeUnit.SECONDS));
        IOException end = new IOException("receiver disconnected");
        queue.close(end);
        waiter.join(2000);
        if (waiter.isAlive()) waiter.interrupt();
        assertFalse(waiter.isAlive());
        assertSame(end, failure.get());
        queue.publish(decoderOwned, 10, System.nanoTime());
        assertEquals(0, queue.snapshot().queuedBytes);
        assertNull(queue.acquireForWrite());
    }

    @Test public void legacyFrameDrainKeepsNewestBytesAndLeavesNextHeaderIntact() throws Exception {
        byte[] source = {1, 2, 3, 4, 5, 6, 7, 8, 4, 0, 0, 0};
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(source) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(1, len));
            }
        });
        byte[] output = new byte[4];
        assertEquals(4, PcmStream.readNewest(input, output, 8));
        assertArrayEquals(new byte[]{5, 6, 7, 8}, output);
        assertEquals(4, PcmStream.readFrameLength(input, 4));
    }

    @Test public void realLoopbackReadsFragmentedPcmAndHeartbeatIntoPlaybackLease() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        try (ServerSocket listener = new ServerSocket(0, 1, loopback);
             Socket client = new Socket(loopback, listener.getLocalPort());
             Socket accepted = listener.accept();
             WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.REALTIME, 4, 20)) {
            accepted.setSoTimeout(2000);
            OutputStream output = client.getOutputStream();
            output.write(new byte[]{0, 0, 0, 0, 4, 0});
            output.write(new byte[]{0, 0, 11, 12});
            output.write(new byte[]{13, 14});
            DataInputStream input = new DataInputStream(accepted.getInputStream());
            PcmPacketQueue queue = new PcmPacketQueue(3, 20, 5000);
            PcmPacketQueue.Frame frame = queue.acquireForWrite();
            assertEquals(0, decoder.read(input, frame.bytes()));
            int count = decoder.read(input, frame.bytes());
            queue.publish(frame, count, System.nanoTime());
            PcmPacketQueue.Frame playback = queue.takeFrame();
            assertSame(frame, playback);
            assertArrayEquals(new byte[]{11, 12, 13, 14}, Arrays.copyOf(playback.bytes(), playback.length()));
            queue.release(playback);
        }
    }

}
