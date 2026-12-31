#include <jni.h>
#include <android/log.h>
#include "focus_stack.hpp"
#include "long_exposure.hpp"
#include "sharpness.hpp"
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

namespace {
constexpr const char* kLogTag = "M55FlagshipNative";

std::mutex leMutex;
std::unordered_map<jlong, std::unique_ptr<m55::LongExposureAccumulator>> leSessions;
jlong nextLeToken = 1;

std::mutex stackMutex;
std::unordered_map<jlong, std::unique_ptr<m55::FocusStacker>> stackSessions;
jlong nextStackToken = 1;

template <typename T>
std::unique_ptr<T> takeSession(std::mutex& mutex,
                               std::unordered_map<jlong, std::unique_ptr<T>>& sessions,
                               jlong token) {
    std::lock_guard lock(mutex);
    auto item = sessions.extract(token);
    return item.empty() ? nullptr : std::move(item.mapped());
}

const uint8_t* directBytes(JNIEnv* env, jobject buffer, jlong needed) {
    if (!buffer || needed <= 0) return nullptr;
    if (env->GetDirectBufferCapacity(buffer) < needed) return nullptr;
    return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_m55_camera_night_LongExposureProcessor_nativeBeginLe(
    JNIEnv* env, jobject, jint width, jint height, jboolean trails,
    jfloatArray blacks, jint white, jfloatArray noise, jfloat fallbackSigma
) try {
    if (width <= 0 || height <= 0 || !blacks || !noise) return 0;
    if (env->GetArrayLength(blacks) < 4 || env->GetArrayLength(noise) < 8) return 0;
    float blackArr[4]{};
    float noiseArr[8]{};
    env->GetFloatArrayRegion(blacks, 0, 4, blackArr);
    env->GetFloatArrayRegion(noise, 0, 8, noiseArr);
    auto session = std::make_unique<m55::LongExposureAccumulator>();
    if (!session->begin(width, height, trails == JNI_TRUE, blackArr, white, noiseArr, fallbackSigma)) {
        return 0;
    }
    std::lock_guard lock(leMutex);
    const jlong token = nextLeToken++;
    leSessions[token] = std::move(session);
    return token;
} catch (...) {
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_m55_camera_night_LongExposureProcessor_nativeAddFrameLe(
    JNIEnv* env, jobject, jlong handle, jobject buffer, jint rowStride
) try {
    std::unique_ptr<m55::LongExposureAccumulator>* found = nullptr;
    {
        std::lock_guard lock(leMutex);
        auto item = leSessions.find(handle);
        if (item == leSessions.end()) return -1;
        found = &item->second;
    }
    if (rowStride <= 0) return -1;
    // Bounds-check the Java buffer against the session geometry before reading any row.
    const uint8_t* data = directBytes(env, buffer, static_cast<jlong>((*found)->frameBytesNeeded(rowStride)));
    if (!data) return -1;
    return (*found)->addFrame(data, rowStride);
} catch (...) {
    return -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_m55_camera_night_LongExposureProcessor_nativeFinishLe(
    JNIEnv* env, jobject, jlong handle, jobject outRaw, jobject outRgba,
    jfloat rGain, jfloat gGain, jfloat bGain
) try {
    auto session = takeSession(leMutex, leSessions, handle);
    if (!session || !outRaw || !outRgba) return -1;
    // Output capacity must cover the session geometry: finish writes mosaic and RGBA in full.
    if (env->GetDirectBufferCapacity(outRaw) < static_cast<jlong>(session->mosaicBytes()) ||
        env->GetDirectBufferCapacity(outRgba) < static_cast<jlong>(session->rgbaBytes())) return -1;
    uint16_t* raw = static_cast<uint16_t*>(env->GetDirectBufferAddress(outRaw));
    uint8_t* rgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outRgba));
    if (!raw || !rgba) return -1;
    if (reinterpret_cast<uintptr_t>(raw) % alignof(uint16_t) != 0) return -1;
    const int frames = session->finish(raw, rgba, rGain, gGain, bGain);
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "LongExposure finished %d frames", frames);
    return frames;
} catch (...) {
    return -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_m55_camera_night_LongExposureProcessor_nativeCancelLe(
    JNIEnv*, jobject, jlong handle
) {
    auto session = takeSession(leMutex, leSessions, handle);
    if (session) session->cancel();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeBeginStack(
    JNIEnv*, jobject, jint width, jint height, jint refIndex, jint frameCount
) try {
    auto session = std::make_unique<m55::FocusStacker>();
    if (!session->begin(width, height, refIndex, frameCount)) return 0;
    std::lock_guard lock(stackMutex);
    const jlong token = nextStackToken++;
    stackSessions[token] = std::move(session);
    return token;
} catch (...) {
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeAddFrameStack(
    JNIEnv* env, jobject, jlong handle, jobject rgba, jint index
) try {
    std::unique_ptr<m55::FocusStacker>* found = nullptr;
    {
        std::lock_guard lock(stackMutex);
        auto item = stackSessions.find(handle);
        if (item == stackSessions.end()) return -1;
        found = &item->second;
    }
    // A focus frame is exactly w*h*4 bytes; reject a short Java buffer before reading it.
    const uint8_t* data = directBytes(env, rgba, static_cast<jlong>((*found)->rgbaBytes()));
    if (!data) return -1;
    return (*found)->addFrame(data, index);
} catch (...) {
    return -1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeFinishStack(
    JNIEnv* env, jobject, jlong handle, jobject outRgba, jintArray dims
) try {
    auto session = takeSession(stackMutex, stackSessions, handle);
    if (!session || !outRgba || !dims || env->GetArrayLength(dims) < 3) return JNI_FALSE;
    if (env->GetDirectBufferCapacity(outRgba) < static_cast<jlong>(session->rgbaBytes())) return JNI_FALSE;
    uint8_t* rgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outRgba));
    if (!rgba) return JNI_FALSE;
    int outW = 0, outH = 0, clamped = 0;
    if (!session->finish(rgba, outW, outH, clamped)) return JNI_FALSE;
    const jint values[3] = {outW, outH, clamped};
    env->SetIntArrayRegion(dims, 0, 3, values);
    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "FocusStack finished %dx%d clamped=%d", outW, outH, clamped);
    return JNI_TRUE;
} catch (...) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeCancelStack(
    JNIEnv*, jobject, jlong handle
) {
    auto session = takeSession(stackMutex, stackSessions, handle);
    if (session) session->cancel();
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_m55_camera_night_SharpnessScorer_nativeScore(
    JNIEnv* env, jobject, jobject luma, jint w, jint h,
    jint roiL, jint roiT, jint roiR, jint roiB
) try {
    if (!luma || w <= 0 || h <= 0) return 0.f;
    if (env->GetDirectBufferCapacity(luma) < jlong(w) * h) return 0.f;
    const uint8_t* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(luma));
    if (!data) return 0.f;
    return m55::sharpnessScore(data, w, h, roiL, roiT, roiR, roiB);
} catch (...) {
    return 0.f;
}
