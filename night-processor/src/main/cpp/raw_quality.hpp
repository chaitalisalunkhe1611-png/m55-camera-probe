#pragma once
#include "parallel.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#define M55_RAW_NEON 1
#else
#define M55_RAW_NEON 0
#endif
#if !M55_RAW_NEON && defined(__SSE2__)
#include <immintrin.h>
#define M55_RAW_SSE2 1
#else
#define M55_RAW_SSE2 0
#endif

namespace m55 {
inline float noiseVariance(float dn, float black, float range, const float* pair) {
    const float x = std::clamp((dn-black)/range, 0.f, 1.f);
    return std::max(.25f, (pair[0]*x+pair[1])*range*range);
}

// Row-major 3x3 matrix mapping white-balanced sensor RGB to linear sRGB, the
// Camera2 COLOR_CORRECTION_TRANSFORM contract (CaptureRequest.java: r' = I0r +
// I1g + I2b, ...). Identity preserves the previous gains-only render.
struct ColorMatrix {
    float m[9] = {1.f, 0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 0.f, 1.f};
};

inline void applyColor(const ColorMatrix& c, float& r, float& g, float& b) {
    const float rr = c.m[0]*r + c.m[1]*g + c.m[2]*b;
    const float gg = c.m[3]*r + c.m[4]*g + c.m[5]*b;
    const float bb = c.m[6]*r + c.m[7]*g + c.m[8]*b;
    r = rr;
    g = gg;
    b = bb;
}

// STATISTICS_LENS_SHADING_MAP: cols x rows cells of [R, Geven, Godd, B] gains
// over the active array; entry (x,y) samples sensor pixel ((W-1)/(cols-1))*x,
// ((H-1)/(rows-1))*y with bilinear interpolation between cells. Gains >= 1 are
// the *remaining* correction to apply to RAW (the M55 reports
// lensShadingApplied=TRUE for processed outputs only).
struct ShadingField {
    int cols = 0;
    int rows = 0;
    int activeW = 0;
    int activeH = 0;
    std::vector<float> gains;

    bool valid() const {
        return cols >= 2 && rows >= 2 && cols <= 64 && rows <= 64 && activeW > 1 && activeH > 1 &&
               gains.size() == static_cast<size_t>(cols) * rows * 4;
    }
    void clear() { gains.clear(); cols = rows = activeW = activeH = 0; }

    // channel: 0=R, 1=Geven, 2=Godd, 3=B (Camera2 LensShadingMap order).
    float gain(float x, float y, int channel) const {
        const float u = std::clamp(x * float(cols-1) / float(activeW-1), 0.f, float(cols-1));
        const float v = std::clamp(y * float(rows-1) / float(activeH-1), 0.f, float(rows-1));
        const int x0 = int(u), y0 = int(v);
        const int x1 = std::min(x0+1, cols-1), y1 = std::min(y0+1, rows-1);
        const float fu = u-x0, fv = v-y0;
        auto at = [&](int cx, int cy) { return gains[(static_cast<size_t>(cy)*cols+cx)*4+channel]; };
        const float top = at(x0, y0)*(1.f-fu) + at(x1, y0)*fu;
        const float bot = at(x0, y1)*(1.f-fu) + at(x1, y1)*fu;
        return top*(1.f-fv) + bot*fv;
    }
};

// GBRG quad at (x, y) with even x, y: R sits at (x, y+1), B at (x+1, y), the
// greens at (x, y) and (x+1, y+1). No-op when the field is empty.
inline void applyQuadShading(const ShadingField& s, int x, int y, float& r, float& g, float& b) {
    if (s.gains.empty()) return;
    r *= s.gain(float(x), float(y+1), 0);
    g *= .5f * (s.gain(float(x), float(y), 1) + s.gain(float(x+1), float(y+1), 2));
    b *= s.gain(float(x+1), float(y), 3);
}

// Same-CFA bilinear sample of an aligned alternate frame at a sub-pixel shift.
// All four taps sit on even offsets from (x, y), so they share the output
// pixel's CFA colour and Bayer phase is never violated (the failure mode the
// IPOL 2021/336 HDR+ analysis reports for naive fractional sampling).
// varFactor is the noise-variance multiplier of the interpolation weights.
inline float sampleSubpixel(const uint16_t* img, int w, int x, int y,
                            int ox, int oy, float fx, float fy, float& varFactor) {
    const uint16_t* base = img + static_cast<size_t>(y + oy) * w + (x + ox);
    const float t00 = float(base[0]);
    const float t10 = float(base[2]);
    const float t01 = float(base[static_cast<size_t>(2) * w]);
    const float t11 = float(base[static_cast<size_t>(2) * w + 2]);
    const float top = t00 + (t10 - t00) * fx;
    const float bot = t01 + (t11 - t01) * fx;
    varFactor = ((1.f-fx)*(1.f-fx) + fx*fx) * ((1.f-fy)*(1.f-fy) + fy*fy);
    return top + (bot - top) * fy;
}

// Decompose a full-res float shift into even taps plus in-between weights.
inline void subpixelTaps(float shift, int& evenOffset, float& frac) {
    const float half = shift * .5f;
    evenOffset = 2 * int(std::floor(half));
    frac = half - float(evenOffset) * .5f;
    frac = std::clamp(frac, 0.f, 1.f);
}

// Pass-5 hybrid quad demosaic (docs/research-pass-5.md §2.1), replacing the
// pass-4 quad. Measured on synthetic CFA scenes vs the pass-4 quad:
// slanted neutral edge 66.89 vs 63.24 dB, fine texture 31.94 vs 24.78 dB,
// saturated edge 49.97 vs 44.86 dB (host test, tests/night_test.cpp pass-5 block).
// Structure: Hamilton-Adams directional green at the R/B sites (second-order
// correction along each axis, squared soft DH/DV weights), block green averaged
// over all four sites' green estimates, and colour-differences bilinearly
// interpolated to the block centre on the spacing-2 R/B lattices with the
// correctly centred weights (9/16 own, 3/16 + 3/16 edge neighbours, 1/16 far
// corner — equal weights are off-centre and measured far worse). Samples are
// black-subtracted up front; every quantity below is linear in that space.
// Output stays half-size; no full-size float RGB allocation.
template <bool kPerChannelScale>
inline void demosaicQuadImpl(const uint16_t* raw, int w, int h, int x, int y,
                             const int black[4], const float* channelInv, float inv,
                             float& r, float& g, float& b) {
    // Interior fast path: every tap below stays inside [x-3, x+4] x [y-3, y+4]
    // (the HA windows of the own and neighbouring R/B sites), so in-bounds
    // quads skip the per-tap mirror branches. Identical values; border quads
    // take the mirrored path. (Host: this is most of the pass-5/pass-4 cost gap.)
    if (!raw || w <= 0 || h <= 0) { r = g = b = 0.f; return; }
    const bool interior = x >= 3 && y >= 3 && x + 4 < w && y + 4 < h;
    auto mirror = [](int v, int n) {
        if (n <= 1) return 0;
        // Repeat reflection for tiny frames; one pass is insufficient when a
        // tap is farther than one frame width beyond the edge.
        while (v < 0 || v >= n) {
            if (v < 0) v = -v;
            else v = 2 * n - 2 - v;
        }
        return v;
    };
    (void)channelInv;
    (void)inv;
    auto sample = [&](int xx, int yy) {
        if (!interior) {
            // Mirror at the border, retaining Bayer parity where possible.
            xx = mirror(xx, w);
            yy = mirror(yy, h);
        }
        const int channel = (yy & 1) * 2 + (xx & 1);
        const float value = float(raw[yy*w+xx]) - float(black[channel]);
        if constexpr (kPerChannelScale) return value * channelInv[channel];
        else return value;
    };
    // Hamilton-Adams green at an R/B site: directional estimates carry the
    // native-channel Laplacian correction, soft-blended toward the axis with
    // the smaller DH/DV indicator (squared weights sharpen the choice).
    auto greenHA = [&](int xx, int yy) {
        const float c=sample(xx,yy);
        const float l=sample(xx-1,yy), rr=sample(xx+1,yy);
        const float u=sample(xx,yy-1), d=sample(xx,yy+1);
        const float l2=sample(xx-2,yy), r2=sample(xx+2,yy);
        const float u2=sample(xx,yy-2), d2=sample(xx,yy+2);
        const float dh=std::abs(l-rr)+std::abs(2*c-l2-r2);
        const float dv=std::abs(u-d)+std::abs(2*c-u2-d2);
        const float gH=.5f*(l+rr)+.5f*(c-.5f*(l2+r2));
        const float gV=.5f*(u+d)+.5f*(c-.5f*(u2+d2));
        if (dh+dv<1.f) return .5f*(gH+gV);
        const float wh=dv*dv+1.f, wv=dh*dh+1.f;
        return (gH*wh+gV*wv)/(wh+wv);
    };
    const float g00=sample(x,y), g11=sample(x+1,y+1);
    const float rSite=sample(x,y+1), bSite=sample(x+1,y);
    const float gAtR=greenHA(x,y+1), gAtB=greenHA(x+1,y);
    const float blockG=.25f*(g00+g11+gAtR+gAtB);
    // Colour-differences at neighbouring same-colour sites (own site reuses
    // the greens above), interpolated to the block centre (x+.5, y+.5).
    auto diffR = [&](int xx, int yy) { return sample(xx,yy)-greenHA(xx,yy); };
    auto diffB = [&](int xx, int yy) { return sample(xx,yy)-greenHA(xx,yy); };
    const float dr=(9.f*(rSite-gAtR)+3.f*diffR(x+2,y+1)+3.f*diffR(x,y-1)+diffR(x+2,y-1))*.0625f;
    const float db=(9.f*(bSite-gAtB)+3.f*diffB(x-1,y)+3.f*diffB(x+1,y+2)+diffB(x-1,y+2))*.0625f;
    if constexpr (kPerChannelScale) {
        // Samples were normalized by their own CFA channel's range above.
        r = std::max(0.f, blockG + dr);
        b = std::max(0.f, blockG + db);
        g = std::max(0.f, blockG);
    } else {
        r = std::max(0.f, blockG + dr) * inv;
        b = std::max(0.f, blockG + db) * inv;
        g = std::max(0.f, blockG) * inv;
    }
}

// Scalar-black compatibility entry point used by the Night renderers and the
// row-8 parity tests.  The array overload below preserves each CFA channel's
// own black level for the streaming long-exposure renderer.
inline void demosaicQuad(const uint16_t* raw, int w, int h, int x, int y,
                         int black, float inv, float& r, float& g, float& b) {
    const int levels[4] = {black, black, black, black};
    demosaicQuadImpl<false>(raw, w, h, x, y, levels, nullptr, inv, r, g, b);
}

inline void demosaicQuad(const uint16_t* raw, int w, int h, int x, int y,
                         const int black[4], float inv, float& r, float& g, float& b) {
    demosaicQuadImpl<false>(raw, w, h, x, y, black, nullptr, inv, r, g, b);
}

// Dynamic-black variant: normalize each sensel by its own white-minus-black
// range before doing any interpolation.  The scalar-black entry points above
// retain their original arithmetic and row-8 parity behavior.
inline void demosaicQuad(const uint16_t* raw, int w, int h, int x, int y,
                         const int black[4], const float channelInv[4],
                         float& r, float& g, float& b) {
    demosaicQuadImpl<true>(raw, w, h, x, y, black, channelInv, 1.f, r, g, b);
}

inline void demosaicQuadDynamic(const uint16_t* raw, int w, int h, int x, int y,
                                const int black[4], int whiteLevel,
                                float& r, float& g, float& b) {
    float channelInv[4];
    for (int ch = 0; ch < 4; ++ch) {
        channelInv[ch] = 1.0f / float(std::max(1, whiteLevel - black[ch]));
    }
    demosaicQuad(raw, w, h, x, y, black, channelInv, r, g, b);
}

// ---------------------------------------------------------------------
// Pass-6 plane row demosaic (docs/research-pass-6.md §2.1): 8 consecutive
// quads at once on parity planes. The 8 rows y-3..y+4 are loaded once into
// even-column (E) and odd-column (O) planes, so every tap of every
// Hamilton-Adams site for quad i is a unit-stride E/O[i+c] access — the
// per-quad stride-2 gather becomes contiguous 128-bit loads. Lane
// arithmetic is the pass-5 formula verbatim (same operand order), so
// interior output is bit-identical to demosaicQuad above; the shipped
// per-quad function remains the border/tail fallback, unchanged.
//
// Planes (11 entries each for 8 quads): E[r][ei] is dx=2*ei-2, O[r][oi] is
// dx=2*oi-3, r indexes dy=r-3. Precondition (check quadRow8InBounds):
// all loads stay inside raw: x>=3, x+18<w, y-3>=0, y+4<h, x,y even.
// No full-res or heap allocation: planes are 704 B of stack per call.
// ---------------------------------------------------------------------
inline bool quadRow8InBounds(int w, int h, int x, int y) {
    return x >= 3 && x + 18 < w && y >= 3 && y + 4 < h;
}

inline void demosaicQuadRow8Scalar(const uint16_t* raw, int w, int x, int y,
                                   int black, float inv,
                                   float* outR, float* outG, float* outB) {
    constexpr int kQuads = 8;
    constexpr int kPlaneW = kQuads + 3;
    float E[8][kPlaneW];
    float O[8][kPlaneW];
    const float blk = float(black);
    for (int r = 0; r < 8; ++r) {
        const uint16_t* row = raw + (y - 3 + r) * w;
        for (int ei = 0; ei < kPlaneW; ++ei)
            E[r][ei] = float(row[x + 2 * ei - 2]) - blk;
        for (int oi = 0; oi < kPlaneW; ++oi)
            O[r][oi] = float(row[x + 2 * oi - 3]) - blk;
    }
    // Hamilton-Adams green over a whole row. Even site sx: centre/l2/r2/u/d
    // taps live in E at i+ce (ce=sx/2+1), horizontal taps in O at i+ce and
    // i+ce+1. Odd site sx: centre in O at i+co (co=(sx+3)/2), horizontal
    // taps in E at i+co-1 and i+co.
    auto greenEven = [&](int sx, int sy, float* dst) {
        const int ce = sx / 2 + 1;
        for (int i = 0; i < kQuads; ++i) {
            const float c = E[sy + 3][i + ce];
            const float l = O[sy + 3][i + ce], rr = O[sy + 3][i + ce + 1];
            const float u = E[sy + 2][i + ce], d = E[sy + 4][i + ce];
            const float l2 = E[sy + 3][i + ce - 1], r2 = E[sy + 3][i + ce + 1];
            const float u2 = E[sy + 1][i + ce], d2 = E[sy + 5][i + ce];
            const float dh = std::abs(l - rr) + std::abs(2 * c - l2 - r2);
            const float dv = std::abs(u - d) + std::abs(2 * c - u2 - d2);
            const float gH = .5f * (l + rr) + .5f * (c - .5f * (l2 + r2));
            const float gV = .5f * (u + d) + .5f * (c - .5f * (u2 + d2));
            if (dh + dv < 1.f) {
                dst[i] = .5f * (gH + gV);
            } else {
                const float wh = dv * dv + 1.f, wv = dh * dh + 1.f;
                dst[i] = (gH * wh + gV * wv) / (wh + wv);
            }
        }
    };
    auto greenOdd = [&](int sx, int sy, float* dst) {
        const int co = (sx + 3) / 2;
        for (int i = 0; i < kQuads; ++i) {
            const float c = O[sy + 3][i + co];
            const float l = E[sy + 3][i + co - 1], rr = E[sy + 3][i + co];
            const float u = O[sy + 2][i + co], d = O[sy + 4][i + co];
            const float l2 = O[sy + 3][i + co - 1], r2 = O[sy + 3][i + co + 1];
            const float u2 = O[sy + 1][i + co], d2 = O[sy + 5][i + co];
            const float dh = std::abs(l - rr) + std::abs(2 * c - l2 - r2);
            const float dv = std::abs(u - d) + std::abs(2 * c - u2 - d2);
            const float gH = .5f * (l + rr) + .5f * (c - .5f * (l2 + r2));
            const float gV = .5f * (u + d) + .5f * (c - .5f * (u2 + d2));
            if (dh + dv < 1.f) {
                dst[i] = .5f * (gH + gV);
            } else {
                const float wh = dv * dv + 1.f, wv = dh * dh + 1.f;
                dst[i] = (gH * wh + gV * wv) / (wh + wv);
            }
        }
    };
    float gAtR[kQuads], gAtB[kQuads];
    float gR2[kQuads], gRm[kQuads], gR2m[kQuads];
    float gBm[kQuads], gB2[kQuads], gBm2[kQuads];
    greenEven(0, 1, gAtR);
    greenOdd(1, 0, gAtB);
    greenEven(2, 1, gR2);
    greenEven(0, -1, gRm);
    greenEven(2, -1, gR2m);
    greenOdd(-1, 0, gBm);
    greenOdd(1, 2, gB2);
    greenOdd(-1, 2, gBm2);
    for (int i = 0; i < kQuads; ++i) {
        const float g00 = E[3][i + 1], g11 = O[4][i + 2];
        const float rSite = E[4][i + 1], bSite = O[3][i + 2];
        const float blockG = .25f * (g00 + g11 + gAtR[i] + gAtB[i]);
        const float dr = (9.f * (rSite - gAtR[i]) + 3.f * (E[4][i + 2] - gR2[i]) +
                          3.f * (E[2][i + 1] - gRm[i]) + (E[2][i + 2] - gR2m[i])) * .0625f;
        const float db = (9.f * (bSite - gAtB[i]) + 3.f * (O[3][i + 1] - gBm[i]) +
                          3.f * (O[5][i + 2] - gB2[i]) + (O[5][i + 1] - gBm2[i])) * .0625f;
        outR[i] = std::max(0.f, blockG + dr) * inv;
        outG[i] = std::max(0.f, blockG) * inv;
        outB[i] = std::max(0.f, blockG + db) * inv;
    }
}

#if M55_RAW_NEON
// One Hamilton-Adams site for 4 quads, NEON lanes = quads i..i+3 (the
// caller passes plane pointers already offset to the chunk start).
// Operation tree mirrors the scalar formula exactly; no FMA contraction
// is possible through intrinsics.
inline float32x4_t greenHaRow4Neon(const float* cRow, int co,
                                   const float* lRow, int lo,
                                   const float* uRow, const float* u2Row,
                                   const float* dRow, const float* d2Row) {
    const float32x4_t c = vld1q_f32(cRow + co);
    const float32x4_t l = vld1q_f32(lRow + lo);
    const float32x4_t rr = vld1q_f32(lRow + lo + 1);
    const float32x4_t u = vld1q_f32(uRow + co);
    const float32x4_t d = vld1q_f32(dRow + co);
    const float32x4_t l2 = vld1q_f32(cRow + co - 1);
    const float32x4_t r2 = vld1q_f32(cRow + co + 1);
    const float32x4_t u2 = vld1q_f32(u2Row + co);
    const float32x4_t d2 = vld1q_f32(d2Row + co);
    const float32x4_t dh = vaddq_f32(vabsq_f32(vsubq_f32(l, rr)),
        vabsq_f32(vsubq_f32(vaddq_f32(c, c), vaddq_f32(l2, r2))));
    const float32x4_t dv = vaddq_f32(vabsq_f32(vsubq_f32(u, d)),
        vabsq_f32(vsubq_f32(vaddq_f32(c, c), vaddq_f32(u2, d2))));
    const float32x4_t half = vdupq_n_f32(.5f);
    const float32x4_t one = vdupq_n_f32(1.f);
    const float32x4_t gH = vaddq_f32(vmulq_f32(half, vaddq_f32(l, rr)),
        vmulq_f32(half, vsubq_f32(c, vmulq_f32(half, vaddq_f32(l2, r2)))));
    const float32x4_t gV = vaddq_f32(vmulq_f32(half, vaddq_f32(u, d)),
        vmulq_f32(half, vsubq_f32(c, vmulq_f32(half, vaddq_f32(u2, d2)))));
    const float32x4_t wh = vaddq_f32(vmulq_f32(dv, dv), one);
    const float32x4_t wv = vaddq_f32(vmulq_f32(dh, dh), one);
    const float32x4_t weighted = vdivq_f32(
        vaddq_f32(vmulq_f32(gH, wh), vmulq_f32(gV, wv)), vaddq_f32(wh, wv));
    const float32x4_t avg = vmulq_f32(half, vaddq_f32(gH, gV));
    const uint32x4_t pickAvg = vcltq_f32(vaddq_f32(dh, dv), one);
    return vbslq_f32(pickAvg, avg, weighted);
}

inline void demosaicQuadRow8Neon(const uint16_t* raw, int w, int x, int y,
                                 int black, float inv,
                                 float* outR, float* outG, float* outB) {
    constexpr int kQuads = 8;
    constexpr int kPlaneW = kQuads + 3;
    float E[8][kPlaneW];
    float O[8][kPlaneW];
    const float blk = float(black);
    for (int r = 0; r < 8; ++r) {
        const uint16_t* row = raw + (y - 3 + r) * w;
        for (int ei = 0; ei < kPlaneW; ++ei)
            E[r][ei] = float(row[x + 2 * ei - 2]) - blk;
        for (int oi = 0; oi < kPlaneW; ++oi)
            O[r][oi] = float(row[x + 2 * oi - 3]) - blk;
    }
    float gAtR[kQuads], gAtB[kQuads];
    float gR2[kQuads], gRm[kQuads], gR2m[kQuads];
    float gBm[kQuads], gB2[kQuads], gBm2[kQuads];
    auto greenEven = [&](int sx, int sy, float* dst) {
        const int ce = sx / 2 + 1;
        for (int i = 0; i < kQuads; i += 4) {
            const float32x4_t v = greenHaRow4Neon(
                E[sy + 3], i + ce, O[sy + 3], i + ce,
                E[sy + 2], E[sy + 1], E[sy + 4], E[sy + 5]);
            vst1q_f32(dst + i, v);
        }
    };
    auto greenOdd = [&](int sx, int sy, float* dst) {
        const int co = (sx + 3) / 2;
        for (int i = 0; i < kQuads; i += 4) {
            const float32x4_t v = greenHaRow4Neon(
                O[sy + 3], i + co, E[sy + 3], i + co - 1,
                O[sy + 2], O[sy + 1], O[sy + 4], O[sy + 5]);
            vst1q_f32(dst + i, v);
        }
    };
    greenEven(0, 1, gAtR);
    greenOdd(1, 0, gAtB);
    greenEven(2, 1, gR2);
    greenEven(0, -1, gRm);
    greenEven(2, -1, gR2m);
    greenOdd(-1, 0, gBm);
    greenOdd(1, 2, gB2);
    greenOdd(-1, 2, gBm2);
    for (int i = 0; i < kQuads; ++i) {
        const float g00 = E[3][i + 1], g11 = O[4][i + 2];
        const float rSite = E[4][i + 1], bSite = O[3][i + 2];
        const float blockG = .25f * (g00 + g11 + gAtR[i] + gAtB[i]);
        const float dr = (9.f * (rSite - gAtR[i]) + 3.f * (E[4][i + 2] - gR2[i]) +
                          3.f * (E[2][i + 1] - gRm[i]) + (E[2][i + 2] - gR2m[i])) * .0625f;
        const float db = (9.f * (bSite - gAtB[i]) + 3.f * (O[3][i + 1] - gBm[i]) +
                          3.f * (O[5][i + 2] - gB2[i]) + (O[5][i + 1] - gBm2[i])) * .0625f;
        outR[i] = std::max(0.f, blockG + dr) * inv;
        outG[i] = std::max(0.f, blockG) * inv;
        outB[i] = std::max(0.f, blockG + db) * inv;
    }
}
#elif M55_RAW_SSE2
// Host-test twin of the NEON path: identical lane arithmetic on __m128, so
// the x86 CI host test exercises the same 128-bit math the phone runs.
// Compiled out on arm64-v8a (M55_RAW_NEON takes priority there).
inline __m128 greenHaRow4Sse(const float* cRow, int co,
                             const float* lRow, int lo,
                             const float* uRow, const float* u2Row,
                             const float* dRow, const float* d2Row) {
    const __m128 c = _mm_loadu_ps(cRow + co);
    const __m128 l = _mm_loadu_ps(lRow + lo);
    const __m128 rr = _mm_loadu_ps(lRow + lo + 1);
    const __m128 u = _mm_loadu_ps(uRow + co);
    const __m128 d = _mm_loadu_ps(dRow + co);
    const __m128 l2 = _mm_loadu_ps(cRow + co - 1);
    const __m128 r2 = _mm_loadu_ps(cRow + co + 1);
    const __m128 u2 = _mm_loadu_ps(u2Row + co);
    const __m128 d2 = _mm_loadu_ps(d2Row + co);
    const __m128 absMask = _mm_set1_ps(-0.0f);
    auto abs128 = [&](__m128 v) { return _mm_andnot_ps(absMask, v); };
    const __m128 dh = _mm_add_ps(abs128(_mm_sub_ps(l, rr)),
        abs128(_mm_sub_ps(_mm_add_ps(c, c), _mm_add_ps(l2, r2))));
    const __m128 dv = _mm_add_ps(abs128(_mm_sub_ps(u, d)),
        abs128(_mm_sub_ps(_mm_add_ps(c, c), _mm_add_ps(u2, d2))));
    const __m128 half = _mm_set1_ps(.5f);
    const __m128 one = _mm_set1_ps(1.f);
    const __m128 gH = _mm_add_ps(_mm_mul_ps(half, _mm_add_ps(l, rr)),
        _mm_mul_ps(half, _mm_sub_ps(c, _mm_mul_ps(half, _mm_add_ps(l2, r2)))));
    const __m128 gV = _mm_add_ps(_mm_mul_ps(half, _mm_add_ps(u, d)),
        _mm_mul_ps(half, _mm_sub_ps(c, _mm_mul_ps(half, _mm_add_ps(u2, d2)))));
    const __m128 wh = _mm_add_ps(_mm_mul_ps(dv, dv), one);
    const __m128 wv = _mm_add_ps(_mm_mul_ps(dh, dh), one);
    const __m128 weighted = _mm_div_ps(
        _mm_add_ps(_mm_mul_ps(gH, wh), _mm_mul_ps(gV, wv)), _mm_add_ps(wh, wv));
    const __m128 avg = _mm_mul_ps(half, _mm_add_ps(gH, gV));
    const __m128 pickAvg = _mm_cmplt_ps(_mm_add_ps(dh, dv), one);
    return _mm_or_ps(_mm_and_ps(pickAvg, avg), _mm_andnot_ps(pickAvg, weighted));
}

inline void demosaicQuadRow8Sse(const uint16_t* raw, int w, int x, int y,
                                int black, float inv,
                                float* outR, float* outG, float* outB) {
    constexpr int kQuads = 8;
    constexpr int kPlaneW = kQuads + 3;
    float E[8][kPlaneW];
    float O[8][kPlaneW];
    const float blk = float(black);
    for (int r = 0; r < 8; ++r) {
        const uint16_t* row = raw + (y - 3 + r) * w;
        for (int ei = 0; ei < kPlaneW; ++ei)
            E[r][ei] = float(row[x + 2 * ei - 2]) - blk;
        for (int oi = 0; oi < kPlaneW; ++oi)
            O[r][oi] = float(row[x + 2 * oi - 3]) - blk;
    }
    float gAtR[kQuads], gAtB[kQuads];
    float gR2[kQuads], gRm[kQuads], gR2m[kQuads];
    float gBm[kQuads], gB2[kQuads], gBm2[kQuads];
    auto greenEven = [&](int sx, int sy, float* dst) {
        const int ce = sx / 2 + 1;
        for (int i = 0; i < kQuads; i += 4) {
            const __m128 v = greenHaRow4Sse(
                E[sy + 3], i + ce, O[sy + 3], i + ce,
                E[sy + 2], E[sy + 1], E[sy + 4], E[sy + 5]);
            _mm_storeu_ps(dst + i, v);
        }
    };
    auto greenOdd = [&](int sx, int sy, float* dst) {
        const int co = (sx + 3) / 2;
        for (int i = 0; i < kQuads; i += 4) {
            const __m128 v = greenHaRow4Sse(
                O[sy + 3], i + co, E[sy + 3], i + co - 1,
                O[sy + 2], O[sy + 1], O[sy + 4], O[sy + 5]);
            _mm_storeu_ps(dst + i, v);
        }
    };
    greenEven(0, 1, gAtR);
    greenOdd(1, 0, gAtB);
    greenEven(2, 1, gR2);
    greenEven(0, -1, gRm);
    greenEven(2, -1, gR2m);
    greenOdd(-1, 0, gBm);
    greenOdd(1, 2, gB2);
    greenOdd(-1, 2, gBm2);
    for (int i = 0; i < kQuads; ++i) {
        const float g00 = E[3][i + 1], g11 = O[4][i + 2];
        const float rSite = E[4][i + 1], bSite = O[3][i + 2];
        const float blockG = .25f * (g00 + g11 + gAtR[i] + gAtB[i]);
        const float dr = (9.f * (rSite - gAtR[i]) + 3.f * (E[4][i + 2] - gR2[i]) +
                          3.f * (E[2][i + 1] - gRm[i]) + (E[2][i + 2] - gR2m[i])) * .0625f;
        const float db = (9.f * (bSite - gAtB[i]) + 3.f * (O[3][i + 1] - gBm[i]) +
                          3.f * (O[5][i + 2] - gB2[i]) + (O[5][i + 1] - gBm2[i])) * .0625f;
        outR[i] = std::max(0.f, blockG + dr) * inv;
        outG[i] = std::max(0.f, blockG) * inv;
        outB[i] = std::max(0.f, blockG + db) * inv;
    }
}
#endif

// Interior 8-quad chunk dispatcher used by the render loops. Callers must
// have checked quadRow8InBounds(w, h, x, y) and that 8 quads remain in
// the row; everything else stays on demosaicQuad above.
inline void demosaicQuadRow8(const uint16_t* raw, int w, int x, int y,
                             int black, float inv,
                             float* outR, float* outG, float* outB) {
#if M55_RAW_NEON
    demosaicQuadRow8Neon(raw, w, x, y, black, inv, outR, outG, outB);
#elif M55_RAW_SSE2
    demosaicQuadRow8Sse(raw, w, x, y, black, inv, outR, outG, outB);
#else
    demosaicQuadRow8Scalar(raw, w, x, y, black, inv, outR, outG, outB);
#endif
}

// Keep Y at the centre, spatially denoise only Cb/Cr with joint-luma weights.
// Native temporary is one RGBA half-size image, not full-resolution float RGB.
inline void chromaDenoise(uint8_t* rgba, int w, int h) {
    std::vector<uint8_t> source(rgba, rgba+size_t(w)*h*4);
    parallel([&](int t) {
        for (int y=h*t/kNumThreads; y<h*(t+1)/kNumThreads; ++y) {
            for (int x=0; x<w; ++x) {
                const auto* p = source.data()+4*(y*w+x);
                const float Y = .299f*p[0]+.587f*p[1]+.114f*p[2];
                float cb=0, cr=0, weights=0;
                for (int j=std::max(0,y-2); j<=std::min(h-1,y+2); ++j) {
                    for (int i=std::max(0,x-2); i<=std::min(w-1,x+2); ++i) {
                        const auto* q=source.data()+4*(j*w+i);
                        const float l=.299f*q[0]+.587f*q[1]+.114f*q[2];
                        const float k=std::max(0.f, 24.f-std::abs(l-Y))*(3-std::abs(i-x))*(3-std::abs(j-y));
                        cb+=k*(q[2]-l); cr+=k*(q[0]-l); weights+=k;
                    }
                }
                cb/=weights; cr/=weights;
                auto* dst=rgba+4*(y*w+x);
                dst[0]=uint8_t(std::clamp(Y+cr,0.f,255.f)+.5f);
                dst[1]=uint8_t(std::clamp(Y-(.299f*cr+.114f*cb)/.587f,0.f,255.f)+.5f);
                dst[2]=uint8_t(std::clamp(Y+cb,0.f,255.f)+.5f);
            }
        }
    });
}

// Same-CFA 3x3 median, radius two in physical Bayer coordinates. Copy the
// source so results do not depend on traversal/thread order. Only bright isolated outliers.
inline void suppressHotPixels(uint16_t* raw, int w, int h) {
    std::vector<uint16_t> src(raw, raw+size_t(w)*h);
    parallel([&](int t) {
        for (int y=std::max(2,h*t/kNumThreads); y<std::min(h-2,h*(t+1)/kNumThreads); ++y) {
            for (int x=2; x<w-2; ++x) {
                uint16_t a[8]; int n=0;
                for (int j=-2; j<=2; j+=2) for (int i=-2; i<=2; i+=2) {
                    if (i||j) a[n++]=src[(y+j)*w+x+i];
                }
                std::sort(a,a+8);
                const int median=(int(a[3])+a[4])/2;
                if (src[y*w+x] > a[7]+48 && src[y*w+x] > median+96) raw[y*w+x]=uint16_t(median);
            }
        }
    });
}

// ---------------------------------------------------------------------
// Clip-aware highlight chroma protection (docs/research-pass-4.md §1.3).
// A Bayer channel at the sensor white level carries no chroma; demosaic +
// white balance + colour matrix otherwise paint it magenta or green. The
// roll-off replaces a clipped channel with the level implied by the
// surviving channels (chroma roll-off — honest label: NOT radiance
// reconstruction) with a soft knee over the top 6% of the range. Real
// saturated colours below the knee are never touched.
// ---------------------------------------------------------------------

struct ClipStrength {
    float r = 0.f, g = 0.f, b = 0.f;
};

// Soft clip strength of one RAW site: 0 below the knee (white − 6% of
// range), 1 at/above white, linear in between.
inline float clipStrengthOf(uint16_t site, int blackLevel, int whiteLevel) {
    const float range = float(std::max(1, whiteLevel - blackLevel));
    const float knee = float(whiteLevel) - 0.06f * range;
    const float v = float(site);
    if (v <= knee) return 0.f;
    const float top = float(whiteLevel);
    if (v >= top) return 1.f;
    return (v - knee) / std::max(1.f, top - knee);
}

// GBRG quad at (x, y): R at (x, y+1), G at (x, y) + (x+1, y+1), B at (x+1, y).
inline ClipStrength quadClipStrength(const uint16_t* raw, int w, int x, int y,
                                     int blackLevel, int whiteLevel) {
    ClipStrength s;
    s.r = clipStrengthOf(raw[(y + 1) * w + x], blackLevel, whiteLevel);
    s.g = 0.5f * (clipStrengthOf(raw[y * w + x], blackLevel, whiteLevel) +
                  clipStrengthOf(raw[(y + 1) * w + x + 1], blackLevel, whiteLevel));
    s.b = clipStrengthOf(raw[y * w + x + 1], blackLevel, whiteLevel);
    return s;
}

// Replace clipped channels with the level implied by the survivors.
// r, g, b are white-balanced linear values (a neutral clip renders as
// (1, 1, 1) here), called after white balance and before the colour
// matrix — the all-clipped target is exact only in this space. s = 0
// leaves the channel untouched.
inline void highlightChromaRollOff(float& r, float& g, float& b, const ClipStrength& s) {
    const float wr = 1.f - s.r, wg = 1.f - s.g, wb = 1.f - s.b;
    const float wsum = wr + wg + wb;
    if (wsum >= 2.999f) return;
    if (wsum <= 1e-3f) { r = g = b = 1.f; return; }
    const float neutral = (wr * r + wg * g + wb * b) / wsum;
    r += (neutral - r) * s.r;
    g += (neutral - g) * s.g;
    b += (neutral - b) * s.b;
}

// ---------------------------------------------------------------------
// Malvar-He-Cutler (ICASSP 2004) 5x5 gradient-corrected linear demosaic,
// exact published constants (alpha = 1/2, beta = 5/8, gamma = 3/4) in the
// paper's closed form. GBRG phase: G at (even, even) and (odd, odd), R at
// (even, odd), B at (odd, even). Per-site entry point: a strip/tile driver
// only needs a 5-row sliding window of RAW — no full-res float plane.
// ---------------------------------------------------------------------
inline void demosaicMhc5x5(const uint16_t* raw, int w, int h, int x, int y,
                           int black, float inv, float& r, float& g, float& b) {
    if (!raw || w <= 0 || h <= 0) { r = g = b = 0.f; return; }
    auto mirror = [](int v, int n) {
        if (n <= 1) return 0;
        while (v < 0 || v >= n) {
            if (v < 0) v = -v;
            else v = 2 * n - 2 - v;
        }
        return v;
    };
    auto sample = [&](int xx, int yy) {
        xx = mirror(xx, w);
        yy = mirror(yy, h);
        return float(raw[yy * w + xx]) - float(black);
    };
    // Native channel at this site per GBRG parity.
    const int phase = (y & 1) * 2 + (x & 1); // 0=G 1=B 2=R 3=G
    // MHC cross kernel (G at R/B sites): G = bilinear(G at +-1 axis)
    //   + 1/2 * (native - mean(native at +-2 axis)).
    // MHC checker kernel (opposite colour at R/B sites): 2/8 diag + 6/8
    //   centre - 1.5/8 axis-2 (published gamma = 3/4).
    // MHC red-row/red-col kernel (R/B at G sites): 4/8 native +-1 axis +
    //   5/8 centre G + 0.5/8 G at +-2 (interpolation axis) - 1/8 G at +-2
    //   (native axis) - 1/8 G at the 4 diagonals (published beta = 5/8).
    const float gAx = sample(x, y-1) + sample(x, y+1) + sample(x-1, y) + sample(x+1, y);
    const float gDiag = sample(x-1, y-1) + sample(x+1, y-1) + sample(x-1, y+1) + sample(x+1, y+1);
    const float nAxis2 = sample(x, y-2) + sample(x, y+2) + sample(x-2, y) + sample(x+2, y);
    const float c = sample(x, y);
    auto crossG = [&]() { return (0.25f*gAx + 0.5f*(c - 0.25f*nAxis2)) * inv; };
    if (phase == 2) { // R native
        r = c * inv;
        g = crossG();
        b = (0.25f*gDiag + 0.75f*(c - 0.25f*nAxis2)) * inv;
    } else if (phase == 1) { // B native
        b = c * inv;
        g = crossG();
        r = (0.25f*gDiag + 0.75f*(c - 0.25f*nAxis2)) * inv;
    } else { // G native: R and B neighbours sit on opposite axes
        g = c * inv;
        // At phase 0 (even,even), R is vertical and B horizontal.  At
        // phase 3 (odd,odd) those axes are exchanged; using the phase-0
        // taps here swaps red and blue on half of the green sites.
        const bool phase3 = phase == 3;
        const float vertical = sample(x, y-1) + sample(x, y+1);
        const float horizontal = sample(x-1, y) + sample(x+1, y);
        const float vertical2 = sample(x, y-2) + sample(x, y+2);
        const float horizontal2 = sample(x-2, y) + sample(x+2, y);
        const float rAx = phase3 ? horizontal : vertical;
        const float bAx = phase3 ? vertical : horizontal;
        // Published green-site kernel: native-axis +/-2 is -1/8, while the
        // opposite-axis +/-2 taps are +0.5/8.  Both axes transpose at phase 3.
        const float rNative2 = phase3 ? horizontal2 : vertical2;
        const float rOther2 = phase3 ? vertical2 : horizontal2;
        const float bNative2 = phase3 ? vertical2 : horizontal2;
        const float bOther2 = phase3 ? horizontal2 : vertical2;
        r = (0.5f*rAx + 0.625f*c - 0.125f*rNative2 + 0.0625f*rOther2 - 0.125f*gDiag) * inv;
        b = (0.5f*bAx + 0.625f*c - 0.125f*bNative2 + 0.0625f*bOther2 - 0.125f*gDiag) * inv;
    }
}
} // namespace m55
