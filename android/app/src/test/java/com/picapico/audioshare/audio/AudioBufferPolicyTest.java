package com.picapico.audioshare.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AudioBufferPolicyTest {
    @Test
    public void usesFrameAlignedCapacityAndRoutingMinimum() {
        assertEquals(384, AudioBufferPolicy.framesForMillis(48000, 8));
        assertEquals(353, AudioBufferPolicy.framesForMillis(44100, 8));
        assertEquals(101, AudioBufferPolicy.roundUpFrames(401, 4));
        assertEquals(8196, AudioBufferPolicy.streamingBufferBytes(48000, 4, 8193, 4096, true));
        assertEquals(4608, AudioBufferPolicy.streamingBufferBytes(48000, 4, 1024, 2048, true));
    }

    @Test
    public void realtimeTargetIsBoundedByActualCapacity() {
        assertEquals(768, AudioBufferPolicy.lowLatencyBufferFrames(48000, 600, 2048));
        assertEquals(1024, AudioBufferPolicy.lowLatencyBufferFrames(48000, 1024, 2048));
        assertEquals(512, AudioBufferPolicy.lowLatencyBufferFrames(48000, 1024, 512));
        assertEquals(480, AudioBufferPolicy.lowLatencyStartFrames(48000, 768));
        assertEquals(256, AudioBufferPolicy.lowLatencyStartFrames(48000, 256));
    }

    @Test
    public void alignsAllPartialWritesToWholePcmFrames() {
        assertEquals(16, AudioBufferPolicy.alignedWriteSize(32, 17, 16));
        assertEquals(32, AudioBufferPolicy.alignedWriteSize(32, 80, 16));
        assertEquals(0, AudioBufferPolicy.alignedWriteSize(31, 80, 16));
        assertEquals(0, AudioBufferPolicy.alignedWriteSize(Integer.MIN_VALUE, 80, 16));
    }

    @Test
    public void onlyExplicitLowLatencyProfileRequestsFastAudioTrack() {
        assertFalse(AudioOutputFactory.requestFastAudioTrack(AudioApi.AUDIO_TRACK));
        assertFalse(AudioOutputFactory.requestFastAudioTrack(AudioApi.OPENSL));
        assertTrue(AudioOutputFactory.requestFastAudioTrack(AudioApi.AUDIO_TRACK_LOW_LATENCY));
    }

    @Test
    public void migratesOldAaudioPreferenceWithoutAdvertisingAaudio() {
        assertEquals(AudioApi.AUDIO_TRACK_LOW_LATENCY, AudioApi.fromPreference("AAUDIO"));
        assertEquals(AudioApi.AUDIO_TRACK_LOW_LATENCY,
                AudioApi.fromPreference("AUDIO_TRACK_LOW_LATENCY"));
        assertEquals(AudioApi.AUDIO_TRACK, AudioApi.fromPreference("unknown"));
    }
}
