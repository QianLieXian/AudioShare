package com.picapico.audioshare.audio;

import android.media.AudioFormat;

public class NativeOpenSLEngine implements AudioOutputEngine {
    static {
        System.loadLibrary("audioshare-opensl");
    }

    private final boolean lowLatency;
    private long nativeHandle;

    public NativeOpenSLEngine(boolean lowLatency) {
        this.lowLatency = lowLatency;
    }

    @Override
    public synchronized boolean prepare(int sampleRate, int channelCount, int channelMask, int audioFormat, int bufferSize) {
        if (audioFormat != AudioFormat.ENCODING_PCM_16BIT) return false;
        release();
        nativeHandle = nativeCreate();
        if (nativeHandle == 0L) return false;
        if (nativeInit(nativeHandle, sampleRate, channelCount, channelMask, lowLatency)) return true;
        release();
        return false;
    }

    @Override
    public synchronized void start() {
        if (nativeHandle == 0L || !nativeStart(nativeHandle)) {
            throw new IllegalStateException("OpenSL ES could not start playback");
        }
    }

    @Override
    public synchronized int write(byte[] buffer, int offset, int size) {
        return nativeHandle == 0L ? -1 : nativeWrite(nativeHandle, buffer, offset, size);
    }

    @Override
    public synchronized void stop() {
        if (nativeHandle != 0L) nativeStop(nativeHandle);
    }

    @Override
    public synchronized void release() {
        if (nativeHandle != 0L) {
            nativeRelease(nativeHandle);
            nativeHandle = 0L;
        }
    }

    @Override
    public int getAudioSessionId() {
        return -1;
    }

    @Override
    public AudioApi actualBackend(AudioApi requested) {
        return AudioApi.OPENSL;
    }

    @Override
    public synchronized String diagnostics() {
        return nativeHandle == 0L ? "backend=OpenSL_ES state=closed" : nativeDiagnostics(nativeHandle);
    }

    private static native long nativeCreate();

    private static native boolean nativeInit(long handle, int sampleRate, int channelCount, int channelMask,
                                              boolean lowLatency);

    private static native boolean nativeStart(long handle);

    private static native int nativeWrite(long handle, byte[] buffer, int offset, int size);

    private static native void nativeStop(long handle);

    private static native void nativeRelease(long handle);

    private static native String nativeDiagnostics(long handle);
}
