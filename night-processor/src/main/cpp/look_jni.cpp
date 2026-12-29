#include <android/bitmap.h>
#include <jni.h>
#include "look_lut.hpp"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_LookProcessor_nativeApplyLookRgba(
    JNIEnv* env, jobject, jobject rgba, jint w, jint h, jint stride, jobject lut, jint lutSize, jboolean dither
) {
    if (!rgba || !lut || w <= 0 || h <= 0 || stride < w * 4 || lutSize < 2 || lutSize > 65) return JNI_FALSE;
    const jlong needRgba = jlong(stride) * h;
    const jlong needLut = jlong(lutSize) * lutSize * lutSize * 3 * 2;
    if (env->GetDirectBufferCapacity(rgba) < needRgba ||
        env->GetDirectBufferCapacity(lut) < needLut) return JNI_FALSE;
    auto* data = static_cast<uint8_t*>(env->GetDirectBufferAddress(rgba));
    const auto* lutData = static_cast<const uint16_t*>(env->GetDirectBufferAddress(lut));
    if (!data || !lutData || reinterpret_cast<uintptr_t>(lutData) % alignof(uint16_t)) return JNI_FALSE;
    return m55::applyLookRgba(data, w, h, stride, lutData, lutSize, dither == JNI_TRUE)
        ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_LookProcessor_nativeApplyLookBitmap(
    JNIEnv* env, jobject, jobject bitmap, jobject lut, jint lutSize, jboolean dither
) {
    if (!bitmap || !lut || lutSize < 2 || lutSize > 65) return JNI_FALSE;
    const jlong needLut = jlong(lutSize) * lutSize * lutSize * 3 * 2;
    if (env->GetDirectBufferCapacity(lut) < needLut) return JNI_FALSE;
    const auto* lutData = static_cast<const uint16_t*>(env->GetDirectBufferAddress(lut));
    if (!lutData || reinterpret_cast<uintptr_t>(lutData) % alignof(uint16_t)) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width <= 0 || info.height <= 0 ||
        info.stride > 65536 || info.stride < info.width * 4 ||
        info.width > 16384 || info.height > 16384) return JNI_FALSE;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return JNI_FALSE;
    const bool ok = m55::applyLookRgba(static_cast<uint8_t*>(pixels), info.width, info.height,
                                       info.stride, lutData, lutSize, dither == JNI_TRUE);
    return AndroidBitmap_unlockPixels(env, bitmap) == ANDROID_BITMAP_RESULT_SUCCESS && ok
        ? JNI_TRUE : JNI_FALSE;
}
