package com.picapico.audioshare.audio;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.AudioTimestamp;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.nio.ByteBuffer;
import java.util.concurrent.locks.LockSupport;

public class AudioTrackEngine implements AudioOutputEngine {
    private static final String TAG = "AudioTrackEngine";
    private static final int LOW_LATENCY_STALL_MS = 225;
    private static final int COMPAT_STALL_MS = 500;
    private final boolean lowLatencyMode;
    private final AudioTimestamp playbackTimestamp = new AudioTimestamp();
    private AudioTrack audioTrack;
    private ByteBuffer legacyStaging;
    private int frameBytes;
    private int writeLimitBytes;
    private int requestedFrames;
    private int sampleRate;
    private long acceptedFrames;
    private int stalledWrites;

    public AudioTrackEngine(boolean lowLatencyMode) {
        this.lowLatencyMode = lowLatencyMode;
    }

    @Override
    public boolean prepare(int sampleRate, int channelCount, int channelMask, int audioFormat, int bufferSize) {
        release();
        if (channelCount < 1 || channelCount > 8 || audioFormat != AudioFormat.ENCODING_PCM_16BIT
                || sampleRate < 4000 || sampleRate > 192000 || bufferSize <= 0) return false;
        try {
            int minimum = AudioTrack.getMinBufferSize(sampleRate, channelMask, audioFormat);
            if (minimum <= 0) return false;
            this.sampleRate = sampleRate;
            frameBytes = channelCount * 2;
            int capacity = AudioBufferPolicy.streamingBufferBytes(
                    sampleRate, frameBytes, bufferSize, minimum, lowLatencyMode);
            if (capacity > 4 * 1024 * 1024) {
                Log.w(TAG, "Refusing unreasonable device buffer: " + capacity);
                return false;
            }
            requestedFrames = capacity / frameBytes;
            writeLimitBytes = AudioBufferPolicy.framesForMillis(sampleRate, lowLatencyMode ? 10 : 20)
                    * frameBytes;
            acceptedFrames = 0;
            stalledWrites = 0;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioAttributes attributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                AudioFormat format = new AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build();
                AudioTrack.Builder builder = new AudioTrack.Builder()
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(capacity)
                        .setAudioAttributes(attributes)
                        .setAudioFormat(format);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && lowLatencyMode) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                }
                audioTrack = builder.build();
            } else {
                audioTrack = new AudioTrack(AudioManager.STREAM_MUSIC, sampleRate, channelMask,
                        audioFormat, capacity, AudioTrack.MODE_STREAM);
                // The non-blocking byte[] overload is API 23+. Lollipop supports the ByteBuffer
                // overload instead. Allocate once and never switch back to an unbounded HAL write.
                legacyStaging = ByteBuffer.allocateDirect(writeLimitBytes);
            }
            if (audioTrack.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "AudioTrack is not initialized");
                release();
                return false;
            }
            if (lowLatencyMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                applyRealtimeLimits(minimum);
            }
            Log.i(TAG, "prepared: rate=" + sampleRate + " channels=" + channelCount + " " + diagnostics());
            return true;
        } catch (RuntimeException exception) {
            Log.e(TAG, "prepare audio track error", exception);
            release();
            return false;
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private void applyRealtimeLimits(int minimum) {
        try {
            int capacityFrames = audioTrack.getBufferCapacityInFrames();
            if (capacityFrames <= 0) return;
            int desired = AudioBufferPolicy.lowLatencyBufferFrames(sampleRate,
                    AudioBufferPolicy.roundUpFrames(minimum, frameBytes), capacityFrames);
            if (audioTrack.getBufferSizeInFrames() > desired) {
                int result = audioTrack.setBufferSizeInFrames(desired);
                if (result <= 0) Log.d(TAG, "Buffer resize unavailable: " + result);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Some OEMs default to filling the entire buffer before rendering. Use at
                // most the verified active size, with practical prefill for a new stream.
                int actual = audioTrack.getBufferSizeInFrames();
                if (actual > 0) {
                    int threshold = AudioBufferPolicy.lowLatencyStartFrames(sampleRate, actual);
                    audioTrack.setStartThresholdInFrames(threshold);
                }
            }
        } catch (RuntimeException e) {
            Log.d(TAG, "HAL kept its default buffer parameters", e);
        }
    }

    @Override
    public void start() {
        if (audioTrack != null) audioTrack.play();
    }

    @Override
    public int write(@NonNull byte[] buffer, int offset, int size) {
        AudioTrack track = audioTrack;
        if (track == null) return AudioTrack.ERROR_INVALID_OPERATION;
        if (offset < 0 || offset > buffer.length || size < 0 || size > buffer.length - offset
                || offset % frameBytes != 0) return AudioTrack.ERROR_BAD_VALUE;
        int requested = AudioBufferPolicy.alignedWriteSize(size, writeLimitBytes, frameBytes);
        if (requested <= 0) return AudioTrack.ERROR_BAD_VALUE;
        if (legacyStaging != null) {
            legacyStaging.clear();
            legacyStaging.put(buffer, offset, requested).flip();
        }

        long deadline = SystemClock.elapsedRealtime() + (lowLatencyMode ? LOW_LATENCY_STALL_MS : COMPAT_STALL_MS);
        do {
            if (Thread.currentThread().isInterrupted()) return AudioTrack.ERROR_INVALID_OPERATION;
            int count = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ? track.write(buffer, offset, requested, AudioTrack.WRITE_NON_BLOCKING)
                    : track.write(legacyStaging, requested, AudioTrack.WRITE_NON_BLOCKING);
            if (count < 0) return count;
            if (count > 0) {
                if (count > requested || count % frameBytes != 0) return AudioTrack.ERROR_BAD_VALUE;
                acceptedFrames += count / frameBytes;
                return count;
            }
            LockSupport.parkNanos(lowLatencyMode ? 750_000 : 2_000_000);
        } while (SystemClock.elapsedRealtime() < deadline);
        stalledWrites++;
        Log.w(TAG, "AudioTrack stopped accepting PCM");
        return AudioTrack.ERROR_INVALID_OPERATION;
    }

    @Override
    public void stop() {
        AudioTrack track = audioTrack;
        if (track == null) return;
        try {
            track.pause();
            track.flush();
            track.stop();
        } catch (IllegalStateException ignored) {
        }
    }

    @Override
    public void release() {
        AudioTrack track = audioTrack;
        audioTrack = null;
        legacyStaging = null;
        if (track != null) {
            try {
                track.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public int getAudioSessionId() {
        AudioTrack track = audioTrack;
        return track == null ? AudioTrack.ERROR : track.getAudioSessionId();
    }

    @Override
    public AudioApi actualBackend(AudioApi requested) {
        AudioTrack track = audioTrack;
        if (track != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                if (track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                    return AudioApi.AUDIO_TRACK_LOW_LATENCY;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return AudioApi.AUDIO_TRACK;
    }

    @Override
    public String diagnostics() {
        AudioTrack track = audioTrack;
        if (track == null) return "backend=AudioTrack state=closed";
        StringBuilder details = new StringBuilder("backend=AudioTrack");
        details.append(" requestedLowLatency=").append(lowLatencyMode)
                .append(" requestedFrames=").append(requestedFrames)
                .append(" acceptedFrames=").append(acceptedFrames)
                .append(" stalledWrites=").append(stalledWrites);
        try {
            details.append(" nativeOutputRate=")
                    .append(AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC));
            // The platform playback head is not an acoustic measurement; report the
            // cursor alongside submitted frames to locate receiver-side backlog.
            if (track.getTimestamp(playbackTimestamp)) {
                details.append(" playbackTimestampFrame=").append(playbackTimestamp.framePosition)
                        .append(" playbackTimestampNanos=").append(playbackTimestamp.nanoTime);
            } else {
                details.append(" playbackHeadFrame=").append(track.getPlaybackHeadPosition() & 0xffffffffL);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int active = track.getBufferSizeInFrames();
                details.append(" activeFrames=").append(active)
                        .append(" activeMs=").append((long) active * 1000 / sampleRate);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                details.append(" capacityFrames=").append(track.getBufferCapacityInFrames())
                        .append(" underruns=").append(track.getUnderrunCount());
                AudioDeviceInfo route = track.getRoutedDevice();
                if (route != null) details.append(" routeType=").append(route.getType());
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int mode = track.getPerformanceMode();
                details.append(" actualLowLatency=").append(mode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .append(" perfMode=").append(mode);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                details.append(" startThresholdFrames=").append(track.getStartThresholdInFrames());
            }
        } catch (RuntimeException e) {
            details.append(" halStats=unavailable");
        }
        return details.toString();
    }
}
