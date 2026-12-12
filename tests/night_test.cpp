// Host boundary tests run the actual JNI entry points. Only the JDK direct-buffer
// and FloatArray accessors are simulated, not the processing or handle registry.
#include "night_merger.cpp"
#include <cassert>
#include <cstdio>
#include <limits>

struct Buffer : _jobject {
    void* address;
    jlong bytes;
    Buffer(void* data, jlong count) : address(data), bytes(count) {}
};
struct Bins : _jfloatArray {
    jsize count = 64;
    float data[64]{};
};

int main() {
    JNINativeInterface_ ops{};
    ops.GetDirectBufferAddress = [](JNIEnv*, jobject o) { return static_cast<Buffer*>(o)->address; };
    ops.GetDirectBufferCapacity = [](JNIEnv*, jobject o) { return static_cast<Buffer*>(o)->bytes; };
    ops.GetArrayLength = [](JNIEnv*, jarray a) { return static_cast<Bins*>(a)->count; };
    ops.SetFloatArrayRegion = [](JNIEnv*, jfloatArray a, jsize first, jsize count, const jfloat* src) {
        Bins* bins = static_cast<Bins*>(a);
        assert(first >= 0 && first + count <= bins->count);
        std::copy_n(src, count, bins->data + first);
    };
    JNIEnv e{&ops};
    constexpr int w=4080, h=3072, n=w*h;
    auto begin = [&](int width, int count) {
        return Java_com_m55_camera_night_NightBurstProcessor_nativeBeginBurst(
            &e, nullptr, width, h, count, 64, 1023, 12.f);
    };
    auto cancel = [&](jlong token) {
        Java_com_m55_camera_night_NightBurstProcessor_nativeCancelBurst(&e, nullptr, token);
    };
    auto add = [&](jlong token, Buffer& buffer, int stride) {
        return Java_com_m55_camera_night_NightBurstProcessor_nativeAddFrame(&e, nullptr, token, &buffer, stride);
    };
    auto merge = [&](jlong token, Buffer& a, Buffer& b) {
        return Java_com_m55_camera_night_NightBurstProcessor_nativeMergeAndFinish(
            &e, nullptr, token, &a, &b, 1.f, 1.f, 1.f, JNI_FALSE);
    };
    assert(!begin(-1,4) && !begin(w,0) && !begin(w,9));
    std::vector<uint16_t> src(n, 300), dst(n, 0);
    std::vector<uint8_t> rgba(n, 0);
    Buffer in(src.data(), 2*n), out(dst.data(), 2*n), preview(rgba.data(), n);
    auto first = begin(w, 1);
    assert(first > 0 && add(first, in, -1) == -1);
    assert(add(first, in, 2*w-2) == -1);
    in.bytes--;
    assert(add(first, in, 2*w) == -1);
    in.bytes++;
    cancel(first);
    cancel(first);
    assert(add(first, in, 2*w) == -1 && merge(first, out, preview) == -1);
    auto second = begin(w,1);
    assert(second != first && add(second, in, 2*w) == 1);
    preview.bytes--;
    assert(merge(second, out, preview) == -1 && dst.front() == 0);
    preview.bytes++;
    auto third = begin(w,2);
    assert(add(third, in, 2*w) == 1 && add(third, in, 2*w) == 2);
    assert(add(third, in, 2*w) == -1);
    assert(merge(third, out, preview) == 0);
    assert(src == dst && rgba[3] == 255 && rgba.back() == 255);
    cancel(third);
    assert(bursts.empty());

    uint8_t luma[64]{};
    uint8_t pixels[256]{};
    Buffer y(luma,64), mask(pixels,256);
    Bins bins;
    auto analyze = [&](int stride) {
        return Java_com_m55_camera_night_PreviewAnalyzer_nativeAnalyzeYPlane(
            &e, nullptr, &y, 8, 8, stride, 1, 270, true, true, true, true, 96, &bins, &mask, 8, 8);
    };
    assert(!analyze(-1) && !analyze(9) && !analyze(7));
    bins.count = 63;
    assert(!analyze(8));
    bins.count = 64;
    mask.bytes--;
    assert(!analyze(8));
    mask.bytes++;
    assert(analyze(8) && bins.data[0] == 1.f && pixels[3] != 0);
    std::puts("Night handle, RAW merge, capacity, histogram and assist-mask tests passed");
}
