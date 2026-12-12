#include "portrait_filter.hpp"
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <limits>
#include <vector>

using namespace m55;
int main() {
    constexpr int w=317, h=243, stride=w*4+5;
    std::vector<float> mask(64*48);
    std::vector<uint8_t> pixels(stride*h, 255);
    for (int y=0; y<h; ++y) for (int x=0; x<w; ++x) {
        uint8_t* p = pixels.data() + y*stride + 4*x;
        p[0] = x < w/2 ? 255 : 0;
        p[1] = x < w/2 ? 0 : (x/17%2)*255;
        p[2] = 0;
    }
    auto filter = [&](std::vector<uint8_t>& p, float f) {
        return portrait(p.data(), w, h, stride, mask.data(), 64, 48, f);
    };
    const auto original = pixels;
    assert(filter(pixels, 2.8f) == NoSubject && pixels == original);
    assert(filter(pixels, .5f) == Invalid);
    assert(portrait(pixels.data(),w,h,w,mask.data(),64,48,2.f) == Invalid);
    mask[0] = std::numeric_limits<float>::quiet_NaN();
    assert(filter(pixels, 1.4f) == Invalid && pixels == original);
    for (int y=0; y<48; ++y) for (int x=0; x<32; ++x) mask[y*64+x] = 1.f;
    auto stopped = pixels;
    assert(filter(pixels, 1.4f) == Rendered && filter(stopped, 8.f) == Rendered);
    int wideVariance = 0, stoppedVariance = 0;
    for (int y=0; y<h; ++y) {
        for (int x=0; x<stride; ++x) {
            const int i = y*stride+x;
            if (x < 4*140 || x >= w*4 || x%4 == 3) assert(pixels[i] == original[i]);
            if (x > 4*180 && x < w*4 && x%4 == 0) assert(pixels[i] < 8); // no red halo
            if (x > 4*200 && x < 4*290 && x%4 == 1) {
                wideVariance += std::abs(pixels[i]-128);
                stoppedVariance += std::abs(stopped[i]-128);
            }
        }
    }
    assert(wideVariance < stoppedVariance);
    std::vector<uint8_t> full(4080*3060*4, 70);
    const auto start = std::chrono::steady_clock::now();
    assert(portrait(full.data(), 3060, 4080, 3060*4, mask.data(), 64, 48, 1.4f) == Rendered);
    const auto end = std::chrono::steady_clock::now();
    std::printf("Portrait tests passed; synthetic 12.5 MP host kernel %.1f ms (not phone timing)\n",
                std::chrono::duration<double, std::milli>(end-start).count());
}
