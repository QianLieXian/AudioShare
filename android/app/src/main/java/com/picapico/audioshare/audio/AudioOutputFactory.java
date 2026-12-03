package com.picapico.audioshare.audio;

public final class AudioOutputFactory {
    private AudioOutputFactory() {
    }

    public static AudioOutputEngine create(AudioApi api) {
        return create(api, false);
    }

    public static AudioOutputEngine create(AudioApi api, boolean preferLowLatency) {
        switch (api) {
            case OPENSL:
                return new NativeOpenSLEngine();
            case AAUDIO:
                return new AudioTrackEngine(true);
            case AUDIO_TRACK:
            default:
                return new AudioTrackEngine(preferLowLatency);
        }
    }
}
