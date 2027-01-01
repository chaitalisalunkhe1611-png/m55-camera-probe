// Pass-8 host gates (docs/research-pass-8.md §8): long-exposure accumulator,
// trails blend, focus stacking, sharpness picker. Synthetic fixtures only.
#include "focus_stack.hpp"
#include "long_exposure.hpp"
#include "sharpness.hpp"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <random>
#include <string>
#include <vector>

using namespace m55;

static long hwmKb() {
    std::ifstream in("/proc/self/status");
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind("VmHWM:", 0) == 0) return std::stol(line.substr(6));
    }
    return -1;
}

static std::vector<uint8_t> packFrame(const std::vector<uint16_t>& px, int w, int h, int padBytes) {
    const int stride = w * 2 + padBytes;
    std::vector<uint8_t> buf(static_cast<size_t>(stride) * h, 0xAB);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            const uint16_t v = px[static_cast<size_t>(y) * w + x];
            std::memcpy(&buf[static_cast<size_t>(y) * stride + 2 * x], &v, 2);
        }
    return buf;
}

static void testSilkMeanAndStride() {
    const int w = 16, h = 12;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8];
    for (auto& v : noise) v = std::nan("");
    LongExposureAccumulator acc;
    assert(acc.begin(w, h, false, blacks, 1023, noise, 12.f));
    const int vals[3] = {100, 200, 300};
    for (int f = 0; f < 3; ++f) {
        std::vector<uint16_t> px(static_cast<size_t>(w) * h, static_cast<uint16_t>(vals[f]));
        auto buf = packFrame(px, w, h, 34); // odd-ish padded stride
        // Neighbours are equal so hot-pixel suppression never fires.
        assert(acc.addFrame(buf.data(), w * 2 + 34) == f + 1);
    }
    std::vector<uint16_t> mosaic(static_cast<size_t>(w) * h, 0);
    std::vector<uint8_t> rgba(static_cast<size_t>(w / 2) * (h / 2) * 4, 0);
    assert(acc.finish(mosaic.data(), rgba.data(), 1.f, 1.f, 1.f) == 3);
    for (uint16_t v : mosaic) assert(v == 200); // mean(100,200,300)=200
    printf("silk mean + padded stride OK\n");
}

static void testOverflowExact() {
    const int w = 8, h = 8;
    float blacks[4] = {0, 0, 0, 0};
    float noise[8];
    for (auto& v : noise) v = std::nan("");
    LongExposureAccumulator acc;
    assert(acc.begin(w, h, false, blacks, 65535, noise, 12.f));
    std::vector<uint16_t> px(static_cast<size_t>(w) * h, 65535);
    auto buf = packFrame(px, w, h, 0);
    for (int f = 0; f < 64; ++f) assert(acc.addFrame(buf.data(), w * 2) == f + 1);
    std::vector<uint16_t> mosaic(static_cast<size_t>(w) * h, 0);
    assert(acc.finish(mosaic.data(), nullptr, 1.f, 1.f, 1.f) == 64);
    for (uint16_t v : mosaic) assert(v == 65535); // 64*65535 fits u32, mean exact
    printf("overflow 64x65535 OK\n");
}

static void testCancelEveryFrame() {
    const int w = 16, h = 16;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8] = {0.f};
    std::vector<uint16_t> px(static_cast<size_t>(w) * h, 300);
    auto buf = packFrame(px, w, h, 0);
    std::vector<uint16_t> mosaic(static_cast<size_t>(w) * h, 0);
    for (int k = 0; k <= 8; ++k) {
        LongExposureAccumulator acc;
        assert(acc.begin(w, h, k % 2 == 0, blacks, 1023, noise, 12.f));
        for (int f = 0; f < k; ++f) assert(acc.addFrame(buf.data(), w * 2) > 0);
        acc.cancel();
        assert(acc.finish(mosaic.data(), nullptr, 1.f, 1.f, 1.f) == -1);
    }
    printf("cancel at every frame OK\n");
}

static float profileForVar300(float sigOut[8]) {
    // var ~= (S*x + O) * range^2 with x~0.2, range=959 -> 300.
    for (int i = 0; i < 4; ++i) { sigOut[i * 2] = 0.001f; sigOut[i * 2 + 1] = 0.0001f; }
    return 0.f;
}

static void testTrailsHueAndHotPixel() {
    const int w = 64, h = 48;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8];
    profileForVar300(noise);
    LongExposureAccumulator acc;
    assert(acc.begin(w, h, true, blacks, 1023, noise, 12.f));
    const int frames = 8;
    for (int f = 0; f < frames; ++f) {
        std::vector<uint16_t> px(static_cast<size_t>(w) * h, 64);
        // Moving red streak (a one-sensel dot would be indistinguishable
        // from a hot pixel and is correctly suppressed): a 12-sensel
        // segment per frame, R sites bright, G/B sites dim-red.
        const int dy = 12;
        for (int x = 8 + f * 4; x < 20 + f * 4; ++x) {
            px[static_cast<size_t>(dy + 1) * w + x] = (x & 1) ? 164 : 964; // R sites at even x
            px[static_cast<size_t>(dy) * w + x] = 164;
        }
        // One persistent hot pixel deep inside the frame.
        px[static_cast<size_t>(30) * w + 40] = 60000;
        auto buf = packFrame(px, w, h, 0);
        assert(acc.addFrame(buf.data(), w * 2) == f + 1);
    }
    std::vector<uint16_t> mosaic(static_cast<size_t>(w) * h, 0);
    std::vector<uint8_t> rgba(static_cast<size_t>(w / 2) * (h / 2) * 4, 0);
    assert(acc.finish(mosaic.data(), rgba.data(), 1.f, 1.f, 1.f) == frames);
    // First dot quad (frame 0): red site high, green/blue sites low.
    const int rVal = mosaic[static_cast<size_t>(13) * w + 8];
    const int gVal = mosaic[static_cast<size_t>(12) * w + 8];
    const int bVal = mosaic[static_cast<size_t>(12) * w + 9];
    printf("trails dot R=%d G=%d B=%d\n", rVal, gVal, bVal);
    assert(rVal > 600);
    assert(gVal < 300 && bVal < 300);
    const int hot = mosaic[static_cast<size_t>(30) * w + 40];
    printf("trails hot sensel=%d\n", hot);
    assert(hot < 400); // suppressed before peak selection
    printf("trails hue + hot pixel OK\n");
}

static void testTrailsStaticNoiseNotRaised() {
    const int w = 64, h = 48, frames = 16;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8];
    profileForVar300(noise);
    std::mt19937 rng(12345);
    std::uniform_int_distribution<int> nd(-30, 30);
    std::vector<std::vector<uint16_t>> all;
    for (int f = 0; f < frames; ++f) {
        std::vector<uint16_t> px(static_cast<size_t>(w) * h);
        for (auto& v : px) v = static_cast<uint16_t>(264 + nd(rng));
        all.push_back(px);
    }
    LongExposureAccumulator trails, silk;
    assert(trails.begin(w, h, true, blacks, 1023, noise, 12.f));
    assert(silk.begin(w, h, false, blacks, 1023, noise, 12.f));
    for (int f = 0; f < frames; ++f) {
        auto buf = packFrame(all[f], w, h, 0);
        assert(trails.addFrame(buf.data(), w * 2) > 0);
        assert(silk.addFrame(buf.data(), w * 2) > 0);
    }
    std::vector<uint16_t> mt(static_cast<size_t>(w) * h), ms(static_cast<size_t>(w) * h);
    assert(trails.finish(mt.data(), nullptr, 1.f, 1.f, 1.f) == frames);
    assert(silk.finish(ms.data(), nullptr, 1.f, 1.f, 1.f) == frames);
    double bias = 0.0;
    for (size_t i = 0; i < mt.size(); ++i) bias += double(mt[i]) - double(ms[i]);
    bias /= double(mt.size());
    const double sigma = 17.3; // uniform(-30,30) std
    printf("trails static bias=%.3f DN (limit %.3f)\n", bias, 0.25 * sigma);
    assert(bias <= 0.25 * sigma);
    printf("trails static noise OK\n");
}

static void testAccumulatorRssFrameCountIndependent() {
    const int w = 4080, h = 3072;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8] = {0.f};
    std::vector<uint16_t> px(static_cast<size_t>(w) * h, 500);
    // Pack once with a padded stride and reuse for every frame.
    const int stride = w * 2 + 128;
    std::vector<uint8_t> buf(static_cast<size_t>(stride) * h);
    for (int y = 0; y < h; ++y)
        std::memcpy(&buf[static_cast<size_t>(y) * stride], &px[static_cast<size_t>(y) * w], w * 2);
    auto run = [&](int frames) {
        const long before = hwmKb();
        LongExposureAccumulator acc;
        assert(acc.begin(w, h, true, blacks, 1023, noise, 12.f)); // trails = worst case
        const size_t held = acc.bytesHeld();
        for (int f = 0; f < frames; ++f) assert(acc.addFrame(buf.data(), stride) > 0);
        acc.cancel();
        const long after = hwmKb();
        printf("rss run frames=%d held=%.1f MiB hwmDelta=%.1f MiB\n", frames,
               held / 1048576.0, (after - before) / 1024.0);
        return after - before;
    };
    const long d8 = run(8);
    const long d64 = run(64);
    printf("rss deltas KB: 8f=%ld 64f=%ld\n", d8, d64);
    // Second run may reuse freed pages (delta ~0); the invariant that
    // matters: 64-frame growth never exceeds the 8-frame growth by >2 MiB.
    assert(d64 <= d8 + 2 * 1024);
    assert(d8 <= 180 * 1024);
}

// ---- stacking helpers -------------------------------------------------
static void makeSharpScene(int w, int h, std::vector<uint8_t>& rgba) {
    rgba.assign(static_cast<size_t>(w) * h * 4, 0);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const double fx = x * 0.21, fy = y * 0.23;
        const int block = (((x / 8) + (y / 8)) & 1) ? 26 : -26;
        // Detailed luma (incl. block texture that blur destroys) plus
        // smooth, band-limited chroma tints -- matching what a real
        // 4:2:0 JPEG frame actually carries. (Full-res chroma detail
        // would be lost by the specified half-res chroma path by design.)
        const int lum = int(128 + 55 * std::sin(fx) * std::cos(fy * 1.3)) + block;
        const int r = lum + int(28 * std::sin(x * 0.031) + 10 * std::cos(y * 0.027));
        const int g = lum + int(20 * std::sin((x + y) * 0.021 + 1.0));
        const int b = lum + int(28 * std::cos(y * 0.035 + 0.5) + 8 * std::sin(x * 0.019));
        uint8_t* p = &rgba[(static_cast<size_t>(y) * w + x) * 4];
        p[0] = static_cast<uint8_t>(std::clamp(r, 0, 255));
        p[1] = static_cast<uint8_t>(std::clamp(g, 0, 255));
        p[2] = static_cast<uint8_t>(std::clamp(b, 0, 255));
        p[3] = 255;
    }
}

static void blurRgba(const std::vector<uint8_t>& src, int w, int h, int radius,
                     std::vector<uint8_t>& dst) {
    dst.assign(src.size(), 0);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        int sr = 0, sg = 0, sb = 0, n = 0;
        for (int dy = -radius; dy <= radius; ++dy) for (int dx = -radius; dx <= radius; ++dx) {
            const int xx = std::clamp(x + dx, 0, w - 1), yy = std::clamp(y + dy, 0, h - 1);
            const uint8_t* p = &src[(static_cast<size_t>(yy) * w + xx) * 4];
            sr += p[0]; sg += p[1]; sb += p[2]; ++n;
        }
        uint8_t* p = &dst[(static_cast<size_t>(y) * w + x) * 4];
        p[0] = static_cast<uint8_t>(sr / n); p[1] = static_cast<uint8_t>(sg / n);
        p[2] = static_cast<uint8_t>(sb / n); p[3] = 255;
    }
}

static double rmseRgb(const uint8_t* a, const uint8_t* b, size_t pixels) {
    double s = 0.0;
    for (size_t i = 0; i < pixels * 4; i += 4)
        for (int c = 0; c < 3; ++c) { const double d = double(a[i + c]) - double(b[i + c]); s += d * d; }
    return std::sqrt(s / double(pixels * 3));
}

static void testPyramidExactReconstruction() {
    const int w = 62, h = 46; // odd-ish dims exercise edge clamping
    std::vector<uint8_t> luma(static_cast<size_t>(w) * h);
    std::mt19937 rng(7);
    for (auto& v : luma) v = static_cast<uint8_t>(rng() & 0xFF);
    Pyramid p;
    buildPyramidFromLuma(luma.data(), w, h, p);
    std::vector<int16_t> g = p.base;
    int gw = p.dims[5][0], gh = p.dims[5][1];
    std::vector<int16_t> up;
    for (int level = 4; level >= 0; --level) {
        const int dw = p.dims[level][0], dh = p.dims[level][1];
        up.assign(static_cast<size_t>(dw) * dh, 0);
        upsampleI16(g.data(), gw, gh, up.data(), dw, dh);
        g.assign(up.size(), 0);
        for (size_t i = 0; i < up.size(); ++i) g[i] = clampI16(int(p.lap[level][i]) + int(up[i]));
        gw = dw; gh = dh;
    }
    for (size_t i = 0; i < luma.size(); ++i) assert(g[i] == int16_t(luma[i]));
    printf("pyramid exact reconstruction OK\n");
}

static void testStackingRmse() {
    const int w = 1024, h = 768;
    std::vector<uint8_t> sharp, blurred;
    makeSharpScene(w, h, sharp);
    blurRgba(sharp, w, h, 3, blurred);
    // Frame A: sharp left, blurred right. Frame B: inverse.
    auto blendHalf = [&](const std::vector<uint8_t>& a, const std::vector<uint8_t>& b, bool aLeft) {
        std::vector<uint8_t> out = a;
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            const bool useB = aLeft ? (x >= w / 2) : (x < w / 2);
            if (useB) std::memcpy(&out[(static_cast<size_t>(y) * w + x) * 4],
                                  &b[(static_cast<size_t>(y) * w + x) * 4], 4);
        }
        return out;
    };
    auto frameA = blendHalf(sharp, blurred, true);
    auto frameB = blendHalf(sharp, blurred, false);
    FocusStacker st;
    assert(st.begin(w, h, 0, 2));
    assert(st.addFrame(frameA.data(), 0) == 0);
    const int rc = st.addFrame(frameB.data(), 1);
    printf("stack second frame rc=%d\n", rc);
    assert(rc == 0);
    std::vector<uint8_t> out(static_cast<size_t>(w) * h * 4);
    int ow = 0, oh = 0, clamped = 0;
    assert(st.finish(out.data(), ow, oh, clamped));
    printf("stack out %dx%d clamped=%d\n", ow, oh, clamped);
    assert(ow > w - 8 && oh > h - 8); // small conservative crop inset
    const double best = std::min(rmseRgb(frameA.data(), sharp.data(), size_t(w) * h),
                                 rmseRgb(frameB.data(), sharp.data(), size_t(w) * h));
    // Crop offset is transform-dependent; find the best alignment offset
    // (0..6 px) against ground truth for the RMSE comparison only.
    double stackedRmse = 1e100;
    for (int dy = 0; dy <= 6; ++dy) for (int dx = 0; dx <= 6; ++dx) {
        if (dx + ow > w || dy + oh > h) continue;
        double s2 = 0.0;
        for (int y = 0; y < oh; ++y) for (int x = 0; x < ow; ++x) {
            const uint8_t* o = &out[(static_cast<size_t>(y) * ow + x) * 4];
            const uint8_t* g = &sharp[(static_cast<size_t>(y + dy) * w + x + dx) * 4];
            for (int c = 0; c < 3; ++c) { const double d = double(o[c]) - double(g[c]); s2 += d * d; }
        }
        stackedRmse = std::min(stackedRmse, std::sqrt(s2 / (double(ow) * double(oh) * 3.0)));
    }
    printf("stack RMSE stacked=%.3f bestSingle=%.3f\n", stackedRmse, best);
    assert(stackedRmse < 0.5 * best);
    printf("stacking RMSE OK\n");
}

static void testRegistrationRecoveryAndFallback() {
    const int w = 512, h = 384;
    std::vector<uint8_t> src(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x)
        src[static_cast<size_t>(y) * w + x] = static_cast<uint8_t>(
            128 + 60 * std::sin(x * 0.09) * std::cos(y * 0.11) + 25 * std::sin((x + y) * 0.05));
    StackTransform truth;
    truth.scale = 1.02f; truth.tx = 0.010f; truth.ty = -0.008f;
    // Generate cur(q) = ref(p) with q = c + k*(p-c) + t*(size-1).
    std::vector<uint8_t> cur(static_cast<size_t>(w) * h);
    const float cx = (w - 1) * 0.5f, cy = (h - 1) * 0.5f;
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const float px = cx + (x - cx - truth.tx * (w - 1)) / truth.scale;
        const float py = cy + (y - cy - truth.ty * (h - 1)) / truth.scale;
        cur[static_cast<size_t>(y) * w + x] = static_cast<uint8_t>(std::lround(
            sampleBilinearU8(src.data(), w, h, px, py)));
    }
    StackTransform est = estimateRegistration(src.data(), cur.data(), w, h);
    printf("registration est k=%.4f tx=%.5f ty=%.5f res=%.2f ok=%d\n",
           est.scale, est.tx, est.ty, est.residual, int(est.ok));
    assert(est.ok);
    auto mapCur = [&](float px, float py, const StackTransform& t) {
        return std::pair<float, float>{cx + t.scale * (px - cx) + t.tx * (w - 1),
                                       cy + t.scale * (py - cy) + t.ty * (h - 1)};
    };
    const float corners[4][2] = {{0, 0}, {float(w - 1), 0}, {0, float(h - 1)}, {float(w - 1), float(h - 1)}};
    float maxErr = 0.f;
    for (auto& c : corners) {
        auto a = mapCur(c[0], c[1], truth);
        auto b = mapCur(c[0], c[1], est);
        maxErr = std::max(maxErr, std::hypot(a.first - b.first, a.second - b.second));
    }
    printf("registration corner error=%.2f px\n", maxErr);
    assert(maxErr <= 1.0f);
    // Unrelated noise must be rejected.
    std::vector<uint8_t> noise(static_cast<size_t>(w) * h);
    std::mt19937 rng(99);
    for (auto& v : noise) v = static_cast<uint8_t>(rng() & 0xFF);
    StackTransform bad = estimateRegistration(src.data(), noise.data(), w, h);
    printf("bad registration residual=%.2f ok=%d\n", bad.residual, int(bad.ok));
    assert(!bad.ok);
    printf("registration recovery + fallback OK\n");
}

static void testStackingRssFullSize() {
    const int w = 4080, h = 3060;
    std::vector<uint8_t> sharp;
    makeSharpScene(w, h, sharp);
    std::vector<uint8_t> blurred;
    blurRgba(sharp, w, h, 1, blurred);
    const long before = hwmKb();
    FocusStacker st;
    assert(st.begin(w, h, 4, 10));
    assert(st.addFrame(sharp.data(), 4) == 0);
    for (int i = 0; i < 9; ++i) {
        const int rc = st.addFrame(i % 2 ? sharp.data() : blurred.data(), i < 4 ? i : i + 1);
        assert(rc == 0);
    }
    std::vector<uint8_t> out(static_cast<size_t>(w) * h * 4);
    int ow = 0, oh = 0, clamped = 0;
    assert(st.finish(out.data(), ow, oh, clamped));
    const long after = hwmKb();
    printf("stack full-size RSS hwmDelta=%.1f MiB out=%dx%d\n", (after - before) / 1024.0, ow, oh);
    assert(after - before <= 180 * 1024);
    printf("stacking RSS OK\n");
}

static void testPickerRanking() {
    const int w = 256, h = 192;
    std::vector<uint8_t> sharp, blurred;
    makeSharpScene(w, h, sharp);
    blurRgba(sharp, w, h, 2, blurred);
    auto lumaOf = [&](const std::vector<uint8_t>& rgba, double gain) {
        std::vector<uint8_t> l(static_cast<size_t>(w) * h);
        for (size_t i = 0; i < l.size(); ++i) {
            const double v = (77 * rgba[i * 4] + 150 * rgba[i * 4 + 1] + 29 * rgba[i * 4 + 2]) / 256.0 * gain;
            l[i] = static_cast<uint8_t>(std::clamp(v, 0.0, 255.0));
        }
        return l;
    };
    for (double gain : {0.35, 0.7, 1.4}) {
        auto ls = lumaOf(sharp, gain);
        auto lb = lumaOf(blurred, gain);
        const float ss = sharpnessScore(ls.data(), w, h, w / 4, h / 4, 3 * w / 4, 3 * h / 4);
        const float sb = sharpnessScore(lb.data(), w, h, w / 4, h / 4, 3 * w / 4, 3 * h / 4);
        printf("picker gain=%.2f sharp=%.5f blurred=%.5f\n", gain, ss, sb);
        assert(ss > sb);
    }
    printf("picker ranking OK\n");
}

static void testOddGeometryTails() {
    const int w = 5, h = 5;
    float blacks[4] = {10, 20, 30, 40};
    float noise[8] = {0};
    std::vector<uint16_t> px(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const int ch = (y & 1) * 2 + (x & 1);
        px[static_cast<size_t>(y) * w + x] = uint16_t(int(blacks[ch]) + 100);
    }
    auto buf = packFrame(px, w, h, 0);
    for (bool trails : {false, true}) {
        LongExposureAccumulator acc;
        assert(acc.begin(w, h, trails, blacks, 1023, noise, 12.f));
        assert(acc.addFrame(buf.data(), w * 2) == 1);
        std::vector<uint16_t> mosaic(px.size());
        assert(acc.finish(mosaic.data(), nullptr, 1.f, 1.f, 1.f) == 1);
        for (size_t i = 0; i < px.size(); ++i) assert(mosaic[i] == px[i]);
    }
    printf("odd-size Silk/Trails tail channel indices OK\n");
}

static void testDynamicBlackRenderNormalization() {
    const int w = 16, h = 16;
    float blacks[4] = {0, 1000, 2000, 3000};
    float noise[8] = {0};
    LongExposureAccumulator acc;
    assert(acc.begin(w, h, false, blacks, 65535, noise, 12.f));
    std::vector<uint16_t> px(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const int ch = (y & 1) * 2 + (x & 1);
        // Equal normalized signal in every CFA channel, despite different
        // black offsets and therefore different white-minus-black ranges.
        px[static_cast<size_t>(y) * w + x] = uint16_t(
            blacks[ch] + (65535 - int(blacks[ch])) / 10);
    }
    auto buf = packFrame(px, w, h, 0);
    assert(acc.addFrame(buf.data(), w * 2) == 1);
    std::vector<uint16_t> mosaic(px.size());
    std::vector<uint8_t> rgba(static_cast<size_t>(w / 2) * (h / 2) * 4);
    assert(acc.finish(mosaic.data(), rgba.data(), 1.f, 1.f, 1.f) == 1);
    for (size_t i = 0; i < rgba.size(); i += 4) {
        assert(std::abs(int(rgba[i]) - int(rgba[i + 1])) <= 1);
        assert(std::abs(int(rgba[i]) - int(rgba[i + 2])) <= 1);
        assert(rgba[i] >= 85 && rgba[i] <= 93);
    }
    printf("dynamic-black per-channel render normalization OK\n");
}

static void testDefensiveLimitsAndReuse() {
    const int w = 8, h = 8;
    float blacks[4] = {64, 64, 64, 64};
    float noise[8] = {0.f};
    LongExposureAccumulator acc;
    assert(!acc.begin(w + 4089, h, false, blacks, 1023, noise, 12.f));
    float badBlacks[4] = {64, 64, std::numeric_limits<float>::quiet_NaN(), 64};
    assert(!acc.begin(w, h, false, badBlacks, 1023, noise, 12.f));
    assert(!acc.begin(w, h, false, blacks, 1023, noise,
                      std::numeric_limits<float>::quiet_NaN()));
    float blackAtWhite[4] = {1023, 64, 64, 64};
    assert(!acc.begin(w, h, false, blackAtWhite, 1023, noise, 12.f));
    assert(!acc.begin(w, h, false, nullptr, 2, noise, 12.f));
    assert(acc.begin(w, h, false, blacks, 1023, noise, 12.f, 2));
    std::vector<uint16_t> px(static_cast<size_t>(w) * h, 300);
    auto buf = packFrame(px, w, h, 0);
    assert(acc.addFrame(buf.data(), w * 2) == 1);
    assert(acc.addFrame(buf.data(), w * 2) == 2);
    assert(acc.addFrame(buf.data(), w * 2) == -1); // configured cap, not 4096
    acc.cancel();
    assert(acc.bytesHeld() == 0);
    assert(acc.begin(w, h, true, blacks, 1023, noise, 12.f));
    assert(acc.bytesHeld() == static_cast<size_t>(w) * h * 6);
    assert(acc.begin(w, h, false, blacks, 1023, noise, 12.f));
    assert(acc.bytesHeld() == static_cast<size_t>(w) * h * 4); // no stale peak plane

    FocusStacker stack;
    assert(!stack.begin(32, 32, -1, 2));
    assert(!stack.begin(32, 32, 2, 2));
    assert(stack.begin(32, 32, 1, 2));
    printf("defensive limits + accumulator reuse OK\n");
}

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    testSilkMeanAndStride();
    testOverflowExact();
    testCancelEveryFrame();
    testOddGeometryTails();
    testDynamicBlackRenderNormalization();
    testDefensiveLimitsAndReuse();
    testTrailsHueAndHotPixel();
    testTrailsStaticNoiseNotRaised();
    testPyramidExactReconstruction();
    testStackingRmse();
    testRegistrationRecoveryAndFallback();
    testPickerRanking();
    if (std::getenv("FLAGSHIP_FULL_RSS")) {
        testAccumulatorRssFrameCountIndependent();
        testStackingRssFullSize();
    }
    printf("ALL FLAGSHIP HOST TESTS PASSED\n");
    return 0;
}
