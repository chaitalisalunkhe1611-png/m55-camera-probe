#include <jni.h>
#include <android/log.h>
#include "focus_stack.hpp"
#include "long_exposure.hpp"
#include "sharpness.hpp"
#include <cmath>
#include <cstdint>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace {
constexpr const char* kLogTag = "M55FlagshipNative";

// A session wrapper owns both the processor and the lock that protects it.
// The map only hands out shared_ptr copies; it never exposes a pointer into an
// unordered_map node (which can be invalidated by erase/rehash).
template <typename T>
struct Session {
    std::mutex mutex;
    T processor;
    bool active = true;
};

template <typename T>
using SessionMap = std::unordered_map<jlong, std::shared_ptr<Session<T>>>;

std::mutex leMutex;
SessionMap<m55::LongExposureAccumulator> leSessions;
jlong nextLeToken = 1;

std::mutex stackMutex;
SessionMap<m55::FocusStacker> stackSessions;
jlong nextStackToken = 1;

template <typename T>
std::shared_ptr<Session<T>> findSession(
    std::mutex& mutex, SessionMap<T>& sessions, jlong token) {
    std::lock_guard lock(mutex);
    const auto item = sessions.find(token);
    return item == sessions.end() ? nullptr : item->second;
}

template <typename T>
std::shared_ptr<Session<T>> takeSession(
    std::mutex& mutex, SessionMap<T>& sessions, jlong token) {
    std::lock_guard lock(mutex);
    const auto item = sessions.find(token);
    if (item == sessions.end()) return nullptr;
    auto session = item->second;
    // Finish and cancel are single-use.  Remove the map entry before doing any
    // validation or processing: Kotlin drops its handle on every finish path,
    // including a failed render, so retaining it here would leak the session.
    sessions.erase(item);
    return session;
}

const uint8_t* directBytes(JNIEnv* env, jobject buffer, jlong needed) {
    if (!buffer || needed <= 0) return nullptr;
    if (env->GetDirectBufferCapacity(buffer) < needed) return nullptr;
    return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
}

uint8_t* directBytesMut(JNIEnv* env, jobject buffer, jlong needed) {
    if (!buffer || needed <= 0) return nullptr;
    if (env->GetDirectBufferCapacity(buffer) < needed) return nullptr;
    return static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
}

bool validWbGain(jfloat gain) {
    return std::isfinite(gain) && gain >= 0.f && gain <= 16.f;
}

bool validFrameGeometry(int width, int height) {
    return width > 0 && height > 0 &&
           static_cast<int64_t>(width) * height <= 4096LL * 3072LL;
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
    auto session = std::make_shared<Session<m55::LongExposureAccumulator>>();
    if (!session->processor.begin(width, height, trails == JNI_TRUE, blackArr, white, noiseArr,
                                  fallbackSigma)) {
        return 0;
    }
    std::lock_guard lock(leMutex);
    if (nextLeToken == INT64_MAX) return 0;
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
    auto session = findSession(leMutex, leSessions, handle);
    if (!session || rowStride <= 0) return -1;
    std::lock_guard sessionLock(session->mutex);
    if (!session->active) return -1;
    const int width = session->processor.width();
    const int height = session->processor.height();
    if (!validFrameGeometry(width, height) || rowStride < width * 2) return -1;
    const int64_t needed = static_cast<int64_t>(height - 1) * rowStride + width * 2LL;
    const uint8_t* data = directBytes(env, buffer, needed);
    if (!data) return -1;
    return session->processor.addFrame(data, rowStride);
} catch (...) {
    return -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_m55_camera_night_LongExposureProcessor_nativeFinishLe(
    JNIEnv* env, jobject, jlong handle, jobject outRaw, jobject outRgba,
    jfloat rGain, jfloat gGain, jfloat bGain
) try {
    auto session = takeSession(leMutex, leSessions, handle);
    if (!session) return -1;
    std::lock_guard sessionLock(session->mutex);
    if (!session->active) return -1;
    session->active = false;
    if (!outRaw || !outRgba ||
        !validWbGain(rGain) || !validWbGain(gGain) || !validWbGain(bGain)) return -1;
    const int width = session->processor.width();
    const int height = session->processor.height();
    if (!validFrameGeometry(width, height)) return -1;
    const int64_t rawBytes = static_cast<int64_t>(width) * height * 2;
    const int64_t rgbaBytes = static_cast<int64_t>(width / 2) * (height / 2) * 4;
    uint16_t* raw = reinterpret_cast<uint16_t*>(directBytesMut(env, outRaw, rawBytes));
    uint8_t* rgba = directBytesMut(env, outRgba, rgbaBytes);
    if (!raw || !rgba || reinterpret_cast<uintptr_t>(raw) % alignof(uint16_t) != 0) return -1;
    const auto rawAddress = reinterpret_cast<uintptr_t>(raw);
    const auto rgbaAddress = reinterpret_cast<uintptr_t>(rgba);
    const bool overlaps = rawAddress < rgbaAddress
        ? rgbaAddress - rawAddress < static_cast<uintptr_t>(rawBytes)
        : rawAddress - rgbaAddress < static_cast<uintptr_t>(rgbaBytes);
    if (overlaps) return -1;
    const int frames = session->processor.finish(raw, rgba, rGain, gGain, bGain);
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
    if (!session) return;
    std::lock_guard sessionLock(session->mutex);
    if (session->active) {
        session->active = false;
        session->processor.cancel();
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeBeginStack(
    JNIEnv*, jobject, jint width, jint height, jint refIndex, jint frameCount
) try {
    auto session = std::make_shared<Session<m55::FocusStacker>>();
    if (!session->processor.begin(width, height, refIndex, frameCount)) return 0;
    std::lock_guard lock(stackMutex);
    if (nextStackToken == INT64_MAX) return 0;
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
    auto session = findSession(stackMutex, stackSessions, handle);
    if (!session) return -1;
    std::lock_guard sessionLock(session->mutex);
    if (!session->active) return -1;
    const int width = session->processor.width();
    const int height = session->processor.height();
    if (!validFrameGeometry(width, height)) return -1;
    const uint8_t* data = directBytes(
        env, rgba, static_cast<int64_t>(width) * height * 4);
    if (!data) return -1;
    return session->processor.addFrame(data, index);
} catch (...) {
    return -1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_FocusStackProcessor_nativeFinishStack(
    JNIEnv* env, jobject, jlong handle, jobject outRgba, jintArray dims
) try {
    auto session = takeSession(stackMutex, stackSessions, handle);
    if (!session) return JNI_FALSE;
    std::lock_guard sessionLock(session->mutex);
    if (!session->active) return JNI_FALSE;
    session->active = false;
    if (!outRgba || !dims || env->GetArrayLength(dims) < 3) return JNI_FALSE;
    const int width = session->processor.width();
    const int height = session->processor.height();
    if (!validFrameGeometry(width, height)) return JNI_FALSE;
    uint8_t* rgba = directBytesMut(
        env, outRgba, static_cast<int64_t>(width) * height * 4);
    if (!rgba) return JNI_FALSE;
    int outW = 0, outH = 0, clamped = 0;
    if (!session->processor.finish(rgba, outW, outH, clamped)) return JNI_FALSE;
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
    if (!session) return;
    std::lock_guard sessionLock(session->mutex);
    if (session->active) {
        session->active = false;
        session->processor.cancel();
    }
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
