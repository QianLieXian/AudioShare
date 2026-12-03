package com.picapico.audioshare.audio;

/** Sample-frame calculations isolated from Android for deterministic tests. */
final class AudioBufferPolicy {
    private AudioBufferPolicy() {}

    static int framesForMillis(int sampleRate, int millis) {
        if (sampleRate <= 0 || millis <= 0) throw new IllegalArgumentException("Invalid PCM timing");
        long frames = ((long) sampleRate * millis + 999) / 1000;
        if (frames > Integer.MAX_VALUE) throw new IllegalArgumentException("PCM frame count overflow");
        return (int) frames;
    }

    static int roundUpFrames(int bytes, int frameBytes) {
        if (bytes <= 0 || frameBytes <= 0) throw new IllegalArgumentException("Invalid PCM buffer");
        return (int) (((long) bytes + frameBytes - 1) / frameBytes);
    }

    static int streamingBufferBytes(int sampleRate, int frameBytes, int requested, int driverMinimum,
                                    boolean lowLatency) {
        int capacityFrames = Math.max(roundUpFrames(Math.max(requested, driverMinimum), frameBytes),
                framesForMillis(sampleRate, lowLatency ? 24 : 32));
        if (capacityFrames > Integer.MAX_VALUE / frameBytes) {
            throw new IllegalArgumentException("PCM buffer size overflow");
        }
        return capacityFrames * frameBytes;
    }

    static int lowLatencyBufferFrames(int sampleRate, int driverMinFrames, int capacity) {
        if (driverMinFrames <= 0 || capacity <= 0) throw new IllegalArgumentException("Invalid PCM capacity");
        return Math.min(capacity, Math.max(driverMinFrames, framesForMillis(sampleRate, 16)));
    }

    static int lowLatencyStartFrames(int sampleRate, int bufferFrames) {
        if (bufferFrames <= 0) throw new IllegalArgumentException("Invalid PCM start threshold");
        return Math.min(bufferFrames, Math.max(framesForMillis(sampleRate, 10), bufferFrames / 2 + bufferFrames % 2));
    }

    static int alignedWriteSize(int size, int maxBytes, int frameBytes) {
        if (frameBytes <= 0 || size <= 0 || maxBytes <= 0 || size % frameBytes != 0) return 0;
        int written = Math.min(size, maxBytes);
        return written - written % frameBytes;
    }
}
