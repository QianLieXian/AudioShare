package com.picapico.audioshare.audio;

import androidx.annotation.NonNull;

public enum AudioApi {
    AUDIO_TRACK("AudioTrack"),
    OPENSL("OpenSL ES"),
    AUDIO_TRACK_LOW_LATENCY("AudioTrack (Low Latency)");

    private final String displayName;

    AudioApi(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static AudioApi fromPreference(@NonNull String value) {
        // Upgrading keeps the old preference without claiming to use native AAudio.
        if ("AAUDIO".equalsIgnoreCase(value)) return AUDIO_TRACK_LOW_LATENCY;
        for (AudioApi api : values()) {
            if (api.name().equalsIgnoreCase(value)) {
                return api;
            }
        }
        return AUDIO_TRACK;
    }
}
