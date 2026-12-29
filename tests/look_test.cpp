#include "look_lut.hpp"

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <vector>

using namespace m55;

namespace {

std::vector<uint16_t> buildLut(LookKind kind, int n) {
    std::vector<uint16_t> lut(size_t(n) * n * n * 3);
    for (int b = 0; b < n; ++b)
        for (int g = 0; g < n; ++g)
            for (int r = 0; r < n; ++r) {
                float out[3];
                lookFormula(kind, float(r) / (n - 1), float(g) / (n - 1), float(b) / (n - 1), out);
                const size_t idx = (size_t(r) + size_t(n) * g + size_t(n) * n * b) * 3;
                for (int ch = 0; ch < 3; ++ch)
                    lut[idx + ch] = uint16_t(std::clamp(int(out[ch] * 65535.0f + 0.5f), 0, 65535));
            }
    return lut;
}

void assertNear(float a, float b, float eps, const char* what) {
    if (!(std::fabs(a - b) <= eps)) {
        std::fprintf(stderr, "FAIL %s: %.6f vs %.6f (eps %.6f)\n", what, a, b, eps);
        assert(false);
    }
}

} // namespace

int main() {
    // Pinned reference values computed independently from the pass formulas
    // (docs/research-pass-7.md §3D), Python double precision.
    {
        float o[3];
        lookFormula(LookKind::Natural, 0.8f, 0.2f, 0.1f, o);
        assertNear(o[0], 0.817343f, 2e-6f, "natural r");
        assertNear(o[1], 0.188836f, 2e-6f, "natural g");
        assertNear(o[2], 0.090690f, 2e-6f, "natural b");
        lookFormula(LookKind::Vivid, 0.1f, 0.4f, 0.9f, o);
        assertNear(o[0], 0.079234f, 2e-6f, "vivid r");
        assertNear(o[1], 0.389682f, 2e-6f, "vivid g");
        assertNear(o[2], 0.930328f, 2e-6f, "vivid b");
        lookFormula(LookKind::FilmWarm, 0.8f, 0.2f, 0.1f, o);
        assertNear(o[0], 0.761689f, 2e-6f, "film r");
        assertNear(o[1], 0.203134f, 2e-6f, "film g");
        assertNear(o[2], 0.111206f, 2e-6f, "film b");
        lookFormula(LookKind::FilmWarm, 0.5f, 0.5f, 0.5f, o);
        assertNear(o[0], 0.504797f, 2e-6f, "film grey r");
        assertNear(o[1], 0.502797f, 2e-6f, "film grey g");
        assertNear(o[2], 0.492797f, 2e-6f, "film grey b");
        lookFormula(LookKind::Mono, 1.0f, 0.0f, 0.0f, o);
        assertNear(o[0], 0.368193f, 2e-6f, "mono r");
        assert(o[0] == o[1] && o[1] == o[2]);
        // Neutral pixels stay neutral under Natural/Vivid (d = 0 branch):
        // S(0.5, a) = 0.5 exactly for both a values.
        for (float gval : {0.0f, 0.25f, 0.5f, 0.75f, 1.0f}) {
            lookFormula(LookKind::Natural, gval, gval, gval, o);
            assert(o[0] == o[1] && o[1] == o[2]);
        }
    }

    const int n = 33;
    const LookKind kinds[] = {LookKind::Natural, LookKind::Vivid, LookKind::FilmWarm, LookKind::Mono};

    // Identity LUT is exact through the interpolator, with and without dither
    // disabled (dither-on identity may move a byte by at most the dither).
    {
        const auto identity = buildLut(LookKind::Identity, n);
        constexpr int w = 37, h = 23, stride = w * 4 + 4;
        std::vector<uint8_t> px(size_t(stride) * h);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                uint8_t* p = px.data() + y * stride + x * 4;
                p[0] = uint8_t((x * 37 + y * 11) % 256);
                p[1] = uint8_t((x * 13 + y * 71) % 256);
                p[2] = uint8_t((x * 91 + y * 5) % 256);
                p[3] = uint8_t(200);
            }
        const auto orig = px;
        assert(applyLookRgba(px.data(), w, h, stride, identity.data(), n, false));
        assert(px == orig); // bit-exact: Original stays byte-identical
        assert(applyLookRgba(px.data(), w, h, stride, identity.data(), n, true));
        for (size_t i = 0; i < px.size(); ++i) {
            if (i % 4 == 3 || (int(i) % stride) >= w * 4) { assert(px[i] == orig[i]); continue; }
            assert(std::abs(int(px[i]) - int(orig[i])) <= 1);
        }
    }

    for (LookKind kind : kinds) {
        const auto lut = buildLut(kind, n);
        // Direct-formula invariants over a coarse RGB cube: finite, in gamut.
        for (int ri = 0; ri <= 16; ++ri)
            for (int gi = 0; gi <= 16; ++gi)
                for (int bi = 0; bi <= 16; ++bi) {
                    float o[3];
                    lookFormula(kind, ri / 16.0f, gi / 16.0f, bi / 16.0f, o);
                    for (int ch = 0; ch < 3; ++ch) {
                        assert(std::isfinite(o[ch]));
                        assert(o[ch] >= 0.0f && o[ch] <= 1.0f);
                    }
                    if (kind == LookKind::Mono) assert(o[0] == o[1] && o[1] == o[2]);
                }
        // Grey ramp monotone (each channel non-decreasing along neutral grey).
        float prev[3] = {-1.0f, -1.0f, -1.0f};
        for (int i = 0; i <= 256; ++i) {
            float o[3];
            const float g = i / 256.0f;
            lookFormula(kind, g, g, g, o);
            for (int ch = 0; ch < 3; ++ch) assert(o[ch] >= prev[ch] - 1e-7f);
            for (int ch = 0; ch < 3; ++ch) prev[ch] = o[ch];
        }
        // Tetrahedral interpolation vs direct formula: 99.9th percentile
        // error <= 2.0 code values over a pseudo-random sample set.
        std::vector<float> errors;
        errors.reserve(20000);
        uint32_t state = 0x1234567u;
        auto rnd = [&]() {
            state = state * 1664525u + 1013904223u;
            return float((state >> 8) & 0xFFFFFF) / 16777216.0f;
        };
        for (int i = 0; i < 20000; ++i) {
            const float r = rnd(), g = rnd(), b = rnd();
            float direct[3], interp[3];
            lookFormula(kind, r, g, b, direct);
            lookSample(lut.data(), n, r, g, b, interp);
            for (int ch = 0; ch < 3; ++ch) {
                assert(std::isfinite(interp[ch]) && interp[ch] >= 0.0f && interp[ch] <= 1.0f);
                errors.push_back(std::fabs(interp[ch] - direct[ch]) * 255.0f);
            }
        }
        std::sort(errors.begin(), errors.end());
        const float p999 = errors[size_t(errors.size() * 0.999)];
        std::fprintf(stderr, "look %d interp p99.9 err %.3f codes (max %.3f)\n",
                     int(kind), p999, errors.back());
        assert(p999 <= 2.0f);
        // Grey-ramp step through the LUT (pre-dither rounding): adjacent
        // 8-bit grey steps move by at most 2 code values.
        int prevByte[3] = {-100, -100, -100};
        for (int i = 0; i <= 255; ++i) {
            float o[3];
            const float g = i / 255.0f;
            lookSample(lut.data(), n, g, g, g, o);
            for (int ch = 0; ch < 3; ++ch) {
                const int v = int(o[ch] * 255.0f + 0.5f);
                if (prevByte[ch] >= 0) assert(std::abs(v - prevByte[ch]) <= 2);
                prevByte[ch] = v;
            }
        }
        // In-place RGBA application: alpha and stride padding untouched,
        // output matches direct formula within interpolation+dither bounds.
        constexpr int w = 64, h = 48, stride = w * 4 + 8;
        std::vector<uint8_t> px(size_t(stride) * h, 0xAB);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                uint8_t* p = px.data() + y * stride + x * 4;
                p[0] = uint8_t((x * 4 + y) % 256);
                p[1] = uint8_t((x + y * 5) % 256);
                p[2] = uint8_t((x * x + y * y) % 256);
                p[3] = 77;
            }
        const auto orig = px;
        assert(applyLookRgba(px.data(), w, h, stride, lut.data(), n, true));
        int maxErr = 0;
        for (int y = 0; y < h; ++y)
            for (int x = w * 4; x < stride; ++x) assert(px[y * stride + x] == 0xAB);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                const uint8_t* p = px.data() + y * stride + x * 4;
                const uint8_t* q = orig.data() + y * stride + x * 4;
                assert(p[3] == 77);
                float direct[3];
                lookFormula(kind, q[0] / 255.0f, q[1] / 255.0f, q[2] / 255.0f, direct);
                for (int ch = 0; ch < 3; ++ch)
                    maxErr = std::max(maxErr, std::abs(int(p[ch]) - int(direct[ch] * 255.0f + 0.5f)));
            }
        std::fprintf(stderr, "look %d in-place max err vs direct: %d codes\n", int(kind), maxErr);
        assert(maxErr <= 3); // 2.0 interp budget + <=0.5 LSB dither + rounding
    }

    // Invalid arguments are rejected without touching memory.
    {
        const auto lut = buildLut(LookKind::Natural, n);
        uint8_t buf[64] = {};
        assert(!applyLookRgba(nullptr, 4, 4, 16, lut.data(), n, true));
        assert(!applyLookRgba(buf, 4, 4, 15, lut.data(), n, true));
        assert(!applyLookRgba(buf, 4, 4, 16, lut.data(), 1, true));
        assert(!applyLookRgba(buf, 4, 4, 16, lut.data(), 66, true));
        assert(!applyLookRgba(buf, 4, 4, 16, nullptr, n, true));
        for (uint8_t v : buf) assert(v == 0);
    }

    std::fprintf(stderr, "look_test OK\n");
    return 0;
}
