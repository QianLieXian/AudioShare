package com.picapico.audioshare.audio;

import java.io.IOException;

/** Small single-producer/single-consumer queue; old audio is disposable, not live latency. */
public final class PcmPacketQueue {
    private final byte[][] slots;
    private final int[] lengths;
    private final long[] received;
    private final long maxAgeNanos;
    private final int maxQueuedBytes;
    private int head, count, queuedBytes;
    private long dropped;
    private boolean closed;
    private IOException failure;

    public PcmPacketQueue(int capacity, int maximumBytes, long maxAgeMillis) {
        this(capacity, maximumBytes, maxAgeMillis, capacity * maximumBytes);
    }

    public PcmPacketQueue(int capacity, int maximumBytes, long maxAgeMillis, int maxQueuedBytes) {
        if (capacity < 1 || maximumBytes < 1 || maxAgeMillis < 1 || maxQueuedBytes < maximumBytes) {
            throw new IllegalArgumentException("Invalid PCM queue capacity or age");
        }
        slots = new byte[capacity][maximumBytes];
        lengths = new int[capacity];
        received = new long[capacity];
        maxAgeNanos = maxAgeMillis * 1_000_000L;
        this.maxQueuedBytes = maxQueuedBytes;
    }

    public synchronized void offer(byte[] packet, int length, long nowNanos) {
        if (length <= 0 || length > slots[0].length || length > packet.length) {
            throw new IllegalArgumentException("Invalid PCM payload length");
        }
        if (closed) return;
        while (count == slots.length || queuedBytes > maxQueuedBytes - length) dropFirst();
        int tail = (head + count) % slots.length;
        System.arraycopy(packet, 0, slots[tail], 0, length);
        lengths[tail] = length;
        received[tail] = nowNanos;
        count++;
        queuedBytes += length;
        notifyAll();
    }

    public synchronized int take(byte[] target) throws IOException, InterruptedException {
        while (!closed) {
            long now = System.nanoTime();
            while (count != 0 && now - received[head] > maxAgeNanos) dropFirst();
            if (count != 0) {
                int length = lengths[head];
                System.arraycopy(slots[head], 0, target, 0, length);
                head = (head + 1) % slots.length;
                count--;
                queuedBytes -= length;
                return length;
            }
            wait();
        }
        if (failure != null) throw failure;
        return -1;
    }

    public synchronized void close(IOException error) {
        if (closed) return;
        closed = true;
        failure = error;
        count = 0;
        queuedBytes = 0;
        notifyAll();
    }

    public synchronized long getDropped() { return dropped; }

    private void dropFirst() {
        queuedBytes -= lengths[head];
        head = (head + 1) % slots.length;
        count--;
        dropped++;
    }
}
