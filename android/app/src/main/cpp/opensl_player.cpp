#include <jni.h>
#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>
#include <android/log.h>
#include <cstdint>
#include "pcm_slots.h"
#include <cstdio>
#include <mutex>
#include <condition_variable>
#include <chrono>

#define LOG_TAG "AudioShareOpenSL"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {
SLuint32 ConvertChannelMask(int androidMask, int channelCount) {
    if (channelCount == 1) return SL_SPEAKER_FRONT_CENTER;
    SLuint32 mask = 0;
    if (androidMask & 0x4) mask |= SL_SPEAKER_FRONT_LEFT;
    if (androidMask & 0x8) mask |= SL_SPEAKER_FRONT_RIGHT;
    if (androidMask & 0x10) mask |= SL_SPEAKER_FRONT_CENTER;
    if (androidMask & 0x20) mask |= SL_SPEAKER_LOW_FREQUENCY;
    if (androidMask & 0x40) mask |= SL_SPEAKER_BACK_LEFT;
    if (androidMask & 0x80) mask |= SL_SPEAKER_BACK_RIGHT;
    if (androidMask & 0x800) mask |= SL_SPEAKER_SIDE_LEFT;
    if (androidMask & 0x1000) mask |= SL_SPEAKER_SIDE_RIGHT;
    if (mask == 0) {
        if (channelCount == 1) {
            mask = SL_SPEAKER_FRONT_CENTER;
        } else {
            mask = SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT;
        }
    }
    return mask;
}
}

class OpenSLPlayer {
public:
    bool init(int sampleRate, int channelCount, int channelMask, bool lowLatency) {
        release();
        if (!slots.configure(sampleRate, channelCount, lowLatency)) return false;
        preferLowLatency = lowLatency;
        frameBytes = static_cast<size_t>(channelCount) * 2;
        acceptedFrames = 0;
        lowLatencyConfigAccepted = false;
        emptyEvents = 0;
        stalledWrites = 0;
        peakFrames = 0;
        startedOnce = false;
        SLresult result = slCreateEngine(&engineObject, 0, nullptr, 0, nullptr, nullptr);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Create engine failed: %d", result);
            return false;
        }
        result = (*engineObject)->Realize(engineObject, SL_BOOLEAN_FALSE);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Realize engine failed: %d", result);
            release();
            return false;
        }
        result = (*engineObject)->GetInterface(engineObject, SL_IID_ENGINE, &engineInterface);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Get engine interface failed: %d", result);
            release();
            return false;
        }
        result = (*engineInterface)->CreateOutputMix(engineInterface, &outputMixObject, 0, nullptr, nullptr);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Create output mix failed: %d", result);
            release();
            return false;
        }
        result = (*outputMixObject)->Realize(outputMixObject, SL_BOOLEAN_FALSE);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Realize output mix failed: %d", result);
            release();
            return false;
        }

        SLDataLocator_AndroidSimpleBufferQueue locatorBufferQueue = {
                SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, static_cast<SLuint32>(slots.capacity())
        };
        SLuint32 slChannelMask = ConvertChannelMask(channelMask, channelCount);
        SLDataFormat_PCM formatPcm = {
                SL_DATAFORMAT_PCM,
                static_cast<SLuint32>(channelCount),
                static_cast<SLuint32>(sampleRate * 1000),
                SL_PCMSAMPLEFORMAT_FIXED_16,
                SL_PCMSAMPLEFORMAT_FIXED_16,
                slChannelMask,
                SL_BYTEORDER_LITTLEENDIAN
        };
        SLDataSource audioSource = { &locatorBufferQueue, &formatPcm };
        SLDataLocator_OutputMix locatorOutputMix = {SL_DATALOCATOR_OUTPUTMIX, outputMixObject};
        SLDataSink audioSink = { &locatorOutputMix, nullptr };

        const SLInterfaceID interfaceIds[2] = {SL_IID_ANDROIDSIMPLEBUFFERQUEUE, SL_IID_ANDROIDCONFIGURATION};
        const SLboolean interfaceRequired[2] = {SL_BOOLEAN_TRUE, SL_BOOLEAN_FALSE};
        result = (*engineInterface)->CreateAudioPlayer(engineInterface,
                                                       &playerObject,
                                                       &audioSource,
                                                       &audioSink,
                                                       2,
                                                       interfaceIds,
                                                       interfaceRequired);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Create audio player failed: %d", result);
            release();
            return false;
        }
        SLAndroidConfigurationItf configItf = nullptr;
        if ((*playerObject)->GetInterface(playerObject, SL_IID_ANDROIDCONFIGURATION, &configItf) == SL_RESULT_SUCCESS) {
            const SLint32 streamType = SL_ANDROID_STREAM_MEDIA;
            (*configItf)->SetConfiguration(configItf, SL_ANDROID_KEY_STREAM_TYPE, &streamType, sizeof(streamType));
#ifdef SL_ANDROID_KEY_PERFORMANCE_MODE
            if (preferLowLatency) {
                const SLuint32 performance = SL_ANDROID_PERFORMANCE_LATENCY;
                lowLatencyConfigAccepted = (*configItf)->SetConfiguration(configItf,
                        SL_ANDROID_KEY_PERFORMANCE_MODE, &performance, sizeof(performance)) == SL_RESULT_SUCCESS;
            }
#endif
        }
        result = (*playerObject)->Realize(playerObject, SL_BOOLEAN_FALSE);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Realize player failed: %d", result);
            release();
            return false;
        }
        result = (*playerObject)->GetInterface(playerObject, SL_IID_PLAY, &playInterface);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Get play interface failed: %d", result);
            release();
            return false;
        }
        result = (*playerObject)->GetInterface(playerObject, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &bufferQueueInterface);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Get buffer queue interface failed: %d", result);
            release();
            return false;
        }
        result = (*bufferQueueInterface)->RegisterCallback(bufferQueueInterface, BufferCallback, this);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Register callback failed: %d", result);
            release();
            return false;
        }
        initialized = true;
        LOGI("Prepared PCM: rate=%d channels=%d mask=%u slots=%zu slotFrames=%zu",
             sampleRate, channelCount, slChannelMask, slots.capacity(), slots.slotFrames());
        return true;
    }

    bool start() {
        if (!initialized || startedOnce) return false;
        SLresult result = (*playInterface)->SetPlayState(playInterface, SL_PLAYSTATE_PLAYING);
        if (result != SL_RESULT_SUCCESS) {
            LOGE("Start player failed: %d", result);
            return false;
        }
        // No audio is submitted before start. A stopped player is terminal, so an
        // OEM callback from Clear() cannot later retire a buffer from a new run.
        std::lock_guard<std::mutex> lock(mutex);
        startedOnce = true;
        accepting = true;
        return true;
    }

    void stop() {
        if (!initialized) return;
        {
            std::lock_guard<std::mutex> lock(mutex);
            accepting = false;
            condition.notify_all();
        }
        // Never hold the callback's mutex across driver calls.
        (*playInterface)->SetPlayState(playInterface, SL_PLAYSTATE_STOPPED);
        (*bufferQueueInterface)->Clear(bufferQueueInterface);
        std::lock_guard<std::mutex> lock(mutex);
        slots.clear();
    }

    int write(JNIEnv *env, jbyteArray source, jint offset, jint length) {
        if (!initialized || bufferQueueInterface == nullptr || length <= 0) return -1;
        size_t chunkBytes = 0;
        uint8_t *slot = nullptr;
        {
            std::unique_lock<std::mutex> lock(mutex);
            if (!condition.wait_for(lock, std::chrono::milliseconds(preferLowLatency ? 180 : 450), [this] {
                    return !accepting || slots.count() < slots.capacity();
                })) {
                ++stalledWrites;
                LOGE("Buffer queue stalled");
                return -1;
            }
            if (!accepting) return -1;
            slot = slots.reserve(static_cast<size_t>(length), chunkBytes);
            if (slot == nullptr) return -1;
            peakFrames = std::max(peakFrames, slots.queuedFrames());
        }

        // Copy only this frame-aligned fragment directly to its HAL-owned slot.
        // Never pin/copy the entire Java array, and do not allocate per write.
        env->GetByteArrayRegion(source, offset, static_cast<jsize>(chunkBytes),
                                reinterpret_cast<jbyte *>(slot));
        if (env->ExceptionCheck()) {
            std::lock_guard<std::mutex> lock(mutex);
            slots.cancelTail();
            return -1;
        }
        SLresult result = (*bufferQueueInterface)->Enqueue(bufferQueueInterface, slot,
                                                          static_cast<SLuint32>(chunkBytes));
        if (result != SL_RESULT_SUCCESS) {
            std::lock_guard<std::mutex> lock(mutex);
            // A failed enqueue has no callback for the reserved tail; callbacks
            // for preceding slots may already have completed meanwhile.
            slots.cancelTail();
            LOGE("Enqueue buffer failed: %d", result);
            return -1;
        }
        std::lock_guard<std::mutex> lock(mutex);
        acceptedFrames += chunkBytes / frameBytes;
        return static_cast<int>(chunkBytes);
    }

    jstring diagnostics(JNIEnv *env) {
        char detail[384];
        {
            std::lock_guard<std::mutex> lock(mutex);
            std::snprintf(detail, sizeof(detail),
                          "backend=OpenSL_ES requestedLowLatency=%s lowLatencyConfigAccepted=%s"
                          " slots=%zu slotFrames=%zu queuedFrames=%zu peakQueuedFrames=%zu"
                          " acceptedFrames=%llu queueEmptyEvents=%llu stalledWrites=%llu",
                          preferLowLatency ? "true" : "false", lowLatencyConfigAccepted ? "true" : "false",
                          slots.capacity(), slots.slotFrames(), slots.queuedFrames(), peakFrames,
                          acceptedFrames, emptyEvents, stalledWrites);
        }
        return env->NewStringUTF(detail);
    }

    void release() {
        stop();
        if (playerObject != nullptr) {
            (*playerObject)->Destroy(playerObject);
            playerObject = nullptr;
            playInterface = nullptr;
            bufferQueueInterface = nullptr;
        }
        if (outputMixObject != nullptr) {
            (*outputMixObject)->Destroy(outputMixObject);
            outputMixObject = nullptr;
        }
        if (engineObject != nullptr) {
            (*engineObject)->Destroy(engineObject);
            engineObject = nullptr;
            engineInterface = nullptr;
        }
        initialized = false;
    }

    ~OpenSLPlayer() {
        release();
    }

private:
    static void BufferCallback(SLAndroidSimpleBufferQueueItf queue, void *context) {
        auto *player = static_cast<OpenSLPlayer *>(context);
        if (player == nullptr) return;
        std::lock_guard<std::mutex> lock(player->mutex);
        if (!player->accepting) return;
        if (player->slots.finish() && player->slots.count() == 0) ++player->emptyEvents;
        player->condition.notify_one();
    }

    SLObjectItf engineObject = nullptr;
    SLEngineItf engineInterface = nullptr;
    SLObjectItf outputMixObject = nullptr;
    SLObjectItf playerObject = nullptr;
    SLPlayItf playInterface = nullptr;
    SLAndroidSimpleBufferQueueItf bufferQueueInterface = nullptr;
    bool initialized = false;
    std::mutex mutex;
    std::condition_variable condition;
    audioshare::PcmSlots slots;
    bool startedOnce = false;
    bool accepting = false;
    bool preferLowLatency = false;
    bool lowLatencyConfigAccepted = false;
    size_t frameBytes = 0;
    size_t peakFrames = 0;
    unsigned long long acceptedFrames = 0;
    unsigned long long emptyEvents = 0;
    unsigned long long stalledWrites = 0;
};

extern "C"
JNIEXPORT jlong JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeCreate(JNIEnv *env, jclass clazz) {
    auto *player = new (std::nothrow) OpenSLPlayer();
    return reinterpret_cast<jlong>(player);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeInit(JNIEnv *env, jclass clazz,
                                                                 jlong handle, jint sampleRate,
                                                                 jint channelCount,
                                                                 jint channelMask, jboolean lowLatency) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    if (player == nullptr) return JNI_FALSE;
    bool result = player->init(sampleRate, channelCount, channelMask, lowLatency == JNI_TRUE);
    return result ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeStart(JNIEnv *env, jclass clazz,
                                                                  jlong handle) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    if (player == nullptr) return JNI_FALSE;
    return player->start() ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeWrite(JNIEnv *env, jclass clazz,
                                                                  jlong handle, jbyteArray array,
                                                                  jint offset, jint length) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    if (player == nullptr || array == nullptr) return -1;
    jsize arrayLength = env->GetArrayLength(array);
    if (offset < 0 || length <= 0 || offset > arrayLength || length > arrayLength - offset) return -1;
    return player->write(env, array, offset, length);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeStop(JNIEnv *env, jclass clazz,
                                                                 jlong handle) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    if (player == nullptr) return;
    player->stop();
}

extern "C"
JNIEXPORT void JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeRelease(JNIEnv *env, jclass clazz,
                                                                    jlong handle) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    if (player == nullptr) return;
    delete player;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_picapico_audioshare_audio_NativeOpenSLEngine_nativeDiagnostics(JNIEnv *env, jclass clazz,
                                                                      jlong handle) {
    auto *player = reinterpret_cast<OpenSLPlayer *>(handle);
    return player == nullptr ? env->NewStringUTF("backend=OpenSL_ES state=closed") : player->diagnostics(env);
}
