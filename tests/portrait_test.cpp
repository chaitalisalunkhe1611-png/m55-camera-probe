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
    // ------------------------------------------------------------------
    // Pass-4: RGB guided-filter matte quality (docs/research-pass-4.md §2.3).
    // ------------------------------------------------------------------
    {
        // Equal-luma colour boundary: subject (85, 62, 45) vs background
        // (55, 75, 40) both luma ~65-67, channel deltas 13-30 (the dark-hair /
        // dark-jacket regime where a luma+range joint bilateral mixes).
        constexpr int qw = 96, qh = 64;
        std::vector<uint8_t> work(size_t(qw)*qh*4);
        std::vector<uint8_t> matte(size_t(qw)*qh), base(size_t(qw)*qh);
        for (int y = 0; y < qh; ++y) for (int x = 0; x < qw; ++x) {
            uint8_t* p = work.data() + (size_t(y)*qw + x)*4;
            if (x < qw/2) { p[0] = 85; p[1] = 62; p[2] = 45; }
            else          { p[0] = 55; p[1] = 75; p[2] = 40; }
            // Soft confidence ramp like ML Kit delivers across a person
            // edge (not a flat band: a flat band has no gradient for any
            // edge-aware filter to lock onto the colour boundary).
            const int d = x - qw/2;
            const int a = d <= -7 ? 255 : d >= 7 ? 0 : int(127.5f - d*18.25f + 0.5f);
            matte[size_t(y)*qw + x] = uint8_t(a);
            base[size_t(y)*qw + x] = uint8_t(a);
        }
        m55::guidedMatte(work.data(), qw, qh, matte.data(), 8, 1e-3f);
        // Test-local joint bilateral baseline = the pass-3 feather weighting.
        std::vector<uint8_t> out = base;
        for (int y = 0; y < qh; ++y) for (int x = 0; x < qw; ++x) {
            const size_t i = size_t(y)*qw + x;
            if (base[i] <= 5 || base[i] >= 250) continue;
            const uint8_t* pp = work.data() + i*4;
            const int guide = (77*pp[0] + 150*pp[1] + 29*pp[2]) >> 8;
            int value = 0, weight = 0;
            for (int j = std::max(0, y-2); j <= std::min(y+2, qh-1); ++j)
                for (int k = std::max(0, x-2); k <= std::min(x+2, qw-1); ++k) {
                    const size_t i2 = size_t(j)*qw + k;
                    const uint8_t* q = work.data() + i2*4;
                    const int gl = (77*q[0] + 150*q[1] + 29*q[2]) >> 8;
                    const int wgt = (3-std::abs(j-y)) * (3-std::abs(k-x)) *
                        std::max(0, 64-std::max({std::abs(guide-gl), std::abs(int(pp[0])-q[0]),
                            std::abs(int(pp[1])-q[1]), std::abs(int(pp[2])-q[2])}));
                    value += wgt * base[i2];
                    weight += wgt;
                }
            out[i] = uint8_t(value/weight);
        }
        // Wrong-side alpha in the immediate halo zone (0-3 px past the true
        // colour edge) - where subject-colour bleed is actually visible.
        auto bleed = [&](const std::vector<uint8_t>& m) {
            double s = 0;
            for (int y = 0; y < qh; ++y) for (int x = qw/2; x < qw/2 + 4; ++x)
                s += m[size_t(y)*qw + x];
            return s;
        };
        std::printf("Equal-luma edge bleed (alpha on bg side): guided %.0f vs bilateral baseline %.0f\n",
                    bleed(matte), bleed(out));
        for (int d = -2; d <= 9; ++d) {
            double g = 0, b = 0;
            for (int y = 0; y < qh; ++y) { g += matte[size_t(y)*qw + qw/2 + d]; b += out[size_t(y)*qw + qw/2 + d]; }
            std::printf("  d=%+2d  guided %3.0f  bilateral %3.0f\n", d, g/qh, b/qh);
        }
        assert(bleed(matte) <= bleed(out)*0.85); // measurably better than the bilateral
        assert(bleed(matte) <= 18500.0); // pass-5 pin: shipped guided quality (17984)
        double prior = 0;
        for (int y = 0; y < qh; ++y) for (int x = qw/2; x < qw/2 + 4; ++x)
            prior += base[size_t(y)*qw + x];
        assert(bleed(matte) <= prior*0.8); // and reduces the trimap prior's own bleed
    }
    {
        // Hair-strand retention: thin diagonal strands in the ground-truth
        // matte must survive the refinement (IoU + MAE against ground truth).
        constexpr int qw = 96, qh = 64;
        std::vector<uint8_t> work(size_t(qw)*qh*4), gt(size_t(qw)*qh), matte(size_t(qw)*qh);
        for (int y = 0; y < qh; ++y) for (int x = 0; x < qw; ++x) {
            uint8_t* p = work.data() + (size_t(y)*qw + x)*4;
            const bool body = x >= 20 && x < 52 && y >= 8 && y < qh-8;
            const bool strand = ((x + y*2) % 17 == 0) && x >= 52 && x < 80 && y >= 12 && y < qh-12;
            const bool fg = body || strand;
            gt[size_t(y)*qw + x] = fg ? 255 : 0;
            p[0] = fg ? 120 : 60; p[1] = fg ? 90 : 80; p[2] = fg ? 70 : 110; p[3] = 255;
        }
        for (int y = 0; y < qh; ++y) for (int x = 0; x < qw; ++x) {
            // Coarse trimap as ML Kit delivers it: confident deep inside or
            // far outside, uncertain within 2 px of any GT boundary.
            bool nearEdge = false;
            for (int j = -2; j <= 2 && !nearEdge; ++j) for (int i = -2; i <= 2; ++i) {
                const int yy = y+j, xx = x+i;
                if (yy >= 0 && yy < qh && xx >= 0 && xx < qw &&
                    gt[yy*qw+xx] != gt[size_t(y)*qw + x]) { nearEdge = true; break; }
            }
            matte[size_t(y)*qw + x] = nearEdge ? 128 : gt[size_t(y)*qw + x];
        }
        m55::guidedMatte(work.data(), qw, qh, matte.data(), 8, 1e-3f);
        double mae = 0; int inter = 0, uni = 0;
        for (size_t i = 0; i < matte.size(); ++i) {
            mae += std::abs(int(matte[i]) - int(gt[i]));
            const bool a = matte[i] >= 128, b = gt[i] >= 128;
            inter += a && b; uni += a || b;
        }
        mae /= matte.size();
        const double iou = uni ? double(inter)/uni : 1.0;
        std::printf("Hair strands: IoU %.3f, matte MAE %.2f\n", iou, mae);
        assert(iou >= 0.9);
        assert(mae <= 24.0);
        // Pass-5 regression pins (docs/research-pass-5.md §2.3): the guided
        // settings (r=8, eps=1e-3 quarter-res) are intentionally NOT retuned
        // this pass — a radius/eps sweep only won on this 96x64 domain, ~10x
        // below the production quarter-res size, so shipping it would be
        // scale extrapolation. Pin the shipped quality so future retunes must
        // beat these numbers explicitly (current: IoU 0.976, MAE 16.91).
        assert(iou >= 0.97);
        assert(mae <= 17.5);
    }
    {
        // Specular highlight retention through the full pipeline: a bright
        // spot on the subject must not be dulled by the matte refinement.
        constexpr int iw = 160, ih = 120, st = iw*4;
        std::vector<uint8_t> img(size_t(st)*ih, 0);
        std::vector<float> mk(32*24, 0.f);
        for (int y = 0; y < ih; ++y) for (int x = 0; x < iw; ++x) {
            uint8_t* p = img.data() + y*st + 4*x;
            const bool fg = x < iw/2;
            p[0] = fg ? 120 : 60; p[1] = fg ? 90 : 80; p[2] = fg ? 70 : 110; p[3] = 255;
            if (fg && x >= 30 && x < 38 && y >= 56 && y < 64) { p[0] = p[1] = p[2] = 255; }
        }
        for (int y = 0; y < 24; ++y) for (int x = 0; x < 16; ++x) mk[y*32+x] = 1.f;
        assert(portrait(img.data(), iw, ih, st, mk.data(), 32, 24, 1.4f) == Rendered);
        int peak = 0;
        for (int y = 54; y < 66; ++y) for (int x = 28; x < 40; ++x)
            peak = std::max({peak, int(img[y*st+4*x]), int(img[y*st+4*x+1]), int(img[y*st+4*x+2])});
        std::printf("Specular highlight peak after render: %d\n", peak);
        assert(peak >= 235);
    }
    {
        // Cat's-eye approximation: background falls off toward the corners at
        // f/1.4 (2-8%) and not at all at f/8.
        constexpr int iw = 160, ih = 120, st = iw*4;
        std::vector<uint8_t> img(size_t(st)*ih, 0), img8(size_t(st)*ih, 0);
        std::vector<float> mk(32*24, 0.f);
        for (int y = 0; y < ih; ++y) for (int x = 0; x < iw; ++x) {
            for (uint8_t* p : {&img[y*st+4*x], &img8[y*st+4*x]}) {
                p[0] = 120; p[1] = 120; p[2] = 120; p[3] = 255;
            }
        }
        for (int y = 0; y < 24; ++y) for (int x = 0; x < 16; ++x) mk[y*32+x] = 1.f;
        assert(portrait(img.data(), iw, ih, st, mk.data(), 32, 24, 1.4f) == Rendered);
        assert(portrait(img8.data(), iw, ih, st, mk.data(), 32, 24, 8.f) == Rendered);
        auto avg = [&](const std::vector<uint8_t>& im, int x0, int x1, int y0, int y1) {
            double s = 0; int n = 0;
            for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) { s += im[y*st+4*x]; ++n; }
            return s/n;
        };
        const double c = avg(img, 100, 140, 50, 70);      // background mid-field
        const double k = avg(img, 142, 158, 2, 14);       // background top-right corner
        const double c8 = avg(img8, 100, 140, 50, 70);
        const double k8 = avg(img8, 142, 158, 2, 14);
        std::printf("Corner falloff f/1.4: %.3f (centre %.1f, corner %.1f); f/8: %.3f\n",
                    k/c, c, k, k8/c8);
        assert(k/c <= 0.98 && k/c >= 0.90);
        assert(std::abs(k8/c8 - 1.0) < 0.02);
    }
    std::vector<uint8_t> full(4080*3060*4, 70);
    const auto start = std::chrono::steady_clock::now();
    assert(portrait(full.data(), 3060, 4080, 3060*4, mask.data(), 64, 48, 1.4f) == Rendered);
    const auto end = std::chrono::steady_clock::now();
    std::printf("Portrait tests passed; synthetic 12.5 MP host kernel %.1f ms (not phone timing)\n",
                std::chrono::duration<double, std::milli>(end-start).count());
}
