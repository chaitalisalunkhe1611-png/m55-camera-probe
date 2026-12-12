#include <android/bitmap.h>
#include <jni.h>
#include "portrait_filter.hpp"

extern "C" JNIEXPORT jint JNICALL
Java_com_m55_camera_night_PortraitProcessor_nativeRender(
    JNIEnv* env, jobject, jobject bitmap, jobject mask, jint maskW, jint maskH, jfloat aperture
) {
    if (!bitmap || !mask || maskW < 2 || maskH < 2 || maskW > 1024 || maskH > 1024 ||
        env->GetDirectBufferCapacity(mask) < jlong(maskW)*maskH*4) return m55::Invalid;
    auto* data = static_cast<const float*>(env->GetDirectBufferAddress(mask));
    if (!data || reinterpret_cast<uintptr_t>(data) % alignof(float)) return m55::Invalid;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width > 4080 || info.height > 4080 ||
        info.stride > 65536 || info.stride < info.width*4) return m55::Invalid;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return m55::Invalid;
    const auto result = m55::portrait(static_cast<uint8_t*>(pixels), info.width, info.height,
                                      info.stride, data, maskW, maskH, aperture);
    return AndroidBitmap_unlockPixels(env, bitmap) == ANDROID_BITMAP_RESULT_SUCCESS
        ? result : m55::Invalid;
}
