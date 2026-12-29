#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace m55 {

// Pass-7 colour looks (docs/research-pass-7.md §3D). The shipping LUT is
// generated at runtime by the Kotlin `LookLut` generator from these exact
// formulas and applied here with tetrahedral interpolation. This header is
// the interpolation engine plus the reference formulas the host tests use to
// build LUTs and score interpolation error. Scalar only: NEON is optional
// per the pass brief and is not claimed.
enum class LookKind { Natural = 0, Vivid = 1, FilmWarm = 2, Mono = 3, Identity = 4 };

inline float lookCurveS(float x, float a) noexcept {
    constexpr float kTwoPi = 6.2831853071795864769f;
    return x - a * std::sin(kTwoPi * x) / kTwoPi;
}

inline float clamp01(float v) noexcept { return std::clamp(v, 0.0f, 1.0f); }

// Reference formula evaluation. Input c is sRGB-encoded RGB in [0,1];
// output is sRGB-encoded RGB in [0,1]. L = Rec.709 luma coefficients.
inline void lookFormula(LookKind kind, float r, float g, float b, float out[3]) noexcept {
    constexpr float kLr = 0.2126f, kLg = 0.7152f, kLb = 0.0722f;
    const float c[3] = {clamp01(r), clamp01(g), clamp01(b)};
    switch (kind) {
        case LookKind::Identity:
            out[0] = c[0]; out[1] = c[1]; out[2] = c[2];
            return;
        case LookKind::Natural:
        case LookKind::Vivid: {
            const float a = kind == LookKind::Natural ? 0.06f : 0.12f;
            const float boost = kind == LookKind::Natural ? 0.06f : 0.25f;
            float t[3];
            for (int i = 0; i < 3; ++i) t[i] = lookCurveS(c[i], a);
            const float y = t[0] * kLr + t[1] * kLg + t[2] * kLb;
            float d[3] = {t[0] - y, t[1] - y, t[2] - y};
            float k = 1.0e30f;
            for (int i = 0; i < 3; ++i) {
                if (d[i] > 1e-12f) k = std::min(k, (1.0f - y) / d[i]);
                else if (d[i] < -1e-12f) k = std::min(k, y / -d[i]);
            }
            if (!(k < 1.0e29f)) k = 1.0f;
            k = std::max(1.0f, k);
            const float f = 1.0f + boost * (1.0f - 1.0f / k);
            for (int i = 0; i < 3; ++i) out[i] = clamp01(y + d[i] * f);
            return;
        }
        case LookKind::FilmWarm: {
            const float y0 = c[0] * kLr + c[1] * kLg + c[2] * kLb;
            const float y = 0.02f + 0.965f * lookCurveS(y0, 0.10f);
            const float t = y0 * y0 * (3.0f - 2.0f * y0);
            const float e = 4.0f * y0 * (1.0f - y0);
            constexpr float kA[3] = {-0.012f, 0.002f, 0.016f};
            constexpr float kB[3] = {0.022f, 0.004f, -0.030f};
            float tint[3];
            for (int i = 0; i < 3; ++i) tint[i] = e * (kA[i] + (kB[i] - kA[i]) * t);
            const float dt = tint[0] * kLr + tint[1] * kLg + tint[2] * kLb;
            float d[3];
            for (int i = 0; i < 3; ++i) d[i] = 0.94f * (c[i] - y0) + (tint[i] - dt);
            float k = 1.0f;
            for (int i = 0; i < 3; ++i) {
                if (d[i] > 1e-12f) k = std::min(k, (1.0f - y) / d[i]);
                else if (d[i] < -1e-12f) k = std::min(k, y / -d[i]);
            }
            k = std::clamp(k, 0.0f, 1.0f);
            for (int i = 0; i < 3; ++i) out[i] = clamp01(y + k * d[i]);
            return;
        }
        case LookKind::Mono: {
            const float m = 0.40f * c[0] + 0.50f * c[1] + 0.10f * c[2];
            const float v = clamp01(lookCurveS(m, 0.34f));
            out[0] = out[1] = out[2] = v;
            return;
        }
    }
    out[0] = out[1] = out[2] = 0.0f;
}

// Tetrahedral interpolation over a packed RGB LUT (red fastest:
// index = r + n*g + n*n*b, three uint16 channels per node, 0..65535).
// Input in [0,1]; output clamped to [0,1] floats.
inline void lookSample(const uint16_t* lut, int n, float r, float g, float b, float out[3]) noexcept {
    const float scale = float(n - 1);
    float x = clamp01(r) * scale, y = clamp01(g) * scale, z = clamp01(b) * scale;
    int ix = std::min(int(x), n - 2), iy = std::min(int(y), n - 2), iz = std::min(int(z), n - 2);
    if (ix < 0) ix = 0;
    if (iy < 0) iy = 0;
    if (iz < 0) iz = 0;
    const float fx = x - float(ix), fy = y - float(iy), fz = z - float(iz);
    const int base = (ix + iy * n + iz * n * n) * 3;
    const int dr = 3, dg = 3 * n, db = 3 * n * n;
    auto node = [&](int off, int ch) { return float(lut[base + off + ch]) * (1.0f / 65535.0f); };
    // Tetrahedron vertices chosen by the ordering of (fx, fy, fz); weights are
    // barycentric. c000 is always a vertex with weight 1-max(f).
    float wgt[4];
    int offs[4];
    offs[0] = 0;
    if (fx >= fy && fy >= fz) {
        offs[1] = dr; offs[2] = dr + dg; offs[3] = dr + dg + db;
        wgt[3] = fz; wgt[2] = fy - fz; wgt[1] = fx - fy; wgt[0] = 1.0f - fx;
    } else if (fx >= fz && fz >= fy) {
        offs[1] = dr; offs[2] = dr + db; offs[3] = dr + dg + db;
        wgt[3] = fy; wgt[2] = fz - fy; wgt[1] = fx - fz; wgt[0] = 1.0f - fx;
    } else if (fy >= fx && fx >= fz) {
        offs[1] = dg; offs[2] = dr + dg; offs[3] = dr + dg + db;
        wgt[3] = fz; wgt[2] = fx - fz; wgt[1] = fy - fx; wgt[0] = 1.0f - fy;
    } else if (fy >= fz && fz >= fx) {
        offs[1] = dg; offs[2] = dg + db; offs[3] = dr + dg + db;
        wgt[3] = fx; wgt[2] = fz - fx; wgt[1] = fy - fz; wgt[0] = 1.0f - fy;
    } else if (fz >= fx && fx >= fy) {
        offs[1] = db; offs[2] = dr + db; offs[3] = dr + dg + db;
        wgt[3] = fy; wgt[2] = fx - fy; wgt[1] = fz - fx; wgt[0] = 1.0f - fz;
    } else {
        offs[1] = db; offs[2] = dg + db; offs[3] = dr + dg + db;
        wgt[3] = fx; wgt[2] = fy - fx; wgt[1] = fz - fy; wgt[0] = 1.0f - fz;
    }
    for (int ch = 0; ch < 3; ++ch) {
        float v = 0.0f;
        for (int vtx = 0; vtx < 4; ++vtx) v += wgt[vtx] * node(offs[vtx], ch);
        out[ch] = clamp01(v);
    }
}

// Classic 8x8 Bayer ordered-dither matrix.
inline constexpr int kBayer8[8][8] = {
    {0, 32, 8, 40, 2, 34, 10, 42}, {48, 16, 56, 24, 50, 18, 58, 26},
    {12, 44, 4, 36, 14, 46, 6, 38}, {60, 28, 52, 20, 62, 30, 54, 22},
    {3, 35, 11, 43, 1, 33, 9, 41}, {51, 19, 59, 27, 49, 17, 57, 25},
    {15, 47, 7, 39, 13, 45, 5, 37}, {63, 31, 55, 23, 61, 29, 53, 21},
};

// In-place look application on opaque-or-not RGBA8888, row by row (row
// strips; no auxiliary buffer, alpha untouched). `lut` is the packed uint16
// RGB LUT. Deterministic 8x8 ordered dither of at most +/-0.5 LSB when
// `dither` is set; with dither off the mapping is exact rounding, so an
// identity LUT reproduces the input bytes bit-for-bit.
inline bool applyLookRgba(uint8_t* rgba, int w, int h, int strideBytes,
                          const uint16_t* lut, int lutSize, bool dither) noexcept {
    if (!rgba || !lut || w <= 0 || h <= 0 || strideBytes < w * 4 ||
        lutSize < 2 || lutSize > 65) return false;
    for (int y = 0; y < h; ++y) {
        uint8_t* row = rgba + y * strideBytes;
        for (int x = 0; x < w; ++x) {
            uint8_t* px = row + x * 4;
            float out[3];
            lookSample(lut, lutSize, px[0] * (1.0f / 255.0f), px[1] * (1.0f / 255.0f),
                       px[2] * (1.0f / 255.0f), out);
            const float dith = dither
                ? ((float(kBayer8[y & 7][x & 7]) + 0.5f) / 64.0f - 0.5f) : 0.0f;
            for (int ch = 0; ch < 3; ++ch) {
                const int v = int(out[ch] * 255.0f + dith + 0.5f);
                px[ch] = uint8_t(std::clamp(v, 0, 255));
            }
        }
    }
    return true;
}

} // namespace m55
