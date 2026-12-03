package com.picapico.audioshare.audio;

public final class AudioOutputFactory {
    private AudioOutputFactory() {
    }

    public static AudioOutputEngine create(AudioApi api) {
        return create(api, false);
    }

    public static AudioOutputEngine create(AudioApi api, boolean preferLowLatency) {
        if (api == AudioApi.OPENSL) return new NativeOpenSLEngine(preferLowLatency);
        return new AudioTrackEngine(requestFastAudioTrack(api));
    }

    // Wire protocol and AudioTrack mode are separate choices. In particular a raw
    // realtime connection must not silently turn standard AudioTrack into fast mode.
    static boolean requestFastAudioTrack(AudioApi api) {
        return api == AudioApi.AUDIO_TRACK_LOW_LATENCY;
    }
}
