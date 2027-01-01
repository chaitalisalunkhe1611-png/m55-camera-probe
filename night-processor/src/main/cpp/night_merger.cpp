#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include "parallel.hpp"
#include "raw_quality.hpp"
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define M55_HAS_NEON 1
#else
#define M55_HAS_NEON 0
#endif

namespace {

constexpr const char* kLogTag = "M55NightNative";
using m55::kNumThreads;
// Six full-resolution RAW frames plus alignment/output temporaries stay
// below the M55 native-RSS ceiling; eight frames exceed it on arm64.
constexpr int kMaxFrames = 6;
constexpr int kTileSizeHalf = 16;  // 16x16 on half-res == 32x32 on full-res Bayer

struct Shift2D {
    float dx = 0;  // Half-res pixels (float: sub-pixel quadratic fit); full-res shift = dx * 2
    float dy = 0;
};

// Fit D(u,v) ≈ a·u² + c·u·v + b·v² + d·u + e·v + f by least squares over the
// 5×5 distance window around the integer minimum (the HDR+ supplement's
// weighted-quadratic construction, generalized from the 3×3 core to resist
// surface curvature), then take the vertex µ = −A⁻¹b. The fit is unreliable in
// flat/noisy regions, so it is only accepted inside the |µ| ≤ 1 trust region
// on a strictly convex surface (IPOL 2021/336).
bool subpixelVertex(const uint64_t s[5][5], float& outX, float& outY) {
    // Symmetric 5x5 grid sums decouple the normal equations: c, d, e come from
    // closed forms and (a, b, f) from one 3x3 solve.
    double sumD = 0, sumU = 0, sumV = 0, sumU2 = 0, sumV2 = 0, sumUV = 0;
    for (int j = -2; j <= 2; ++j) {
        for (int i = -2; i <= 2; ++i) {
            const double D = double(s[j + 2][i + 2]);
            sumD += D;
            sumU += D * i;
            sumV += D * j;
            sumU2 += D * i * i;
            sumV2 += D * j * j;
            sumUV += D * i * j;
        }
    }
    // [170 100 50; 100 170 50; 50 50 25] * [a b f]' = [sumU2 sumV2 sumD]'
    const double m00 = 170, m01 = 100, m02 = 50, m11 = 170, m12 = 50, m22 = 25;
    const double det3 = m00 * (m11 * m22 - m12 * m12) - m01 * (m01 * m22 - m12 * m02) +
                        m02 * (m01 * m12 - m11 * m02);
    if (det3 == 0) return false;
    const double r0 = sumU2, r1 = sumV2, r2 = sumD;
    const double a = ((m11 * m22 - m12 * m12) * r0 - (m01 * m22 - m12 * m02) * r1 +
                      (m01 * m12 - m11 * m02) * r2) / det3;
    const double b = (-(m01 * m22 - m12 * m02) * r0 + (m00 * m22 - m02 * m02) * r1 -
                      (m00 * m12 - m02 * m01) * r2) / det3;
    const double c = sumUV / 100.0;
    const double d = sumU / 50.0;
    const double e = sumV / 50.0;
    if (!(a > 0.0) || !(b > 0.0)) return false;
    const double det = 4.0 * a * b - c * c;
    if (!(det > 1e-6 * (a * b + 1.0))) return false;
    const double u = (-2.0 * b * d + c * e) / det;
    const double v = (c * d - 2.0 * a * e) / det;
    if (!std::isfinite(u) || !std::isfinite(v) || std::abs(u) > 1.0 || std::abs(v) > 1.0) {
        return false;
    }
    outX = float(u);
    outY = float(v);
    return true;
}

struct Pyramid {
    int w0 = 0, h0 = 0;
    int w1 = 0, h1 = 0;
    int w2 = 0, h2 = 0;
    std::vector<uint16_t> l0;  // Half-res (2040x1536)
    std::vector<uint16_t> l1;  // Quarter-res (1020x768)
    std::vector<uint16_t> l2;  // Eighth-res (510x384)
};

struct BurstSession {
    int width = 0;
    int height = 0;
    int maxFrames = 0;
    int blackLevel = 64;
    int whiteLevel = 1023;
    float noiseSigma = 12.0f;
    std::vector<std::vector<uint16_t>> frames;
    std::vector<double> sharpnessScores;
};

// Non-reusable tokens, not addresses supplied by the JVM. Removing a session
// transfers exclusive ownership to merge; late cancel/add calls become no-ops.
std::mutex burstMutex;
std::unordered_map<jlong, std::unique_ptr<BurstSession>> bursts;
jlong nextToken = 1;

std::unique_ptr<BurstSession> takeBurst(jlong token) {
    std::lock_guard lock(burstMutex);
    auto item = bursts.extract(token);
    return item.empty() ? nullptr : std::move(item.mapped());
}

// Fast center-crop green-channel Laplacian variance for reference frame selection
double computeSharpnessScore(const uint16_t* raw, int width, int height) {
    const int x0 = (width / 4) & ~1;
    const int x1 = ((width * 3) / 4) & ~1;
    const int y0 = (height / 4) & ~1;
    const int y1 = ((height * 3) / 4) & ~1;

    double sumSq = 0.0;
    int64_t count = 0;
    for (int y = y0 + 2; y < y1 - 2; y += 4) {
        const uint16_t* rowC = raw + y * width;
        const uint16_t* rowU = raw + (y - 2) * width;
        const uint16_t* rowD = raw + (y + 2) * width;
        for (int x = x0 + 2; x < x1 - 2; x += 4) {
            int center = static_cast<int>(rowC[x]);
            int lap = 4 * center - static_cast<int>(rowC[x - 2]) - static_cast<int>(rowC[x + 2]) -
                      static_cast<int>(rowU[x]) - static_cast<int>(rowD[x]);
            sumSq += static_cast<double>(lap) * static_cast<double>(lap);
            ++count;
        }
    }
    return count > 0 ? (sumSq / static_cast<double>(count)) : 0.0;
}

#if M55_HAS_NEON
// Widen before adding: uint16_t lanes overflow for valid bright RAW values.
inline uint16x8_t average4x8(uint16x8_t a, uint16x8_t b, uint16x8_t c, uint16x8_t d) {
    uint32x4_t lo = vaddl_u16(vget_low_u16(a), vget_low_u16(b));
    uint32x4_t hi = vaddl_u16(vget_high_u16(a), vget_high_u16(b));
    lo = vaddq_u32(lo, vaddl_u16(vget_low_u16(c), vget_low_u16(d)));
    hi = vaddq_u32(hi, vaddl_u16(vget_high_u16(c), vget_high_u16(d)));
    lo = vshrq_n_u32(lo, 2);
    hi = vshrq_n_u32(hi, 2);
    return vcombine_u16(vmovn_u32(lo), vmovn_u32(hi));
}

inline uint16x8_t tent3x8(uint16x8_t left, uint16x8_t center, uint16x8_t right) {
    uint32x4_t lo = vaddl_u16(vget_low_u16(left), vget_low_u16(right));
    uint32x4_t hi = vaddl_u16(vget_high_u16(left), vget_high_u16(right));
    lo = vaddq_u32(lo, vshll_n_u16(vget_low_u16(center), 1));
    hi = vaddq_u32(hi, vshll_n_u16(vget_high_u16(center), 1));
    lo = vshrq_n_u32(vaddq_u32(lo, vdupq_n_u32(2)), 2);
    hi = vshrq_n_u32(vaddq_u32(hi, vdupq_n_u32(2)), 2);
    return vcombine_u16(vmovn_u32(lo), vmovn_u32(hi));
}
#endif

// Average each 2x2 Bayer quad into half-res grayscale using ARM64 NEON
void downsampleBayerToHalfGray(
    const uint16_t* raw,
    int width,
    int height,
    uint16_t* outHalf,
    int blackLevel
) {
    const int hw = width / 2;
    const int hh = height / 2;

    auto worker = [&](int tIdx) {
        const int yStart = (hh * tIdx) / kNumThreads;
        const int yEnd = (hh * (tIdx + 1)) / kNumThreads;
        for (int hy = yStart; hy < yEnd; ++hy) {
            const uint16_t* r0 = raw + (hy * 2) * width;
            const uint16_t* r1 = r0 + width;
            uint16_t* dst = outHalf + hy * hw;

            int hx = 0;
#if M55_HAS_NEON
            const uint16x8_t vBlack = vdupq_n_u16(static_cast<uint16_t>(blackLevel));
            for (; hx + 8 <= hw; hx += 8) {
                uint16x8x2_t p0 = vld2q_u16(r0 + hx * 2);
                uint16x8x2_t p1 = vld2q_u16(r1 + hx * 2);
                uint16x8_t avg = average4x8(p0.val[0], p0.val[1], p1.val[0], p1.val[1]);
                uint16x8_t sub = vqsubq_u16(avg, vBlack);
                vst1q_u16(dst + hx, sub);
            }
#endif
            for (; hx < hw; ++hx) {
                int x = hx * 2;
                int avg = (static_cast<int>(r0[x]) + static_cast<int>(r0[x + 1]) +
                           static_cast<int>(r1[x]) + static_cast<int>(r1[x + 1])) >> 2;
                int v = avg - blackLevel;
                dst[hx] = static_cast<uint16_t>(v > 0 ? v : 0);
            }
        }
    };

    m55::parallel(worker);
}

// Tent [1 2 1] separable downsample (HDR+ builds Gaussian pyramids; a plain
// box aliases fine texture into the coarse levels and poisons their SAD minima).
void boxDownsample2x(const uint16_t* src, int sw, int sh, uint16_t* dst, int dw, int dh) {
    std::vector<uint16_t> tmp(static_cast<size_t>(dw) * sh);
    auto hpass = [&](int tIdx) {
        const int yStart = (sh * tIdx) / kNumThreads;
        const int yEnd = (sh * (tIdx + 1)) / kNumThreads;
        for (int y = yStart; y < yEnd; ++y) {
            const uint16_t* row = src + static_cast<size_t>(y) * sw;
            uint16_t* out = tmp.data() + static_cast<size_t>(y) * dw;
            int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
            // Vector bulk: 8 outputs per step; the x = 0 edge (clamped tap) and
            // the right tail stay on the scalar path below.
            for (x = 1; x + 8 <= dw && 2 * x + 16 < sw; x += 8) {
                // Deinterleave the stride-2 taps.  A stride-1 load would
                // return adjacent sensels rather than left/centre/right
                // samples for eight consecutive output quads.
                const uint16x8x2_t oddPairs = vld2q_u16(row + 2 * x - 1);
                const uint16x8x2_t evenPairs = vld2q_u16(row + 2 * x);
                const uint16x8_t left = oddPairs.val[0];
                const uint16x8_t center = oddPairs.val[1];
                const uint16x8_t right = evenPairs.val[1];
                vst1q_u16(out + x, tent3x8(left, center, right));
            }
#endif
            for (; x < dw; ++x) {
                const int sx = x * 2;
                const int sx0 = std::max(sx - 1, 0);
                const int sx1 = std::min(sx + 1, sw - 1);
                out[x] = static_cast<uint16_t>(
                    (int(row[sx0]) + 2 * int(row[sx]) + int(row[sx1]) + 2) >> 2);
            }
        }
    };
    m55::parallel(hpass);
    for (int y = 0; y < dh; ++y) {
        const int sy = y * 2;
        const uint16_t* r0 = tmp.data() + std::max(sy - 1, 0) * static_cast<size_t>(dw);
        const uint16_t* r1 = tmp.data() + sy * static_cast<size_t>(dw);
        const uint16_t* r2 = tmp.data() + std::min(sy + 1, sh - 1) * static_cast<size_t>(dw);
        uint16_t* out = dst + static_cast<size_t>(y) * dw;
        int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
        for (; x + 8 <= dw; x += 8) {
            const uint16x8_t a = vld1q_u16(r0 + x);
            const uint16x8_t b = vld1q_u16(r1 + x);
            const uint16x8_t c = vld1q_u16(r2 + x);
            vst1q_u16(out + x, tent3x8(a, b, c));
        }
#endif
        for (; x < dw; ++x) {
            out[x] = static_cast<uint16_t>(
                (int(r0[x]) + 2 * int(r1[x]) + int(r2[x]) + 2) >> 2);
        }
    }
}

Pyramid buildPyramid(const uint16_t* raw, int width, int height, int blackLevel) {
    Pyramid p;
    p.w0 = width / 2;
    p.h0 = height / 2;
    p.w1 = p.w0 / 2;
    p.h1 = p.h0 / 2;
    p.w2 = p.w1 / 2;
    p.h2 = p.h1 / 2;

    p.l0.resize(static_cast<size_t>(p.w0) * p.h0);
    p.l1.resize(static_cast<size_t>(p.w1) * p.h1);
    p.l2.resize(static_cast<size_t>(p.w2) * p.h2);

    downsampleBayerToHalfGray(raw, width, height, p.l0.data(), blackLevel);
    boxDownsample2x(p.l0.data(), p.w0, p.h0, p.l1.data(), p.w1, p.h1);
    boxDownsample2x(p.l1.data(), p.w1, p.h1, p.l2.data(), p.w2, p.h2);
    return p;
}

uint32_t patchSad(
    const uint16_t* refImg,
    const uint16_t* altImg,
    int w,
    int h,
    int rx,
    int ry,
    int ax,
    int ay,
    int patchSize
) {
    if (rx < 0 || ry < 0 || rx + patchSize > w || ry + patchSize > h ||
        ax < 0 || ay < 0 || ax + patchSize > w || ay + patchSize > h) {
        return UINT32_MAX / 2;
    }
    uint32_t total = 0;
#if M55_HAS_NEON
    if (patchSize == 16) {
        uint32x4_t acc = vdupq_n_u32(0);
        for (int py = 0; py < 16; ++py) {
            const uint16_t* rRow = refImg + (ry + py) * w + rx;
            const uint16_t* aRow = altImg + (ay + py) * w + ax;
            uint16x8_t d0 = vabdq_u16(vld1q_u16(rRow), vld1q_u16(aRow));
            uint16x8_t d1 = vabdq_u16(vld1q_u16(rRow + 8), vld1q_u16(aRow + 8));
            acc = vpadalq_u16(acc, d0);
            acc = vpadalq_u16(acc, d1);
        }
        return vaddvq_u32(acc);
    }
    if (patchSize == 8) {
        uint32x4_t acc = vdupq_n_u32(0);
        for (int py = 0; py < 8; ++py) {
            const uint16_t* rRow = refImg + (ry + py) * w + rx;
            const uint16_t* aRow = altImg + (ay + py) * w + ax;
            uint16x8_t d0 = vabdq_u16(vld1q_u16(rRow), vld1q_u16(aRow));
            acc = vpadalq_u16(acc, d0);
        }
        return vaddvq_u32(acc);
    }
#endif
    for (int py = 0; py < patchSize; ++py) {
        const uint16_t* rRow = refImg + (ry + py) * w + rx;
        const uint16_t* aRow = altImg + (ay + py) * w + ax;
        for (int px = 0; px < patchSize; ++px) {
            int diff = static_cast<int>(rRow[px]) - static_cast<int>(aRow[px]);
            total += static_cast<uint32_t>(diff < 0 ? -diff : diff);
        }
    }
    return total;
}

// L2 patch distance. The SAD surface is V-shaped near its minimum, so the
// quadratic sub-pixel model is misspecified there; the SSD surface is locally
// parabolic (the HDR+ supplement fits its quadratic to L2 windows). Only the
// 5x5 fit window uses SSD; the integer searches stay L1 for outlier robustness.
uint64_t patchSsd(
    const uint16_t* refImg,
    const uint16_t* altImg,
    int w,
    int h,
    int rx,
    int ry,
    int ax,
    int ay,
    int patchSize
) {
    if (rx < 0 || ry < 0 || rx + patchSize > w || ry + patchSize > h ||
        ax < 0 || ay < 0 || ax + patchSize > w || ay + patchSize > h) {
        return UINT64_MAX / 4;
    }
    uint64_t total = 0;
    for (int py = 0; py < patchSize; ++py) {
        const uint16_t* rRow = refImg + (ry + py) * w + rx;
        const uint16_t* aRow = altImg + (ay + py) * w + ax;
        for (int px = 0; px < patchSize; ++px) {
            const int64_t diff = int64_t(rRow[px]) - int64_t(aRow[px]);
            total += uint64_t(diff * diff);
        }
    }
    return total;
}

void alignFrameTiles(
    const Pyramid& refPyr,
    const Pyramid& altPyr,
    int tilesX,
    int tilesY,
    std::vector<Shift2D>& outShifts
) {
    outShifts.resize(static_cast<size_t>(tilesX) * tilesY);

    // Integer SAD search followed by a sub-pixel quadratic fit at every level;
    // the accepted mu refines the level shift and the float result doubles into
    // the next finer level (Hasinoff et al. / IPOL 2021/336).
    auto refinePlane = [&](const uint16_t* refPlane, const uint16_t* altPlane, int pw, int ph,
                           int patch, int rx, int ry, int initDx, int initDy, int radius,
                           float& sx, float& sy) {
        int bestDx = initDx, bestDy = initDy;
        uint32_t bestSad = UINT32_MAX;
        for (int dy = -radius; dy <= radius; ++dy) {
            for (int dx = -radius; dx <= radius; ++dx) {
                uint32_t s = patchSad(refPlane, altPlane, pw, ph,
                                      rx, ry, rx + initDx + dx, ry + initDy + dy, patch);
                if (s < bestSad) {
                    bestSad = s;
                    bestDx = initDx + dx;
                    bestDy = initDy + dy;
                }
            }
        }
        sx = float(bestDx);
        sy = float(bestDy);
        // Fit on the L2 window: SSD is parabolic at the minimum where SAD is V-shaped.
        uint64_t win[5][5];
        for (int j = -2; j <= 2; ++j) {
            for (int i = -2; i <= 2; ++i) {
                win[j + 2][i + 2] = patchSsd(refPlane, altPlane, pw, ph,
                                             rx, ry, rx + bestDx + i, ry + bestDy + j, patch);
            }
        }
        float ux = 0, uy = 0;
        if (subpixelVertex(win, ux, uy)) {
            sx += ux;
            sy += uy;
        }
    };

    auto worker = [&](int tIdx) {
        const int tyStart = (tilesY * tIdx) / kNumThreads;
        const int tyEnd = (tilesY * (tIdx + 1)) / kNumThreads;

        for (int ty = tyStart; ty < tyEnd; ++ty) {
            for (int tx = 0; tx < tilesX; ++tx) {
                const int rx0 = std::min(tx * kTileSizeHalf, refPyr.w0 - kTileSizeHalf);
                const int ry0 = std::min(ty * kTileSizeHalf, refPyr.h0 - kTileSizeHalf);

                // Level 2 coarse search: radius 6 => +/-48 full-res pixels
                const int rx2 = std::min(rx0 / 4, refPyr.w2 - 8);
                const int ry2 = std::min(ry0 / 4, refPyr.h2 - 8);
                float sx = 0, sy = 0;
                refinePlane(refPyr.l2.data(), altPyr.l2.data(), refPyr.w2, refPyr.h2,
                            8, rx2, ry2, 0, 0, 6, sx, sy);

                // Level 1 refinement: radius 3 around 2x the coarse estimate, so
                // a residual coarse error cannot strand the fine search.
                const int rx1 = std::min(rx0 / 2, refPyr.w1 - 8);
                const int ry1 = std::min(ry0 / 2, refPyr.h1 - 8);
                const int initDx1 = int(std::lround(sx * 2.f));
                const int initDy1 = int(std::lround(sy * 2.f));
                refinePlane(refPyr.l1.data(), altPyr.l1.data(), refPyr.w1, refPyr.h1,
                            8, rx1, ry1, initDx1, initDy1, 3, sx, sy);

                // Level 0 fine search: radius 2 around 2x the level-1 estimate
                const int initDx0 = int(std::lround(sx * 2.f));
                const int initDy0 = int(std::lround(sy * 2.f));
                refinePlane(refPyr.l0.data(), altPyr.l0.data(), refPyr.w0, refPyr.h0,
                            kTileSizeHalf, rx0, ry0, initDx0, initDy0, 2, sx, sy);

                outShifts[static_cast<size_t>(ty) * tilesX + tx] = {sx, sy};
            }
        }
    };

    m55::parallel(worker);
}

// ---------------------------------------------------------------------------
// Phase 3: Luminance-Domain 4-Level Laplacian Exposure Fusion (HDR+ LTM)
// ---------------------------------------------------------------------------

inline float linearToSrgb(float x) {
    float c = std::clamp(x, 0.0f, 1.0f);
    return (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
}

inline float filmicTone(float x) {
    float e = std::max(0.0f, x);
    float m = (e * (2.51f * e + 0.03f)) / (e * (2.43f * e + 0.59f) + 0.14f);
    return std::clamp(m, 0.0f, 1.0f);
}

void downsampleFloat2x(const float* src, int sw, int sh, float* dst, int dw, int dh) {
    auto worker = [&](int tIdx) {
        const int yStart = (dh * tIdx) / kNumThreads;
        const int yEnd = (dh * (tIdx + 1)) / kNumThreads;
        for (int y = yStart; y < yEnd; ++y) {
            const int sy0 = y * 2;
            const int sy1 = std::min(sy0 + 1, sh - 1);
            const float* r0 = src + static_cast<size_t>(sy0) * sw;
            const float* r1 = src + static_cast<size_t>(sy1) * sw;
            float* out = dst + static_cast<size_t>(y) * dw;
            int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
            for (; x + 4 <= dw && 2 * x + 8 <= sw; x += 4) {
                const float32x4x2_t a = vld2q_f32(r0 + 2 * x);
                const float32x4x2_t b = vld2q_f32(r1 + 2 * x);
                const float32x4_t s = vaddq_f32(
                    vaddq_f32(a.val[0], a.val[1]), vaddq_f32(b.val[0], b.val[1]));
                vst1q_f32(out + x, vmulq_f32(s, vdupq_n_f32(0.25f)));
            }
#endif
            for (; x < dw; ++x) {
                const int sx0 = x * 2;
                const int sx1 = std::min(sx0 + 1, sw - 1);
                out[x] = 0.25f * (r0[sx0] + r0[sx1] + r1[sx0] + r1[sx1]);
            }
        }
    };
    m55::parallel(worker);
}

void upsampleFloatBilinear(const float* src, int sw, int sh, float* dst, int dw, int dh) {
    auto worker = [&](int tIdx) {
        const int yStart = (dh * tIdx) / kNumThreads;
        const int yEnd = (dh * (tIdx + 1)) / kNumThreads;
        const float scaleX = static_cast<float>(sw) / static_cast<float>(dw);
        const float scaleY = static_cast<float>(sh) / static_cast<float>(dh);
        for (int y = yStart; y < yEnd; ++y) {
            float fy = (static_cast<float>(y) + 0.5f) * scaleY - 0.5f;
            int y0 = std::clamp(static_cast<int>(std::floor(fy)), 0, sh - 1);
            int y1 = std::min(y0 + 1, sh - 1);
            float wy = std::clamp(fy - static_cast<float>(y0), 0.0f, 1.0f);
            const float* r0 = src + static_cast<size_t>(y0) * sw;
            const float* r1 = src + static_cast<size_t>(y1) * sw;
            float* out = dst + static_cast<size_t>(y) * dw;
            for (int x = 0; x < dw; ++x) {
                float fx = (static_cast<float>(x) + 0.5f) * scaleX - 0.5f;
                int x0 = std::clamp(static_cast<int>(std::floor(fx)), 0, sw - 1);
                int x1 = std::min(x0 + 1, sw - 1);
                float wx = std::clamp(fx - static_cast<float>(x0), 0.0f, 1.0f);
                float top = r0[x0] + (r0[x1] - r0[x0]) * wx;
                float bot = r1[x0] + (r1[x1] - r1[x0]) * wx;
                out[x] = top + (bot - top) * wy;
            }
        }
    };
    m55::parallel(worker);
}

inline bool hasDynamicBlack(const int* levels, int scalar) {
    return levels && (levels[0] != scalar || levels[1] != scalar ||
                      levels[2] != scalar || levels[3] != scalar);
}

// Night frames share exposure, so only the driver black offset is removed
// when an alternate is compared with or merged into the reference frame.
inline float nightAltInReferenceBlackSpace(float altRaw, float refBlack, float altBlack) {
    return altRaw + (refBlack - altBlack);
}

inline void renderDemosaicQuad(const uint16_t* raw, int w, int h, int x, int y,
                               int blackLevel, const int* blackLevels, int whiteLevel,
                               float invRange, float& r, float& g, float& b) {
    if (hasDynamicBlack(blackLevels, blackLevel)) {
        m55::demosaicQuadDynamic(raw, w, h, x, y, blackLevels, whiteLevel, r, g, b);
    } else {
        m55::demosaicQuad(raw, w, h, x, y, blackLevel, invRange, r, g, b);
    }
}

// Clip strengths per channel, examining exactly the Bayer sites demosaicQuad
// reads (GBRG quad at the even coordinate (px, py); mirror at the border).
// clipPlane carries per-site soft strengths 0..255 from multi-frame fusion
// (a site is only untrustworthy when every frame's sample was clipped);
// null means detect from the merged raw directly (docs/research-pass-4.md §1.3).
m55::ClipStrength clipStrengthsAt(const uint16_t* raw, const uint8_t* clipPlane,
                                  int w, int h, int px, int py,
                                  int blackLevel, int whiteLevel,
                                  const int* blackLevels = nullptr) {
    auto mirror = [](int v, int n) { return v < 0 ? -v : (v >= n ? 2 * n - 2 - v : v); };
    auto siteS = [&](int sx, int sy) {
        const int mx = mirror(sx, w);
        const int my = mirror(sy, h);
        if (clipPlane != nullptr) {
            return clipPlane[static_cast<size_t>(my) * w + mx] * (1.0f / 255.0f);
        }
        const int channel = (my & 1) * 2 + (mx & 1);
        const int black = blackLevels ? blackLevels[channel] : blackLevel;
        return m55::clipStrengthOf(raw[static_cast<size_t>(my) * w + mx], black, whiteLevel);
    };
    m55::ClipStrength s;
    s.r = siteS(px, py + 1);
    s.g = 0.5f * (siteS(px, py) + siteS(px + 1, py + 1));
    s.b = siteS(px + 1, py);
    return s;
}

void renderPreviewLocalToneMap(
    const uint16_t* mergedRaw,
    int width,
    int height,
    int blackLevel,
    int whiteLevel,
    float rGain,
    float gGain,
    float bGain,
    const m55::ShadingField& shading,
    const m55::ColorMatrix& ccm,
    const uint8_t* clipPlane,
    uint8_t* outRgba,
    const int* blackLevels = nullptr
) {
    const int pw = width / 2;
    const int ph = height / 2;
    const size_t n0 = static_cast<size_t>(pw) * ph;
    const float invRange = 1.0f / static_cast<float>(std::max(1, whiteLevel - blackLevel));

    // Level 0 virtual exposures (luminance domain): short (highlight-safe) & long (shadow-lift)
    std::vector<float> eShort0(n0);
    std::vector<float> eLong0(n0);
    std::vector<float> wShort0(n0);

    {
        auto worker = [&](int tIdx) {
            const int yStart = (ph * tIdx) / kNumThreads;
            const int yEnd = (ph * (tIdx + 1)) / kNumThreads;
            for (int py = yStart; py < yEnd; ++py) {

                const size_t rowOff = static_cast<size_t>(py) * pw;
                auto emitQuad = [&](int px, float r, float g, float b) {
                    const int x = px * 2;
                    m55::applyQuadShading(shading, x, py*2, r, g, b);
                    r*=rGain; g*=gGain; b*=bGain;
                    m55::highlightChromaRollOff(r, g, b,
                                 clipStrengthsAt(mergedRaw, clipPlane, width, height, x, py * 2,
                                                 blackLevel, whiteLevel, blackLevels));
                    m55::applyColor(ccm, r, g, b);

                    float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;

                    // Short exposure (1.15x) preserves highlights; long exposure (3.4x) lifts night shadows
                    float sVal = linearToSrgb(filmicTone(lum * 1.15f));
                    float lVal = linearToSrgb(filmicTone(lum * 3.40f));

                    // Mertens well-exposedness Gaussian weight centered at 0.50 (sigma = 0.22)
                    float ds = sVal - 0.50f;
                    float dl = lVal - 0.50f;
                    float ws = std::exp(-(ds * ds) / 0.0968f) + 1e-4f;
                    float wl = std::exp(-(dl * dl) / 0.0968f) + 1e-4f;
                    // Extra protection for bright highlights so lamps don't blow out
                    if (lum > 0.35f) ws *= 1.8f;

                    eShort0[rowOff + px] = sVal;
                    eLong0[rowOff + px] = lVal;
                    wShort0[rowOff + px] = ws / (ws + wl);
                };
                // Pass-6 plane row demosaic for interior 8-quad chunks
                // (docs/research-pass-6.md §2.1); borders/tails keep the
                // shipped per-quad scalar path.
                for (int px = 0; px < pw; ) {
                    const int x = px * 2;
                    if (!hasDynamicBlack(blackLevels, blackLevel) && px + 8 <= pw && m55::quadRow8InBounds(width, height, x, py * 2)) {
                        float rr[8], gg[8], bb[8];
                        m55::demosaicQuadRow8(mergedRaw, width, x, py * 2,
                                              blackLevel, invRange, rr, gg, bb);
                        for (int k = 0; k < 8; ++k) emitQuad(px + k, rr[k], gg[k], bb[k]);
                        px += 8;
                    } else {
                        float r, g, b;
                        renderDemosaicQuad(mergedRaw, width, height, x, py * 2, blackLevel, blackLevels, whiteLevel, invRange, r, g, b);
                        emitQuad(px, r, g, b);
                        ++px;
                    }
                }
            }
        };
        m55::parallel(worker);
    }

    // 4-level Gaussian pyramid dimensions
    constexpr int kLevels = 4;
    int lw[kLevels], lh[kLevels];
    lw[0] = pw;
    lh[0] = ph;
    for (int k = 1; k < kLevels; ++k) {
        lw[k] = std::max(1, lw[k - 1] / 2);
        lh[k] = std::max(1, lh[k - 1] / 2);
    }

    std::vector<float> gS[kLevels], gL[kLevels], gW[kLevels];
    gS[0] = std::move(eShort0);
    gL[0] = std::move(eLong0);
    gW[0] = std::move(wShort0);

    for (int k = 1; k < kLevels; ++k) {
        const size_t nk = static_cast<size_t>(lw[k]) * lh[k];
        gS[k].resize(nk);
        gL[k].resize(nk);
        gW[k].resize(nk);
        downsampleFloat2x(gS[k - 1].data(), lw[k - 1], lh[k - 1], gS[k].data(), lw[k], lh[k]);
        downsampleFloat2x(gL[k - 1].data(), lw[k - 1], lh[k - 1], gL[k].data(), lw[k], lh[k]);
        downsampleFloat2x(gW[k - 1].data(), lw[k - 1], lh[k - 1], gW[k].data(), lw[k], lh[k]);
    }

    // Blend coarsest base level
    std::vector<float> fused(static_cast<size_t>(lw[kLevels - 1]) * lh[kLevels - 1]);
    {
        const size_t nb = fused.size();
        const float* sB = gS[kLevels - 1].data();
        const float* lB = gL[kLevels - 1].data();
        const float* wB = gW[kLevels - 1].data();
        for (size_t i = 0; i < nb; ++i) {
            float w = wB[i];
            fused[i] = w * sB[i] + (1.0f - w) * lB[i];
        }
    }

    // Collapse Laplacian pyramid from level kLevels-2 down to 0
    for (int k = kLevels - 2; k >= 0; --k) {
        const size_t nk = static_cast<size_t>(lw[k]) * lh[k];
        std::vector<float> upFused(nk);
        std::vector<float> upS(nk);
        std::vector<float> upL(nk);
        upsampleFloatBilinear(fused.data(), lw[k + 1], lh[k + 1], upFused.data(), lw[k], lh[k]);
        upsampleFloatBilinear(gS[k + 1].data(), lw[k + 1], lh[k + 1], upS.data(), lw[k], lh[k]);
        upsampleFloatBilinear(gL[k + 1].data(), lw[k + 1], lh[k + 1], upL.data(), lw[k], lh[k]);

        const float* curS = gS[k].data();
        const float* curL = gL[k].data();
        const float* curW = gW[k].data();
        // Slight local contrast boost on fine detail band (k == 0)
        const float detailGain = (k == 0) ? 1.08f : 1.0f;

        auto worker = [&](int tIdx) {
            const size_t start = (nk * tIdx) / kNumThreads;
            const size_t end = (nk * (tIdx + 1)) / kNumThreads;
            for (size_t i = start; i < end; ++i) {
                float lapS = curS[i] - upS[i];
                float lapL = curL[i] - upL[i];
                float w = curW[i];
                float lapFused = (w * lapS + (1.0f - w) * lapL) * detailGain;
                upFused[i] = std::clamp(upFused[i] + lapFused, 0.0f, 1.0f);
            }
        };
        m55::parallel(worker);

        fused = std::move(upFused);
        gS[k + 1].clear();
        gL[k + 1].clear();
        gW[k + 1].clear();
    }

    // Reconstruct color RGB from fused sRGB luminance while preserving natural chromaticity
    auto colorWorker = [&](int tIdx) {
        const int yStart = (ph * tIdx) / kNumThreads;
        const int yEnd = (ph * (tIdx + 1)) / kNumThreads;
        for (int py = yStart; py < yEnd; ++py) {

            const float* fRow = fused.data() + static_cast<size_t>(py) * pw;
            uint8_t* dst = outRgba + static_cast<size_t>(py) * pw * 4;
            auto emitQuad = [&](int px, float r, float g, float b) {
                const int x = px * 2;
                m55::applyQuadShading(shading, x, py*2, r, g, b);
                r*=rGain; g*=gGain; b*=bGain;
                m55::highlightChromaRollOff(r, g, b,
                                 clipStrengthsAt(mergedRaw, clipPlane, width, height, x, py * 2,
                                                 blackLevel, whiteLevel, blackLevels));
                m55::applyColor(ccm, r, g, b);

                float lumLin = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                float targetSrgb = fRow[px];
                // Invert sRGB roughly (pow 2.2) to get target linear luminance ratio
                float targetLin = std::pow(targetSrgb, 2.2f);
                float ratio = (lumLin > 1e-5f) ? (targetLin / lumLin) : 0.0f;
                // Cap gain in extreme dark noise floor to avoid chroma speckle
                ratio = std::min(ratio, 4.5f);

                float rOut = linearToSrgb(r * ratio);
                float gOut = linearToSrgb(g * ratio);
                float bOut = linearToSrgb(b * ratio);

                dst[px * 4 + 0] = static_cast<uint8_t>(std::clamp(rOut * 255.0f + 0.5f, 0.0f, 255.0f));
                dst[px * 4 + 1] = static_cast<uint8_t>(std::clamp(gOut * 255.0f + 0.5f, 0.0f, 255.0f));
                dst[px * 4 + 2] = static_cast<uint8_t>(std::clamp(bOut * 255.0f + 0.5f, 0.0f, 255.0f));
                dst[px * 4 + 3] = 255;
            };
            for (int px = 0; px < pw; ) {
                const int x = px * 2;
                if (!hasDynamicBlack(blackLevels, blackLevel) && px + 8 <= pw && m55::quadRow8InBounds(width, height, x, py * 2)) {
                    float rr[8], gg[8], bb[8];
                    m55::demosaicQuadRow8(mergedRaw, width, x, py * 2,
                                          blackLevel, invRange, rr, gg, bb);
                    for (int k = 0; k < 8; ++k) emitQuad(px + k, rr[k], gg[k], bb[k]);
                    px += 8;
                } else {
                    float r, g, b;
                    renderDemosaicQuad(mergedRaw, width, height, x, py * 2, blackLevel, blackLevels, whiteLevel, invRange, r, g, b);
                    emitQuad(px, r, g, b);
                    ++px;
                }
            }
        }
    };
    m55::parallel(colorWorker);
}

// Fast global filmic fallback (Phase 2 curve, selectable via LTM toggle)
void renderPreviewGlobalFilmic(
    const uint16_t* mergedRaw,
    int width,
    int height,
    int blackLevel,
    int whiteLevel,
    float rGain,
    float gGain,
    float bGain,
    const m55::ShadingField& shading,
    const m55::ColorMatrix& ccm,
    const uint8_t* clipPlane,
    uint8_t* outRgba,
    const int* blackLevels = nullptr
) {
    const int pw = width / 2;
    const int ph = height / 2;
    const float invRange = 1.0f / static_cast<float>(std::max(1, whiteLevel - blackLevel));

    constexpr int kLutSize = 4096;
    uint8_t gammaLut[kLutSize];
    for (int i = 0; i < kLutSize; ++i) {
        float x = static_cast<float>(i) / static_cast<float>(kLutSize - 1);
        float srgb = linearToSrgb(filmicTone(x * 1.45f));
        gammaLut[i] = static_cast<uint8_t>(std::clamp(srgb * 255.0f + 0.5f, 0.0f, 255.0f));
    }

    auto worker = [&](int tIdx) {
        const int yStart = (ph * tIdx) / kNumThreads;
        const int yEnd = (ph * (tIdx + 1)) / kNumThreads;
        for (int py = yStart; py < yEnd; ++py) {

            uint8_t* dst = outRgba + static_cast<size_t>(py) * pw * 4;
            auto emitQuad = [&](int px, float r, float g, float b) {
                int x = px * 2;
                m55::applyQuadShading(shading, x, py*2, r, g, b);
                r*=rGain; g*=gGain; b*=bGain;
                m55::highlightChromaRollOff(r, g, b,
                                 clipStrengthsAt(mergedRaw, clipPlane, width, height, x, py * 2,
                                                 blackLevel, whiteLevel, blackLevels));
                m55::applyColor(ccm, r, g, b);

                int ri = std::clamp(static_cast<int>(r * (kLutSize - 1)), 0, kLutSize - 1);
                int gi = std::clamp(static_cast<int>(g * (kLutSize - 1)), 0, kLutSize - 1);
                int bi = std::clamp(static_cast<int>(b * (kLutSize - 1)), 0, kLutSize - 1);

                dst[px * 4 + 0] = gammaLut[ri];
                dst[px * 4 + 1] = gammaLut[gi];
                dst[px * 4 + 2] = gammaLut[bi];
                dst[px * 4 + 3] = 255;
            };
            for (int px = 0; px < pw; ) {
                const int x = px * 2;
                if (!hasDynamicBlack(blackLevels, blackLevel) && px + 8 <= pw && m55::quadRow8InBounds(width, height, x, py * 2)) {
                    float rr[8], gg[8], bb[8];
                    m55::demosaicQuadRow8(mergedRaw, width, x, py * 2,
                                          blackLevel, invRange, rr, gg, bb);
                    for (int k = 0; k < 8; ++k) emitQuad(px + k, rr[k], gg[k], bb[k]);
                    px += 8;
                } else {
                    float r, g, b;
                    renderDemosaicQuad(mergedRaw, width, height, x, py * 2, blackLevel, blackLevels, whiteLevel, invRange, r, g, b);
                    emitQuad(px, r, g, b);
                    ++px;
                }
            }
        }
    };

    m55::parallel(worker);
}

// Render-time parameters shared by the Night merge and the AEB bracket fusion.
struct RenderParams {
    float rGain = 1.f;
    float gGain = 1.f;
    float bGain = 1.f;
    m55::ColorMatrix ccm;
    m55::ShadingField shading;
};

bool parseRenderParams(JNIEnv* env, jfloat rGain, jfloat gGain, jfloat bGain,
                       jfloatArray colorMatrix, jfloatArray shadingGains,
                       jint shadingW, jint shadingH, int activeW, int activeH,
                       RenderParams& out) {
    for (float gain : {rGain, gGain, bGain}) {
        if (!std::isfinite(gain) || gain <= 0.f || gain > 8.f) return false;
    }
    out.rGain = rGain;
    out.gGain = gGain;
    out.bGain = bGain;
    if (colorMatrix) {
        const jsize n = env->GetArrayLength(colorMatrix);
        if (n == 9) {
            float m[9];
            env->GetFloatArrayRegion(colorMatrix, 0, 9, m);
            for (float v : m) {
                if (!std::isfinite(v) || v < -4.f || v > 8.f) return false;
            }
            std::copy(m, m + 9, out.ccm.m);
        } else if (n != 0) {
            return false;
        }
    }
    if (shadingGains) {
        const jsize n = env->GetArrayLength(shadingGains);
        if (n == 0) return true;
        if (shadingW < 2 || shadingW > 64 || shadingH < 2 || shadingH > 64 ||
            n != shadingW * shadingH * 4) return false;
        out.shading.cols = shadingW;
        out.shading.rows = shadingH;
        out.shading.activeW = activeW;
        out.shading.activeH = activeH;
        out.shading.gains.resize(static_cast<size_t>(n));
        env->GetFloatArrayRegion(shadingGains, 0, n, out.shading.gains.data());
        for (float v : out.shading.gains) {
            if (!std::isfinite(v) || v < 0.5f || v > 8.f) return false;
        }
    }
    return true;
}

// frameCalibration packs numFrames*5 floats: four CFA black levels in
// SENSOR_DYNAMIC_BLACK_LEVEL order (row-major 2x2 tile) then the white level.
// Empty means "use the static session levels".
bool parseFrameCalibration(JNIEnv* env, jfloatArray frameCalibration, int numFrames,
                           int staticBlack, int staticWhite,
                           float blacks[][4], int* whites) {
    if (numFrames < 1 || numFrames > kMaxFrames) return false;
    const bool hasCalibration = frameCalibration && env->GetArrayLength(frameCalibration) != 0;
    if (!hasCalibration) {
        if (staticBlack < 0 || staticBlack > 256 || staticWhite < 2 || staticWhite > 1023 ||
            staticBlack >= staticWhite) return false;
        for (int f = 0; f < numFrames; ++f) {
            for (int c = 0; c < 4; ++c) blacks[f][c] = float(staticBlack);
            whites[f] = staticWhite;
        }
        return true;
    }
    const jsize n = env->GetArrayLength(frameCalibration);
    if (n != numFrames * 5) return false;
    float cal[kMaxFrames * 5];
    env->GetFloatArrayRegion(frameCalibration, 0, n, cal);
    for (int f = 0; f < numFrames; ++f) {
        const float wLevel = cal[f * 5 + 4];
        if (!std::isfinite(wLevel) || wLevel < 2.f || wLevel > 1023.f) return false;
        const int whiteInt = int(wLevel + .5f);
        if (whiteInt < 2 || whiteInt > 1023) return false;
        for (int c = 0; c < 4; ++c) {
            const float b = cal[f * 5 + c];
            if (!std::isfinite(b) || b < 0.f || b > 256.f || b >= wLevel) return false;
            const int blackInt = int(b + .5f);
            if (blackInt >= whiteInt) return false;
            blacks[f][c] = b;
        }
        whites[f] = whiteInt;
    }
    // A complete per-frame calibration supersedes the scalar session fallback;
    // this matters when a driver exposes a non-uniform CFA black pattern.
    return true;
}

// noiseProfiles packs numFrames*8 floats: four (S,O) pairs in CFA tile order.
void parseNoiseProfiles(JNIEnv* env, jfloatArray noiseProfiles, int numFrames,
                        float noise[][8], bool* calibrated) {
    for (int f = 0; f < numFrames; ++f) calibrated[f] = false;
    if (!noiseProfiles || env->GetArrayLength(noiseProfiles) != numFrames * 8) return;
    env->GetFloatArrayRegion(noiseProfiles, 0, numFrames * 8, &noise[0][0]);
    for (int f = 0; f < numFrames; ++f) {
        calibrated[f] = true;
        for (int k = 0; k < 8; ++k) {
            calibrated[f] &= std::isfinite(noise[f][k]) && noise[f][k] >= 0.f && noise[f][k] <= 1.f;
        }
    }
}

// ---------------------------------------------------------------------------
// Pass-6 global exposure-drift compensation (docs/research-pass-6.md §2.2).
// Handheld brackets routinely carry 1-3% AE/shutter jitter between the
// reported ns*ISO exposure unit and the exposure the HAL applied. The
// pass-5 coherent gate cannot tell that from coherent motion: a +3%
// residual gain is a same-sign difference in every 8x8 sub-block, so z
// saturates and the alternate is rejected everywhere (pass 5 measured the
// 3%-drift scene fused-vs-ref 4.7 -> 0.0 DN — i.e. no fusion at all).
//
// Estimate the residual gain g with vAltNominal ~= g * vRef on aligned,
// clean-midtone samples only (own-frame fractions uRef in [0.08, 0.70],
// uAlt in [0.02, 0.88], so clipped samples never enter in either frame):
// stage 1 is the median ratio (motion-proof while moving content covers
// <50% of valid samples), stage 2 is the inlier ratio-of-sums
// sum(vAlt)/sum(vRef) over |r-median| <= clamp(4*MAD, 0.03, 0.15), whose
// sums cancel zero-mean noise in both frames. Returns 1.0 (no
// correction, pass-5 behaviour) when there are <1000 valid samples, the
// inlier fraction is <25%, or the estimate is not finite; accepted gains
// are clamped to [0.85, 1.15] vs the nominal EV step. The caller applies
// g only inside fuseBracket (deghost gates + fusion sum); input frames
// and saved DNGs are never modified.
// ---------------------------------------------------------------------------
float estimateResidualExposureGain(
    const uint16_t* refFrame,
    const uint16_t* altFrame,
    int w,
    int h,
    const float refBlack[4],
    const float altBlack[4],
    int refWhite,
    int altWhite,
    float nominalScale,
    const std::vector<Shift2D>& shifts,
    int tilesX,
    int tilesY
) {
    if (!refFrame || !altFrame || w <= 0 || h <= 0 ||
        !(nominalScale > 0.f) || tilesX <= 0 || tilesY <= 0 ||
        shifts.size() != static_cast<size_t>(tilesX) * tilesY) {
        return 1.f;
    }
    struct Taps { int ox = 0, oy = 0; float fx = 0.f, fy = 0.f; };
    std::vector<Taps> taps(shifts.size());
    for (size_t i = 0; i < shifts.size(); ++i) {
        m55::subpixelTaps(shifts[i].dx * 2.f, taps[i].ox, taps[i].fx);
        m55::subpixelTaps(shifts[i].dy * 2.f, taps[i].oy, taps[i].fy);
    }
    constexpr int kStride = 4;
    constexpr int kFullTile = kTileSizeHalf * 2;
    auto sampleValid = [&](int x, int y, float& vRef, float& vAltNom) {
        const int tx = std::min(x / kFullTile, tilesX - 1);
        const int ty = std::min(y / kFullTile, tilesY - 1);
        const Taps& t = taps[static_cast<size_t>(ty) * tilesX + tx];
        if (x + t.ox < 0 || y + t.oy < 0 || x + t.ox + 2 >= w || y + t.oy + 2 >= h)
            return false;
        const int channel = (y % 2) * 2 + x % 2;
        const float refRange = float(refWhite) - refBlack[channel];
        const float altRange = float(altWhite) - altBlack[channel];
        if (!(refRange > 0.f) || !(altRange > 0.f)) return false;
        float varFactor;
        const float altRaw = m55::sampleSubpixel(
            altFrame, w, x, y, t.ox, t.oy, t.fx, t.fy, varFactor);
        vRef = float(refFrame[static_cast<size_t>(y) * w + x]) - refBlack[channel];
        const float altSignal = altRaw - altBlack[channel];
        vAltNom = altSignal / nominalScale;
        const float uRef = vRef / refRange;
        const float uAlt = altSignal / altRange;
        return std::isfinite(vRef) && std::isfinite(vAltNom) &&
               uRef >= 0.08f && uRef <= 0.70f && uAlt >= 0.02f && uAlt <= 0.88f &&
               vRef > 0.f && vAltNom > 0.f;
    };

    std::vector<float> ratios;
    ratios.reserve(static_cast<size_t>((w + kStride - 1) / kStride) *
                   ((h + kStride - 1) / kStride));
    for (int y = 0; y < h; y += kStride) {
        for (int x = 0; x < w; x += kStride) {
            float vRef, vAltNom;
            if (sampleValid(x, y, vRef, vAltNom)) ratios.push_back(vAltNom / vRef);
        }
    }
    if (ratios.size() < 1000) return 1.f;
    const size_t mid = ratios.size() / 2;
    std::nth_element(ratios.begin(), ratios.begin() + mid, ratios.end());
    const float median = ratios[mid];
    if (!std::isfinite(median) || !(median > 0.f)) return 1.f;
    for (float& r : ratios) r = std::abs(r - median);
    std::nth_element(ratios.begin(), ratios.begin() + mid, ratios.end());
    const float mad = ratios[mid];
    if (!std::isfinite(mad)) return 1.f;
    const float band = std::clamp(4.f * mad, 0.03f, 0.15f);

    double sumRef = 0.0, sumAlt = 0.0;
    long valid = 0, inliers = 0;
    for (int y = 0; y < h; y += kStride) {
        for (int x = 0; x < w; x += kStride) {
            float vRef, vAltNom;
            if (!sampleValid(x, y, vRef, vAltNom)) continue;
            ++valid;
            if (std::abs(vAltNom / vRef - median) <= band) {
                ++inliers;
                sumRef += vRef;
                sumAlt += vAltNom;
            }
        }
    }
    if (valid < 1000 || inliers * 4 < valid || !(sumRef > 0.0)) return 1.f;
    const float gain = float(sumAlt / sumRef);
    if (!std::isfinite(gain)) return 1.f;
    return std::clamp(gain, 0.85f, 1.15f);
}

// Real AEB bracket fusion: three RAW brackets (index 1 = reference) with known
// exposure units. Exposure-normalize into the reference's black/white space,
// align alternates to the reference with the sub-pixel tile aligner, deghost
// against the reference with a noise-aware Tukey gate, and fuse in linear space
// with Mertens-style well-exposedness x inverse-variance weights (short frame
// rescues highlights, long frame lifts shadows). This fuses real bracket
// frames; it is not a Debevec radiance map and recovers no absolute radiance.
bool fuseBracket(
    const uint16_t* frames[3],
    int w,
    int h,
    const float blacks[3][4],
    const int whites[3],
    const float exposures[3],
    const float noise[3][8],
    const bool calibrated[3],
    float noiseSigma,
    const RenderParams& params,
    bool useLocalToneMapping,
    uint16_t* fusedRaw,
    uint8_t* outRgba
) {
    constexpr int kRef = 1;
    for (int f = 0; f < 3; ++f) {
        if (!frames[f] || !std::isfinite(exposures[f]) || exposures[f] <= 0.f) return false;
    }
    // Exposure scale of each frame relative to the reference (ns * ISO).
    float scale[3];
    for (int f = 0; f < 3; ++f) scale[f] = exposures[f] / exposures[kRef];
    if (!(scale[0] > 0.f) || !(scale[2] > 0.f) || scale[0] > 64.f || scale[2] > 64.f) return false;

    const int refBlack = int((blacks[kRef][0] + blacks[kRef][1] + blacks[kRef][2] + blacks[kRef][3]) * .25f + .5f);
    int refBlackLevels[4];
    for (int ch = 0; ch < 4; ++ch) refBlackLevels[ch] = int(blacks[kRef][ch] + .5f);
    const int whiteLvl = whites[kRef];
    Pyramid refPyr = buildPyramid(frames[kRef], w, h, refBlack);
    const int tilesX = (refPyr.w0 + kTileSizeHalf - 1) / kTileSizeHalf;
    const int tilesY = (refPyr.h0 + kTileSizeHalf - 1) / kTileSizeHalf;
    std::vector<std::vector<Shift2D>> shifts(2);
    for (int f : {0, 2}) {
        // SAD matching across differently-exposed content is biased (scaled
        // gradients do not share an argmin), so align on the alternative frame
        // normalized into the reference's exposure and black space.
        std::vector<uint16_t> norm(static_cast<size_t>(w) * h);
        const float invScale = 1.f / scale[f];
        for (int y = 0; y < h; ++y) {
            const uint16_t* srcRow = frames[f] + static_cast<size_t>(y) * w;
            uint16_t* dstRow = norm.data() + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                const int channel = (y % 2) * 2 + x % 2;
                // A clipped sample is only a lower bound on its radiance, so
                // the exposure-normalized value must not exceed the reference
                // clip ceiling: otherwise the alignment matches a flat clipped
                // block against background (SAD 2877 vs 767 per sample) and
                // ghosts it into the fused output.
                const float v = (float(srcRow[x]) - blacks[f][channel]) * invScale + float(refBlack);
                dstRow[x] = uint16_t(std::clamp(v, 0.f, float(whites[kRef])));
            }
        }
        Pyramid altPyr = buildPyramid(norm.data(), w, h, refBlack);
        alignFrameTiles(refPyr, altPyr, tilesX, tilesY, shifts[f == 0 ? 0 : 1]);
    }

    // Pass-6 drift compensation: estimate each alternate's residual gain
    // vs its nominal exposure scale on the aligned frames, before any
    // deghost comparison runs (docs/research-pass-6.md §2.2). Alignment
    // above intentionally keeps the nominal scale. correctedScale is
    // used only inside the fusion worker below (block gate, per-sample
    // gate, weights and fused value); frames and DNGs are untouched.
    float correctedScale[3]{scale[0], scale[1], scale[2]};
    for (int f : {0, 2}) {
        const float gain = estimateResidualExposureGain(
            frames[kRef], frames[f], w, h, blacks[kRef], blacks[f],
            whites[kRef], whites[f], scale[f], shifts[f == 0 ? 0 : 1],
            tilesX, tilesY);
        correctedScale[f] = scale[f] * gain;
    }

    const float fallbackVar = std::max(25.f, noiseSigma * noiseSigma);
    const float eps = 1e-6f;
    // Per-site soft clip strengths for the renderers (docs/research-pass-4.md §1.3).
    std::vector<uint8_t> clipPlane(static_cast<size_t>(w) * h, 0);

    auto fusionWorker = [&](int tIdx) {
        const int tyStart = (tilesY * tIdx) / kNumThreads;
        const int tyEnd = (tilesY * (tIdx + 1)) / kNumThreads;
        const int fullTile = kTileSizeHalf * 2;
        for (int ty = tyStart; ty < tyEnd; ++ty) {
            const int y0 = ty * fullTile;
            const int y1 = std::min(y0 + fullTile, h);
            for (int tx = 0; tx < tilesX; ++tx) {
                const int x0 = tx * fullTile;
                const int x1 = std::min(x0 + fullTile, w);
                const size_t tileIdx = static_cast<size_t>(ty) * tilesX + tx;

                int ox[3]{}, oy[3]{};
                float fx[3]{}, fy[3]{};
                bool usable[3]{true, true, true};
                for (int f : {0, 2}) {
                    const Shift2D s = shifts[f == 0 ? 0 : 1][tileIdx];
                    m55::subpixelTaps(s.dx * 2.f, ox[f], fx[f]);
                    m55::subpixelTaps(s.dy * 2.f, oy[f], fy[f]);
                    if (x0 + ox[f] < 0 || y0 + oy[f] < 0 ||
                        x1 + ox[f] + 2 > w || y1 + oy[f] + 2 > h) {
                        usable[f] = false;
                    }
                }

                // Pass-5 coherent-patch deghost gate (docs/research-pass-5.md
                // S2.2): per 8x8 sub-block and alternate frame, aggregate the
                // exposure-normalized differences from the reference. The mean
                // difference has noise sigma sqrt(sumVar)/N, so
                // z = sumDiff/sqrt(sumVar) exposes coherent motion far below
                // the per-sample Tukey cutoff while static noise averages to
                // z ~ 0. The squared Tukey gate on z is stored per sub-block
                // and applied only where the reference sample is valid (the
                // same condition as the per-sample gate below).
                constexpr int kSub = 8;
                constexpr int kSubN = (kTileSizeHalf * 2 + kSub - 1) / kSub; // <= 4 per axis
                float blockGate[2][kSubN][kSubN];
                for (int a = 0; a < 2; ++a) {
                    float subDiff[kSubN][kSubN]{};
                    float subVar[kSubN][kSubN]{};
                    const int f = a == 0 ? 0 : 2;
                    if (usable[f]) {
                        for (int y = y0; y < y1; ++y) {
                            const uint16_t* rRow = frames[kRef] + static_cast<size_t>(y) * w;
                            for (int x = x0; x < x1; ++x) {
                                const int channel = (y % 2) * 2 + x % 2;
                                const float refRaw = float(rRow[x]);
                                const float refBlackCh = blacks[kRef][channel];
                                const float refRange = float(whiteLvl) - refBlackCh;
                                float varFactor;
                                const float altRaw = m55::sampleSubpixel(
                                    frames[f], w, x, y, ox[f], oy[f], fx[f], fy[f], varFactor);
                                const float altBlackCh = blacks[f][channel];
                                const float altRange = float(whites[f]) - altBlackCh;
                                float varAlt = calibrated[f]
                                    ? m55::noiseVariance(altRaw, altBlackCh, altRange, noise[f] + channel * 2) / (correctedScale[f] * correctedScale[f])
                                    : fallbackVar / (correctedScale[f] * correctedScale[f]);
                                float varRef = calibrated[kRef]
                                    ? m55::noiseVariance(refRaw, refBlackCh, refRange, noise[kRef] + channel * 2)
                                    : fallbackVar;
                                varAlt = std::max(varAlt * varFactor, eps);
                                varRef = std::max(varRef, eps);
                                const float vRef = refRaw - refBlackCh;
                                const float vAlt = (altRaw - altBlackCh) / correctedScale[f];
                                const int bx = (x - x0) / kSub, by = (y - y0) / kSub;
                                subDiff[by][bx] += vAlt - vRef;
                                subVar[by][bx] += varRef + varAlt;
                            }
                        }
                    }
                    for (int by = 0; by < kSubN; ++by) {
                        for (int bx = 0; bx < kSubN; ++bx) {
                            if (!usable[f] || !(subVar[by][bx] > 0.f)) {
                                blockGate[a][by][bx] = usable[f] ? 1.f : 0.f;
                                continue;
                            }
                            const float z = subDiff[by][bx] / std::sqrt(subVar[by][bx]);
                            const float d = z / 4.685f;
                            const float gate = std::max(0.f, 1.f - d * d);
                            blockGate[a][by][bx] = gate * gate;
                        }
                    }
                }

                for (int y = y0; y < y1; ++y) {
                    const uint16_t* rRow = frames[kRef] + static_cast<size_t>(y) * w;
                    uint16_t* oRow = fusedRaw + static_cast<size_t>(y) * w;
                    uint8_t* cRow = clipPlane.data() + static_cast<size_t>(y) * w;
                    for (int x = x0; x < x1; ++x) {
                        const int channel = (y % 2) * 2 + x % 2;
                        const float refRaw = float(rRow[x]);
                        const float refBlackCh = blacks[kRef][channel];
                        const float refRange = float(whiteLvl) - refBlackCh;
                        const float vRef = refRaw - refBlackCh;

                        // Mertens well-exposedness around mid-grey, with an
                        // explicit clip guard: a clipped sample carries nothing.
                        auto well = [](float u) {
                            if (!(u > 0.003f) || u >= 0.99f) return 0.f;
                            const float d = u - 0.45f;
                            return std::exp(-(d * d) / 0.08f) + 1e-4f;
                        };
                        const float wRefRaw = well(std::clamp(vRef / std::max(refRange, 1.f), 0.f, 1.f));
                        float varRef = calibrated[kRef]
                            ? m55::noiseVariance(refRaw, refBlackCh, refRange, noise[kRef] + channel * 2)
                            : fallbackVar;
                        varRef = std::max(varRef, eps);
                        // Highlight clip strength: a site is only untrustworthy
                        // when every usable frame's sample is at/past its own clip
                        // knee, so a highlight rescued by the short frame keeps hue.
                        float sMin = m55::clipStrengthOf(static_cast<uint16_t>(refRaw),
                                                         int(refBlackCh), whiteLvl);
                        float sumW = wRefRaw / varRef;
                        float sumWv = wRefRaw / varRef * vRef;

                        for (int f : {0, 2}) {
                            if (!usable[f]) continue;
                            float varFactor;
                            const float altRaw = m55::sampleSubpixel(
                                frames[f], w, x, y, ox[f], oy[f], fx[f], fy[f], varFactor);
                            const float altBlackCh = blacks[f][channel];
                            const float altRange = float(whites[f]) - altBlackCh;
                            const float vAlt = (altRaw - altBlackCh) / correctedScale[f];
                            {
                                const uint16_t* base = frames[f] + static_cast<size_t>(y + oy[f]) * w + (x + ox[f]);
                                float sAlt = 0.f;
                                sAlt = std::max(sAlt, m55::clipStrengthOf(base[0], int(altBlackCh), whites[f]));
                                sAlt = std::max(sAlt, m55::clipStrengthOf(base[2], int(altBlackCh), whites[f]));
                                sAlt = std::max(sAlt, m55::clipStrengthOf(base[static_cast<size_t>(2) * w], int(altBlackCh), whites[f]));
                                sAlt = std::max(sAlt, m55::clipStrengthOf(base[static_cast<size_t>(2) * w + 2], int(altBlackCh), whites[f]));
                                sMin = std::min(sMin, sAlt);
                            }
                            float varAlt = calibrated[f]
                                ? m55::noiseVariance(altRaw, altBlackCh, altRange, noise[f] + channel * 2) / (correctedScale[f] * correctedScale[f])
                                : fallbackVar / (correctedScale[f] * correctedScale[f]);
                            varAlt = std::max(varAlt * varFactor, eps);
                            // Noise-aware Tukey deghost gate against the reference.
                            const float d = (vAlt - vRef) / (4.685f * std::sqrt(varAlt + varRef));
                            const float gate = std::max(0.f, 1.f - d * d);
                            const float u = std::clamp((altRaw - altBlackCh) / std::max(altRange, 1.f), 0.f, 1.f);
                            float weight = well(u) / varAlt;
                            // The deghost gate compares this frame against the
                            // reference sample; when the reference is clipped
                            // or invalid that comparison is meaningless (clip
                            // mismatch is not motion), so well-exposedness
                            // alone decides. The pass-5 coherent-patch gate
                            // (blockGate, computed above) multiplies the same
                            // condition: coherent sub-Tukey motion is rejected
                            // even when individual samples pass.
                            if (wRefRaw > 0.f) {
                                const int bx = (x - x0) / kSub, by = (y - y0) / kSub;
                                weight *= gate * gate * blockGate[f == 0 ? 0 : 1][by][bx];
                            }
                            sumW += weight;
                            sumWv += weight * vAlt;
                        }

                        float fused = (sumW > 1e-6f) ? sumWv / sumW : vRef;
                        long merged = long(fused + refBlackCh + 0.5f);
                        oRow[x] = uint16_t(std::clamp(merged, 0L, 65535L));
                        cRow[x] = uint8_t(std::lround(std::clamp(sMin, 0.f, 1.f) * 255.f));
                    }
                }
            }
        }
    };
    m55::parallel(fusionWorker);

    // Alignment products are dead once fusion has consumed the shifts.  Do
    // not keep them alive into the much larger local-tone-map temporaries.
    refPyr = Pyramid{};
    std::vector<std::vector<Shift2D>>().swap(shifts);

    if (useLocalToneMapping) {
        renderPreviewLocalToneMap(fusedRaw, w, h, refBlack, whiteLvl,
                                  params.rGain, params.gGain, params.bGain,
                                  params.shading, params.ccm, clipPlane.data(), outRgba, refBlackLevels);
    } else {
        renderPreviewGlobalFilmic(fusedRaw, w, h, refBlack, whiteLvl,
                                  params.rGain, params.gGain, params.bGain,
                                  params.shading, params.ccm, clipPlane.data(), outRgba, refBlackLevels);
    }
    return true;
}

// noiseProfiles for the fusion: 3*8 floats, same packing as the Night merge.

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeBeginBurst(
    JNIEnv*,
    jobject,
    jint width,
    jint height,
    jint maxFrames,
    jint blackLevel,
    jint whiteLevel,
    jfloat noiseSigma
) try {
    if ((width != 4080 && width != 4096) || height != 3072 ||
        maxFrames < 1 || maxFrames > kMaxFrames || blackLevel < 0 || blackLevel > 256 ||
        whiteLevel < 2 || whiteLevel <= blackLevel || whiteLevel > 1023 ||
        !std::isfinite(noiseSigma)) return 0;
    auto session = std::make_unique<BurstSession>();
    session->width = width;
    session->height = height;
    session->maxFrames = maxFrames;
    session->blackLevel = blackLevel;
    session->whiteLevel = whiteLevel;
    session->noiseSigma = std::max(4.0f, noiseSigma);
    session->frames.reserve(static_cast<size_t>(maxFrames));
    session->sharpnessScores.reserve(static_cast<size_t>(maxFrames));
    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Begin burst: %dx%d maxFrames=%d black=%d white=%d sigma=%.1f",
        width, height, maxFrames, blackLevel, whiteLevel, session->noiseSigma
    );
    std::lock_guard lock(burstMutex);
    if (nextToken == INT64_MAX || bursts.size() >= 2) return 0;
    const jlong token = nextToken++;
    bursts.emplace(token, std::move(session));
    return token;
} catch (...) {
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeAddFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject rawDirectBuffer,
    jint rowStrideBytes
) try {
    std::lock_guard lock(burstMutex);
    const auto it = bursts.find(handle);
    if (it == bursts.end() || !rawDirectBuffer) return -1;
    auto* session = it->second.get();
    if (session->frames.size() >= static_cast<size_t>(session->maxFrames)) return -1;
    const int w = session->width;
    const int h = session->height;
    const int rowBytes = w * sizeof(uint16_t);
    const jlong capacity = env->GetDirectBufferCapacity(rawDirectBuffer);
    if (rowStrideBytes < rowBytes || rowStrideBytes % 2 != 0 ||
        capacity < static_cast<jlong>(h - 1) * rowStrideBytes + rowBytes) return -1;
    auto* srcBytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rawDirectBuffer));
    if (!srcBytes) return -1;
    std::vector<uint16_t> frame(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        std::memcpy(frame.data() + static_cast<size_t>(y) * w,
                    srcBytes + static_cast<size_t>(y) * rowStrideBytes, rowBytes);
    }

    double score = 0.0;
    if (session->frames.size() < 3) {
        score = computeSharpnessScore(frame.data(), w, h);
    }
    session->sharpnessScores.push_back(score);
    session->frames.push_back(std::move(frame));

    return static_cast<jint>(session->frames.size());
} catch (...) {
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeMergeAndFinish(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject outMergedRawBuffer,
    jobject outPreviewRgbaBuffer,
    jfloat rGain,
    jfloat gGain,
    jfloat bGain,
    jboolean useLocalToneMapping,
    jfloatArray noiseProfiles,
    jfloatArray frameCalibration,
    jfloatArray colorMatrix,
    jfloatArray shadingGains,
    jint shadingW,
    jint shadingH
) try {
    auto session = takeBurst(handle);
    if (!session || !outMergedRawBuffer || !outPreviewRgbaBuffer) return -1;
    const int numFrames = static_cast<int>(session->frames.size());
    if (numFrames != session->maxFrames || numFrames < 1 || numFrames > kMaxFrames) return -1;
    const int w = session->width;
    const int h = session->height;

    RenderParams params;
    if (!parseRenderParams(env, rGain, gGain, bGain, colorMatrix, shadingGains,
                           shadingW, shadingH, w, h, params)) return -1;
    float blacks[kMaxFrames][4];
    int whites[kMaxFrames];
    if (!parseFrameCalibration(env, frameCalibration, numFrames,
                               session->blackLevel, session->whiteLevel, blacks, whites)) {
        return -1;
    }
    float noise[kMaxFrames][8]{};
    bool calibrated[kMaxFrames]{};
    parseNoiseProfiles(env, noiseProfiles, numFrames, noise, calibrated);

    const jlong numPixels = static_cast<jlong>(w) * h;
    // Preview is half resolution RGBA. Validate signed capacities before conversion.
    if (env->GetDirectBufferCapacity(outMergedRawBuffer) < numPixels * 2 ||
        env->GetDirectBufferCapacity(outPreviewRgbaBuffer) < numPixels) return -1;
    auto* outRaw = static_cast<uint16_t*>(env->GetDirectBufferAddress(outMergedRawBuffer));
    auto* outRgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outPreviewRgbaBuffer));
    if (!outRaw || !outRgba || reinterpret_cast<uintptr_t>(outRaw) % alignof(uint16_t)) return -1;
    const auto rawAddress = reinterpret_cast<uintptr_t>(outRaw);
    const auto rgbaAddress = reinterpret_cast<uintptr_t>(outRgba);
    if (rawAddress < rgbaAddress + numPixels && rgbaAddress < rawAddress + numPixels * 2) return -1;

    int refIdx = 0;
    const int refCandidates = std::min(3, numFrames);
    for (int i = 1; i < refCandidates; ++i) {
        if (session->sharpnessScores[i] > session->sharpnessScores[refIdx]) {
            refIdx = i;
        }
    }

    const int refBlack = int((blacks[refIdx][0] + blacks[refIdx][1] + blacks[refIdx][2] + blacks[refIdx][3]) * .25f + .5f);
    int refBlackLevels[4];
    for (int ch = 0; ch < 4; ++ch) refBlackLevels[ch] = int(blacks[refIdx][ch] + .5f);
    Pyramid refPyr = buildPyramid(
        session->frames[refIdx].data(), w, h, refBlack
    );

    const int tilesX = (refPyr.w0 + kTileSizeHalf - 1) / kTileSizeHalf;
    const int tilesY = (refPyr.h0 + kTileSizeHalf - 1) / kTileSizeHalf;
    std::vector<std::vector<Shift2D>> allShifts(static_cast<size_t>(numFrames));

    for (int f = 0; f < numFrames; ++f) {
        if (f == refIdx) continue;
        const int altBlack = int((blacks[f][0] + blacks[f][1] + blacks[f][2] + blacks[f][3]) * .25f + .5f);
        Pyramid altPyr = buildPyramid(
            session->frames[f].data(), w, h, altBlack
        );
        alignFrameTiles(refPyr, altPyr, tilesX, tilesY, allShifts[f]);
    }

    const uint16_t* refData = session->frames[refIdx].data();
    const float tau = std::max(14.0f, session->noiseSigma * 2.6f);
    const float invTau = 1.0f / tau;
    const int whiteLvl = whites[refIdx];

    auto mergeWorker = [&](int tIdx) {
        const int tyStart = (tilesY * tIdx) / kNumThreads;
        const int tyEnd = (tilesY * (tIdx + 1)) / kNumThreads;
        const int fullTile = kTileSizeHalf * 2;

        for (int ty = tyStart; ty < tyEnd; ++ty) {
            const int y0 = ty * fullTile;
            const int y1 = std::min(y0 + fullTile, h);
            for (int tx = 0; tx < tilesX; ++tx) {
                const int x0 = tx * fullTile;
                const int x1 = std::min(x0 + fullTile, w);
                const size_t tileIdx = static_cast<size_t>(ty) * tilesX + tx;

                float tileWeights[kMaxFrames];
                int ox[kMaxFrames];
                int oy[kMaxFrames];
                float fx[kMaxFrames];
                float fy[kMaxFrames];
                for (int f = 0; f < numFrames; ++f) {
                    if (f == refIdx) {
                        tileWeights[f] = 1.0f;
                        ox[f] = oy[f] = 0;
                        fx[f] = fy[f] = 0.f;
                        continue;
                    }
                    const Shift2D s = allShifts[f][tileIdx];
                    m55::subpixelTaps(s.dx * 2.f, ox[f], fx[f]);
                    m55::subpixelTaps(s.dy * 2.f, oy[f], fy[f]);

                    if (x0 + ox[f] < 0 || y0 + oy[f] < 0 ||
                        x1 + ox[f] + 2 > w || y1 + oy[f] + 2 > h) {
                        tileWeights[f] = 0.0f;
                        continue;
                    }

                    const uint16_t* altData = session->frames[f].data();
                    double diffSum = 0;
                    double refSignalSum = 0;
                    double altSignalSum = 0;
                    int samples = 0;
                    for (int y = y0; y < y1; y += 2) {
                        const uint16_t* rRow = refData + static_cast<size_t>(y) * w;
                        for (int x = x0; x < x1; x += 2) {
                            float varFactor;
                            const float altRaw = m55::sampleSubpixel(
                                altData, w, x, y, ox[f], oy[f], fx[f], fy[f], varFactor);
                            const int channel = (y & 1) * 2 + (x & 1);
                            // The tile gate must use the same black-normalized
                            // alternate value as the per-pixel gate. Otherwise
                            // a driver black-level shift looks like motion and
                            // suppresses an otherwise valid frame.
                            const float refVal = static_cast<float>(rRow[x]);
                            const float altVal = nightAltInReferenceBlackSpace(
                                altRaw, blacks[refIdx][channel], blacks[f][channel]);
                            const double d = double(refVal) - double(altVal);
                            diffSum += (d < 0 ? -d : d);
                            refSignalSum += refVal;
                            altSignalSum += altRaw;
                            ++samples;
                        }
                    }
                    float meanDiff = samples > 0 ? (static_cast<float>(diffSum / samples)) : 999.0f;
                    float tileTau = tau;
                    if (calibrated[f] && calibrated[refIdx]) {
                        const int channel = (y0 % 2) * 2 + x0 % 2;
                        // Use each frame's mean signal for its own noise model;
                        // a single hot/black sensel must not set the whole tile
                        // gate, and the alternate's black offset is not signal.
                        const float refSignal = samples > 0
                            ? static_cast<float>(refSignalSum / samples)
                            : static_cast<float>(refData[0]);
                        const float altSignal = samples > 0
                            ? static_cast<float>(altSignalSum / samples)
                            : static_cast<float>(altData[0]);
                        tileTau = 3.f*std::sqrt(
                            m55::noiseVariance(refSignal, blacks[refIdx][channel],
                                float(whites[refIdx]) - blacks[refIdx][channel], noise[refIdx]+channel*2) +
                            m55::noiseVariance(altSignal, blacks[f][channel],
                                float(whites[f]) - blacks[f][channel], noise[f]+channel*2));
                    }
                    float ratio = meanDiff * (tileTau == tau ? invTau : 1.f/tileTau);
                    float r2 = ratio * ratio;
                    tileWeights[f] = 1.0f / (1.0f + r2 * r2);
                }

                const float pixelTau = tau * 1.8f;
                const float invPixelTau = 1.0f / pixelTau;
                for (int y = y0; y < y1; ++y) {
                    const uint16_t* rRow = refData + static_cast<size_t>(y) * w;
                    uint16_t* oRow = outRaw + static_cast<size_t>(y) * w;
                    for (int x = x0; x < x1; ++x) {
                        const int channel = (y%2)*2 + x%2; // verified GBRG channel layout
                        const float refVal = static_cast<float>(rRow[x]);
                        float accVal = refVal;
                        float accW = 1.0f;

                        for (int f = 0; f < numFrames; ++f) {
                            if (f == refIdx) continue;
                            const float tw = tileWeights[f];
                            if (tw < 0.04f) continue;

                            float varFactor;
                            const float altRaw = m55::sampleSubpixel(
                                session->frames[f].data(), w, x, y, ox[f], oy[f], fx[f], fy[f], varFactor);
                            // Same-CFA taps keep Bayer phase exact; shift the alternate
                            // into the reference frame's dynamic black-level space.
                            const float altVal = nightAltInReferenceBlackSpace(
                                altRaw, blacks[refIdx][channel], blacks[f][channel]);
                            float pw;
                            if (calibrated[f] && calibrated[refIdx]) {
                                const float rangeR = float(whites[refIdx]) - blacks[refIdx][channel];
                                const float rangeA = float(whites[f]) - blacks[f][channel];
                                const float rv = m55::noiseVariance(refVal, blacks[refIdx][channel], rangeR, noise[refIdx]+channel*2);
                                const float av = m55::noiseVariance(altRaw, blacks[f][channel], rangeA, noise[f]+channel*2) * varFactor;
                                const float d = (altVal-refVal)/(4.685f*std::sqrt(rv+av));
                                const float gate = std::max(0.f, 1.f-d*d);
                                // Tukey rejects motion outside the noise confidence interval.
                                // Variance weighting prefers cleaner frames without smoothing the reference.
                                pw = tw*gate*gate*std::clamp(rv/std::max(av,.25f), .25f, 4.f);
                            } else {
                                const float d = std::abs(altVal - refVal) * invPixelTau;
                                pw = tw / (1.0f + d*d);
                            }
                            accVal += altVal * pw;
                            accW += pw;
                        }

                        int merged = static_cast<int>(accVal / accW + 0.5f);
                        oRow[x] = static_cast<uint16_t>(std::clamp(merged, 0, whiteLvl));
                    }
                }
            }
        }
    };

    m55::parallel(mergeWorker);

    // Release raw frames, alignment pyramids and shifts before allocating
    // the tone-mapping pyramid.  The output buffers remain caller-owned.
    session->frames.clear();
    refPyr = Pyramid{};
    std::vector<std::vector<Shift2D>>().swap(allShifts);
    {
        if (useLocalToneMapping) {
            renderPreviewLocalToneMap(
                outRaw, w, h, refBlack, whiteLvl,
                params.rGain, params.gGain, params.bGain, params.shading, params.ccm, nullptr, outRgba,
                refBlackLevels
            );
        } else {
            renderPreviewGlobalFilmic(
                outRaw, w, h, refBlack, whiteLvl,
                params.rGain, params.gGain, params.bGain, params.shading, params.ccm, nullptr, outRgba,
                refBlackLevels
            );
        }
    }

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Merged %d RAW frames (%dx%d), refIdx=%d, ltm=%d, noiseProfiles=%d",
        numFrames, w, h, refIdx, useLocalToneMapping ? 1 : 0,
        int(std::count(calibrated, calibrated+numFrames, true))
    );

    m55::chromaDenoise(outRgba, w/2, h/2);
    return static_cast<jint>(refIdx);
} catch (...) {
    return -1;
}

JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_AebFusion_nativeFuseBracket(
    JNIEnv* env,
    jobject,
    jobject raw0,
    jobject raw1,
    jobject raw2,
    jint width,
    jint height,
    jfloatArray frameCalibration,
    jfloatArray exposures,
    jfloatArray noiseProfiles,
    jfloat rGain,
    jfloat gGain,
    jfloat bGain,
    jboolean useLocalToneMapping,
    jfloatArray colorMatrix,
    jfloatArray shadingGains,
    jint shadingW,
    jint shadingH,
    jobject outPreviewRgba
) try {
    if ((width != 4080 && width != 4096) || height != 3072 ||
        !raw0 || !raw1 || !raw2 || !outPreviewRgba) return JNI_FALSE;
    const jlong frameBytes = static_cast<jlong>(width) * height * 2;
    const uint16_t* frames[3]{};
    jobject inputs[3]{raw0, raw1, raw2};
    for (int f = 0; f < 3; ++f) {
        if (env->GetDirectBufferCapacity(inputs[f]) < frameBytes) return JNI_FALSE;
        auto* data = static_cast<const uint16_t*>(env->GetDirectBufferAddress(inputs[f]));
        if (!data || reinterpret_cast<uintptr_t>(data) % alignof(uint16_t)) return JNI_FALSE;
        frames[f] = data;
    }
    const jlong numPixels = static_cast<jlong>(width) * height;
    if (env->GetDirectBufferCapacity(outPreviewRgba) < numPixels) return JNI_FALSE;
    auto* outRgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outPreviewRgba));
    if (!outRgba) return JNI_FALSE;

    RenderParams params;
    if (!parseRenderParams(env, rGain, gGain, bGain, colorMatrix, shadingGains,
                           shadingW, shadingH, width, height, params)) return JNI_FALSE;
    float blacks[3][4];
    int whites[3];
    if (!parseFrameCalibration(env, frameCalibration, 3, 64, 1023, blacks, whites)) return JNI_FALSE;

    float exposureUnits[3]{};
    if (!exposures || env->GetArrayLength(exposures) != 3) return JNI_FALSE;
    env->GetFloatArrayRegion(exposures, 0, 3, exposureUnits);
    for (float e : exposureUnits) {
        if (!std::isfinite(e) || e <= 0.f) return JNI_FALSE;
    }

    float noise[3][8]{};
    bool calibrated[3]{};
    parseNoiseProfiles(env, noiseProfiles, 3, noise, calibrated);

    std::vector<uint16_t> fused(static_cast<size_t>(width) * height);
    const bool ok = fuseBracket(frames, width, height, blacks, whites, exposureUnits,
                                noise, calibrated, 16.f, params,
                                useLocalToneMapping == JNI_TRUE, fused.data(), outRgba);
    if (!ok) return JNI_FALSE;
    // Pass-5 parity with the Night merge (which already calls this): the
    // fused companion JPEG must not keep the long frame's amplified shadow
    // chroma noise. One half-size RGBA copy (12.58 MB transient).
    m55::chromaDenoise(outRgba, width / 2, height / 2);
    return JNI_TRUE;
} catch (...) {
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeCancelBurst(
    JNIEnv*,
    jobject,
    jlong handle
) {
    takeBurst(handle);
}

// ---------------------------------------------------------------------------
// Phase 3: Real-Time Preview Y-Plane Analyzer (64-Bin Luma Histogram + Sobel Peaking)
// ---------------------------------------------------------------------------

JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_PreviewAnalyzer_nativeAnalyzeYPlane(
    JNIEnv* env,
    jobject,
    jobject yDirectBuffer,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jint sensorOrientation,
    jboolean isFront,
    jboolean computeHistogram,
    jboolean computePeaking,
    jboolean computeZebras,
    jint peakingThreshold,
    jfloatArray outHist64,
    jobject outPeakRgbaBuffer,
    jint peakW,
    jint peakH
) {
    if (!yDirectBuffer || width < 4 || width > 4096 || height < 4 || height > 4096 ||
        pixelStride < 1 || pixelStride > 4 || rowStride < (width - 1) * pixelStride + 1 ||
        (computeHistogram && (!outHist64 || env->GetArrayLength(outHist64) < 64))) return JNI_FALSE;
    auto* yData = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yDirectBuffer));
    const jlong yCap = env->GetDirectBufferCapacity(yDirectBuffer);
    if (!yData || yCap < static_cast<jlong>(height - 1) * rowStride +
                          (width - 1) * pixelStride + 1) return JNI_FALSE;
    const int pStride = pixelStride;

    // 1. 64-bin Luma Histogram (subsampled by 2x2 for <0.2ms execution)
    if (computeHistogram && outHist64 != nullptr) {
        uint32_t bins[64] = {0};
        uint32_t maxBin = 1;
        for (int y = 0; y < height; y += 2) {
            const size_t rowOff = static_cast<size_t>(y) * static_cast<size_t>(rowStride);
            if (rowOff + static_cast<size_t>(width - 1) * pStride >= static_cast<size_t>(yCap)) {
                break;
            }
            const uint8_t* row = yData + rowOff;
            for (int x = 0; x < width; x += 2) {
                uint8_t luma = row[x * pStride];
                uint32_t c = ++bins[luma >> 2];
                if (c > maxBin) maxBin = c;
            }
        }
        float norm[64];
        const float invMax = 1.0f / static_cast<float>(maxBin);
        for (int i = 0; i < 64; ++i) {
            norm[i] = static_cast<float>(bins[i]) * invMax;
        }
        env->SetFloatArrayRegion(outHist64, 0, 64, norm);
    }

    // 2. Portrait-oriented preview assist mask, premultiplied RGBA8888.
    if (computePeaking || computeZebras) {
        if (!outPeakRgbaBuffer || peakW < 4 || peakH < 4 || peakW > 512 || peakH > 512)
            return JNI_FALSE;
        auto* outRgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outPeakRgbaBuffer));
        const jlong outCap = env->GetDirectBufferCapacity(outPeakRgbaBuffer);
        const size_t needed = static_cast<size_t>(peakW) * peakH * 4;
        if (!outRgba || outCap < static_cast<jlong>(needed)) {
            return JNI_FALSE;
        }

        const int thresh = std::max(24, static_cast<int>(peakingThreshold));

        auto sampleY = [&](int sx, int sy) -> int {
            int cx = std::clamp(sx, 0, width - 1);
            int cy = std::clamp(sy, 0, height - 1);
            size_t idx = static_cast<size_t>(cy) * rowStride + cx * pStride;
            return static_cast<int>(yData[idx]);
        };

        for (int py = 0; py < peakH; ++py) {
            const float v = (static_cast<float>(py) + 0.5f) / static_cast<float>(peakH);
            uint8_t* dstRow = outRgba + static_cast<size_t>(py) * peakW * 4;
            for (int px = 0; px < peakW; ++px) {
                float u = (static_cast<float>(px) + 0.5f) / static_cast<float>(peakW);
                if (isFront) u = 1.0f - u;

                float su, sv;
                if (sensorOrientation == 90) {
                    su = v;
                    sv = 1.0f - u;
                } else if (sensorOrientation == 270) {
                    su = 1.0f - v;
                    sv = u;
                } else if (sensorOrientation == 180) {
                    su = 1.0f - u;
                    sv = 1.0f - v;
                } else {
                    su = u;
                    sv = v;
                }

                const int sx = std::clamp(static_cast<int>(su * width), 1, width - 2);
                const int sy = std::clamp(static_cast<int>(sv * height), 1, height - 2);

                uint8_t* dst = dstRow + px * 4;
                const int luma = sampleY(sx, sy);
                if (computeZebras && (luma <= 16 || luma >= 245) && ((px + py) % 7 < 3)) {
                    dst[0] = luma >= 245 ? 185 : 32;
                    dst[1] = luma >= 245 ? 35 : 112;
                    dst[2] = luma >= 245 ? 32 : 185;
                    dst[3] = 185;
                    continue;
                }
                if (!computePeaking) {
                    std::memset(dst, 0, 4);
                    continue;
                }
                // 3x3 Sobel gradient magnitude |Gx| + |Gy|
                int tl = sampleY(sx - 1, sy - 1);
                int tc = sampleY(sx,     sy - 1);
                int tr = sampleY(sx + 1, sy - 1);
                int ml = sampleY(sx - 1, sy);
                int mr = sampleY(sx + 1, sy);
                int bl = sampleY(sx - 1, sy + 1);
                int bc = sampleY(sx,     sy + 1);
                int br = sampleY(sx + 1, sy + 1);

                int gx = -tl + tr - 2 * ml + 2 * mr - bl + br;
                int gy = -tl - 2 * tc - tr + bl + 2 * bc + br;
                int mag = (gx < 0 ? -gx : gx) + (gy < 0 ? -gy : gy);

                if (mag >= thresh) {
                    int alpha = std::clamp((mag - thresh) * 2 + 120, 120, 235);
                    // Crisp neon focus-peaking green/cyan highlight
                    dstRow[px * 4 + 0] = alpha * 40 / 255;
                    dstRow[px * 4 + 1] = alpha;
                    dstRow[px * 4 + 2] = alpha * 140 / 255;
                    dstRow[px * 4 + 3] = static_cast<uint8_t>(alpha);
                } else {
                    dstRow[px * 4 + 0] = 0;
                    dstRow[px * 4 + 1] = 0;
                    dstRow[px * 4 + 2] = 0;
                    dstRow[px * 4 + 3] = 0;
                }
            }
        }
    }

    return JNI_TRUE;
}

}  // extern "C"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_m55_camera_night_RawCorrections_nativeHotPixels(JNIEnv* env, jobject, jobject buffer, jint w, jint h) try {
    if (!buffer || w<16 || h<16 || w>4096 || h>4096 ||
        env->GetDirectBufferCapacity(buffer)<jlong(w)*h*2) return JNI_FALSE;
    auto* raw=static_cast<uint16_t*>(env->GetDirectBufferAddress(buffer));
    if (!raw || reinterpret_cast<uintptr_t>(raw)%alignof(uint16_t)) return JNI_FALSE;
    m55::suppressHotPixels(raw,w,h);
    return JNI_TRUE;
} catch (...) { return JNI_FALSE; }
