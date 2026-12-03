package com.picapico.audioshare.audio;

public interface AudioOutputEngine {
    boolean prepare(int sampleRate, int channelCount, int channelMask, int audioFormat, int bufferSize);

    void start();

    int write(byte[] buffer, int offset, int size);

    void stop();

    void release();

    int getAudioSessionId();

    /** The real backend in use, including any hardware refusal of low-latency mode. */
    default AudioApi actualBackend(AudioApi requested) {
        return requested;
    }

    /** Output/HAL diagnostics, never presented as measured end-to-end latency. */
    default String diagnostics() {
        return getClass().getSimpleName();
    }
}
