package com.picapico.audioshare.audio;

import java.io.IOException;
import java.util.ArrayDeque;

/** Bounded single-producer/single-consumer playout queue with exclusive reusable frame leases. */
public final class PcmPacketQueue {
    private static final int FREE = 0, WRITING = 1, QUEUED = 2, READING = 3;

    public static final class Frame {
        private final PcmPacketQueue owner;
        private final byte[] bytes;
        private int state = FREE, length;
        private long receivedNanos, queueAgeNanos;

        private Frame(PcmPacketQueue owner, int maximum) {
            this.owner = owner;
            this.bytes = new byte[maximum];
        }

        public byte[] bytes() { return bytes; }
        public int length() { return length; }
        public long queueAgeNanos() { return queueAgeNanos; }
    }

    public static final class Stats {
        public final long droppedByPressure, droppedByAge, droppedForPause;
        public final int queuedBytes, peakBytes;

        private Stats(long pressure, long age, long pause, int current, int peak) {
            droppedByPressure = pressure;
            droppedByAge = age;
            droppedForPause = pause;
            queuedBytes = current;
            peakBytes = peak;
        }
    }

    private final ArrayDeque<Frame> ready;
    private final ArrayDeque<Frame> free;
    private final long maxAgeNanos;
    private final int capacity, maximum, maxQueuedBytes, catchUpBytes;
    private int queuedBytes, peakBytes;
    private long droppedByPressure, droppedByAge, droppedForPause;
    private boolean closed;
    private IOException failure;

    public PcmPacketQueue(int capacity, int maximumBytes, long maxAgeMillis) {
        this(capacity, maximumBytes, maxAgeMillis, capProduct(capacity, maximumBytes));
    }

    private static int capProduct(int capacity, int maximumBytes) {
        long bytes = (long) capacity * maximumBytes;
        return bytes > Integer.MAX_VALUE || bytes < 1 ? 0 : (int) bytes;
    }

    public PcmPacketQueue(int capacity, int maximumBytes, long maxAgeMillis, int maxQueuedBytes) {
        this(capacity, maximumBytes, maxAgeMillis, maxQueuedBytes, maxQueuedBytes);
    }

    public PcmPacketQueue(int capacity, int maximumBytes, long maxAgeMillis,
                          int maxQueuedBytes, int catchUpBytes) {
        if (capacity < 1 || capacity > 32 || maximumBytes < 1 || maxAgeMillis < 1
                || maxAgeMillis > Long.MAX_VALUE / 1_000_000L || maxQueuedBytes < maximumBytes
                || catchUpBytes < maximumBytes || catchUpBytes > maxQueuedBytes) {
            throw new IllegalArgumentException("Invalid PCM queue capacity or age");
        }
        this.capacity = capacity;
        maximum = maximumBytes;
        maxAgeNanos = maxAgeMillis * 1_000_000L;
        this.maxQueuedBytes = maxQueuedBytes;
        this.catchUpBytes = catchUpBytes;
        ready = new ArrayDeque<>(capacity);
        free = new ArrayDeque<>(capacity + 2);
        // One frame may be held by each of the producer and consumer concurrently.
        for (int i = 0; i < capacity + 2; i++) free.addLast(new Frame(this, maximumBytes));
    }

    public synchronized Frame acquireForWrite() {
        if (closed) return null;
        Frame frame = free.pollFirst();
        if (frame == null) throw new IllegalStateException("PCM frame lease not released");
        frame.state = WRITING;
        return frame;
    }

    public synchronized void cancelWrite(Frame frame) {
        require(frame, WRITING);
        recycle(frame);
    }

    public synchronized void discardWriteForPause(Frame frame) {
        require(frame, WRITING);
        if (!closed) droppedForPause++;
        recycle(frame);
    }

    public synchronized void publish(Frame frame, int length, long nowNanos) {
        require(frame, WRITING);
        if (length <= 0 || length > maximum) {
            throw new IllegalArgumentException("Invalid PCM payload length");
        }
        if (closed) {
            recycle(frame);
            return;
        }
        discardExpired(nowNanos);
        boolean pressure = false;
        while (ready.size() == capacity || queuedBytes > maxQueuedBytes - length) {
            dropFirst();
            droppedByPressure++;
            pressure = true;
        }
        if (pressure) {
            // Normally allow the entire sender burst. Only shorten backlog after overflow.
            while (queuedBytes > catchUpBytes - length) {
                dropFirst();
                droppedByPressure++;
            }
        }
        frame.length = length;
        frame.receivedNanos = nowNanos;
        frame.state = QUEUED;
        ready.addLast(frame);
        queuedBytes += length;
        peakBytes = Math.max(peakBytes, queuedBytes);
        notifyAll();
    }

    public synchronized Frame takeFrame() throws IOException, InterruptedException {
        while (!closed) {
            long now = System.nanoTime();
            discardExpired(now);
            Frame frame = ready.pollFirst();
            if (frame != null) {
                queuedBytes -= frame.length;
                frame.queueAgeNanos = Math.max(0L, now - frame.receivedNanos);
                frame.state = READING;
                return frame;
            }
            wait();
        }
        if (failure != null) throw failure;
        return null;
    }

    public synchronized void release(Frame frame) {
        require(frame, READING);
        recycle(frame);
    }

    public synchronized void discardForPause() {
        while (!ready.isEmpty()) {
            dropFirst();
            droppedForPause++;
        }
    }

    // Compatibility wrappers used by existing tools/tests. The stream uses the lease API.
    public synchronized void offer(byte[] packet, int length, long nowNanos) {
        if (length <= 0 || length > maximum || length > packet.length) {
            throw new IllegalArgumentException("Invalid PCM payload length");
        }
        Frame frame = acquireForWrite();
        if (frame != null) {
            System.arraycopy(packet, 0, frame.bytes, 0, length);
            publish(frame, length, nowNanos);
        }
    }

    public int take(byte[] target) throws IOException, InterruptedException {
        Frame frame = takeFrame();
        if (frame == null) return -1;
        try {
            System.arraycopy(frame.bytes, 0, target, 0, frame.length);
            return frame.length;
        } finally {
            release(frame);
        }
    }

    public synchronized void close(IOException error) {
        if (closed) return;
        closed = true;
        failure = error;
        while (!ready.isEmpty()) dropFirst();
        notifyAll();
    }

    public synchronized long getDropped() { return droppedByPressure + droppedByAge + droppedForPause; }

    public synchronized Stats snapshot() {
        return new Stats(droppedByPressure, droppedByAge, droppedForPause, queuedBytes, peakBytes);
    }

    private void require(Frame frame, int expected) {
        if (frame == null || frame.owner != this || frame.state != expected) {
            throw new IllegalArgumentException("Invalid PCM frame lease");
        }
    }

    private void discardExpired(long now) {
        while (!ready.isEmpty() && now - ready.peekFirst().receivedNanos > maxAgeNanos) {
            dropFirst();
            droppedByAge++;
        }
    }

    private void dropFirst() {
        Frame frame = ready.removeFirst();
        queuedBytes -= frame.length;
        recycle(frame);
    }

    private void recycle(Frame frame) {
        frame.state = FREE;
        free.addLast(frame);
    }
}
