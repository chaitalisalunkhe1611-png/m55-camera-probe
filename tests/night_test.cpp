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
    ops.GetFloatArrayRegion = [](JNIEnv*, jfloatArray a, jsize first, jsize count, jfloat* dst) {
        const auto* bins=static_cast<Bins*>(a);
        assert(first>=0 && first+count<=bins->count);
        std::copy_n(bins->data+first,count,dst);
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
            &e, nullptr, token, &a, &b, 1.f, 1.f, 1.f, JNI_FALSE, nullptr);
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

    // Normalized shot/read variance is converted to DN squared, with a floor.
    const float coefficients[]{.001f,.00001f};
    assert(std::abs(m55::noiseVariance(543.5f,64,959,coefficients)-469.1f)<1.f);
    assert(m55::noiseVariance(0,64,959,coefficients)>0);
    float red,green,blue;
    m55::demosaicQuad(src.data(),w,h,0,0,64,1.f/959,red,green,blue);
    assert(std::abs(red-green)<1e-6 && std::abs(green-blue)<1e-6);
    // Chroma filter reduces alternating colour at nearly equal luma without
    // flattening the luma ramp. Alpha must stay intact.
    std::vector<uint8_t> colour(32*32*4,255);
    for (int y=0;y<32;++y) for (int x=0;x<32;++x) {
        auto* q=colour.data()+4*(y*32+x);
        q[0]=uint8_t(80+x*3+(x%2?12:-12));
        q[1]=uint8_t(80+x*3-(x%2?6:-6)); q[2]=uint8_t(80+x*3);
    }
    const auto before=colour;
    m55::chromaDenoise(colour.data(),32,32);
    float oldChroma=0,newChroma=0;
    for (int y=2;y<30;++y) for (int x=2;x<30;++x) {
        const int k=4*(y*32+x);
        auto Y=[](const uint8_t* q) { return .299f*q[0]+.587f*q[1]+.114f*q[2]; };
        assert(std::abs(Y(colour.data()+k)-Y(before.data()+k))<1.1f);
        assert(colour[k+3]==255);
        oldChroma+=std::abs(int(before[k])-before[k+2]);
        newChroma+=std::abs(int(colour[k])-colour[k+2]);
    }
    assert(newChroma<oldChroma*.5f);
    // Metadata path through real JNI merge with two constant frames and four CFA pairs.
    Bins profiles;
    profiles.count=16;
    for (int i=0;i<16;i+=2) { profiles.data[i]=.001f; profiles.data[i+1]=.00001f; }
    auto calibrated=begin(w,2);
    assert(add(calibrated,in,w*2)==1 && add(calibrated,in,w*2)==2);
    assert(Java_com_m55_camera_night_NightBurstProcessor_nativeMergeAndFinish(
        &e,nullptr,calibrated,&out,&preview,1.f,1.f,1.f,JNI_TRUE,&profiles)==0);
    assert(src==dst && rgba.back()==255);
    std::vector<uint16_t> hot(32*32,120);
    hot[16*32+16]=1023;
    hot[18*32+21]=300; hot[18*32+23]=300; // preserve a supported small feature
    Buffer hotBuffer(hot.data(),hot.size()*2);
    assert(Java_com_m55_camera_night_RawCorrections_nativeHotPixels(&e,nullptr,&hotBuffer,32,32));
    assert(hot[16*32+16]==120 && hot[18*32+21]==300);
    hotBuffer.bytes=1;
    assert(!Java_com_m55_camera_night_RawCorrections_nativeHotPixels(&e,nullptr,&hotBuffer,32,32));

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
    // Highlight zebra threshold: 244 stays clear, 245 yields stripes.
    std::fill_n(luma,64,244);
    assert(analyze(8));
    assert(std::all_of(pixels,pixels+256,[](uint8_t v){return v==0;}));
    std::fill_n(luma,64,245);
    assert(analyze(8));
    assert(std::any_of(pixels,pixels+256,[](uint8_t v){return v!=0;}));
    std::puts("Night calibrated/fallback merge, demosaic, hot pixels, zebra and JNI boundary tests passed");
}
