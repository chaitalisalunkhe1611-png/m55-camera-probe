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
constexpr int kMaxFrames = 8;
constexpr int kTileSizeHalf = 16;  // 16x16 on half-res == 32x32 on full-res Bayer

struct Shift2D {
    int dx = 0;  // Half-res pixels; full-res shift = dx * 2 (preserves GBRG Bayer phase)
    int dy = 0;
};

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
                uint16x8_t s0 = vaddq_u16(p0.val[0], p0.val[1]);
                uint16x8_t s1 = vaddq_u16(p1.val[0], p1.val[1]);
                uint16x8_t avg = vshrq_n_u16(vaddq_u16(s0, s1), 2);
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

void boxDownsample2x(const uint16_t* src, int sw, int sh, uint16_t* dst, int dw, int dh) {
    for (int y = 0; y < dh; ++y) {
        const uint16_t* r0 = src + (y * 2) * sw;
        const uint16_t* r1 = src + std::min(y * 2 + 1, sh - 1) * sw;
        uint16_t* out = dst + y * dw;
        for (int x = 0; x < dw; ++x) {
            int sx = x * 2;
            int sx1 = std::min(sx + 1, sw - 1);
            out[x] = static_cast<uint16_t>(
                (static_cast<int>(r0[sx]) + static_cast<int>(r0[sx1]) +
                 static_cast<int>(r1[sx]) + static_cast<int>(r1[sx1])) >> 2
            );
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

void alignFrameTiles(
    const Pyramid& refPyr,
    const Pyramid& altPyr,
    int tilesX,
    int tilesY,
    std::vector<Shift2D>& outShifts
) {
    outShifts.resize(static_cast<size_t>(tilesX) * tilesY);

    auto worker = [&](int tIdx) {
        const int tyStart = (tilesY * tIdx) / kNumThreads;
        const int tyEnd = (tilesY * (tIdx + 1)) / kNumThreads;

        for (int ty = tyStart; ty < tyEnd; ++ty) {
            for (int tx = 0; tx < tilesX; ++tx) {
                const int rx0 = std::min(tx * kTileSizeHalf, refPyr.w0 - kTileSizeHalf);
                const int ry0 = std::min(ty * kTileSizeHalf, refPyr.h0 - kTileSizeHalf);

                // Level 2 coarse search: radius 6 => +/-48 full-res pixels
                const int rx2 = std::min(rx0 / 4, refPyr.w2 - 4);
                const int ry2 = std::min(ry0 / 4, refPyr.h2 - 4);
                int bestDx2 = 0, bestDy2 = 0;
                uint32_t bestSad2 = UINT32_MAX;
                for (int dy = -6; dy <= 6; ++dy) {
                    for (int dx = -6; dx <= 6; ++dx) {
                        uint32_t s = patchSad(
                            refPyr.l2.data(), altPyr.l2.data(),
                            refPyr.w2, refPyr.h2,
                            rx2, ry2, rx2 + dx, ry2 + dy, 4
                        );
                        if (s < bestSad2) {
                            bestSad2 = s;
                            bestDx2 = dx;
                            bestDy2 = dy;
                        }
                    }
                }

                // Level 1 refinement: radius 2
                const int rx1 = std::min(rx0 / 2, refPyr.w1 - 8);
                const int ry1 = std::min(ry0 / 2, refPyr.h1 - 8);
                int initDx1 = bestDx2 * 2;
                int initDy1 = bestDy2 * 2;
                int bestDx1 = initDx1, bestDy1 = initDy1;
                uint32_t bestSad1 = UINT32_MAX;
                for (int dy = -2; dy <= 2; ++dy) {
                    for (int dx = -2; dx <= 2; ++dx) {
                        uint32_t s = patchSad(
                            refPyr.l1.data(), altPyr.l1.data(),
                            refPyr.w1, refPyr.h1,
                            rx1, ry1, rx1 + initDx1 + dx, ry1 + initDy1 + dy, 8
                        );
                        if (s < bestSad1) {
                            bestSad1 = s;
                            bestDx1 = initDx1 + dx;
                            bestDy1 = initDy1 + dy;
                        }
                    }
                }

                // Level 0 fine search: radius 2
                int initDx0 = bestDx1 * 2;
                int initDy0 = bestDy1 * 2;
                int bestDx0 = initDx0, bestDy0 = initDy0;
                uint32_t bestSad0 = UINT32_MAX;
                for (int dy = -2; dy <= 2; ++dy) {
                    for (int dx = -2; dx <= 2; ++dx) {
                        uint32_t s = patchSad(
                            refPyr.l0.data(), altPyr.l0.data(),
                            refPyr.w0, refPyr.h0,
                            rx0, ry0, rx0 + initDx0 + dx, ry0 + initDy0 + dy, kTileSizeHalf
                        );
                        if (s < bestSad0) {
                            bestSad0 = s;
                            bestDx0 = initDx0 + dx;
                            bestDy0 = initDy0 + dy;
                        }
                    }
                }

                outShifts[static_cast<size_t>(ty) * tilesX + tx] = {bestDx0, bestDy0};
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
            for (int x = 0; x < dw; ++x) {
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

void renderPreviewLocalToneMap(
    const uint16_t* mergedRaw,
    int width,
    int height,
    int blackLevel,
    int whiteLevel,
    float rGain,
    float gGain,
    float bGain,
    uint8_t* outRgba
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
                for (int px = 0; px < pw; ++px) {
                    const int x = px * 2;
                    float r, g, b;
                    m55::demosaicQuad(mergedRaw, width, height, x, py*2, blackLevel, invRange, r, g, b);
                    r*=rGain; g*=gGain; b*=bGain;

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
            for (int px = 0; px < pw; ++px) {
                const int x = px * 2;
                float r, g, b;
                m55::demosaicQuad(mergedRaw, width, height, x, py*2, blackLevel, invRange, r, g, b);
                r*=rGain; g*=gGain; b*=bGain;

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
    uint8_t* outRgba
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
            for (int px = 0; px < pw; ++px) {
                int x = px * 2;
                float r, g, b;
                m55::demosaicQuad(mergedRaw, width, height, x, py*2, blackLevel, invRange, r, g, b);

                int ri = std::clamp(static_cast<int>(r * rGain * (kLutSize - 1)), 0, kLutSize - 1);
                int gi = std::clamp(static_cast<int>(g * gGain * (kLutSize - 1)), 0, kLutSize - 1);
                int bi = std::clamp(static_cast<int>(b * bGain * (kLutSize - 1)), 0, kLutSize - 1);

                dst[px * 4 + 0] = gammaLut[ri];
                dst[px * 4 + 1] = gammaLut[gi];
                dst[px * 4 + 2] = gammaLut[bi];
                dst[px * 4 + 3] = 255;
            }
        }
    };

    m55::parallel(worker);
}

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
        maxFrames < 1 || maxFrames > kMaxFrames || blackLevel < 0 ||
        whiteLevel <= blackLevel || whiteLevel > 1023 || !std::isfinite(noiseSigma)) return 0;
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
    jfloatArray noiseProfiles
) try {
    auto session = takeBurst(handle);
    if (!session || !outMergedRawBuffer || !outPreviewRgbaBuffer) return -1;
    const int numFrames = static_cast<int>(session->frames.size());
    if (numFrames != session->maxFrames || numFrames < 1 || numFrames > kMaxFrames) return -1;
    for (float gain : {rGain, gGain, bGain}) {
        if (!std::isfinite(gain) || gain <= 0.f || gain > 8.f) return -1;
    }
    float noise[kMaxFrames*8]{};
    bool calibrated[kMaxFrames]{};
    if (noiseProfiles && env->GetArrayLength(noiseProfiles) == numFrames*8) {
        env->GetFloatArrayRegion(noiseProfiles, 0, numFrames*8, noise);
        for (int f=0; f<numFrames; ++f) {
            calibrated[f] = true;
            for (int k=0; k<8; ++k) calibrated[f] &= std::isfinite(noise[f*8+k]) && noise[f*8+k]>=0.f && noise[f*8+k]<=1.f;
        }
    }
    const int w = session->width;
    const int h = session->height;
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

    const Pyramid refPyr = buildPyramid(
        session->frames[refIdx].data(), w, h, session->blackLevel
    );

    const int tilesX = (refPyr.w0 + kTileSizeHalf - 1) / kTileSizeHalf;
    const int tilesY = (refPyr.h0 + kTileSizeHalf - 1) / kTileSizeHalf;
    std::vector<std::vector<Shift2D>> allShifts(static_cast<size_t>(numFrames));

    for (int f = 0; f < numFrames; ++f) {
        if (f == refIdx) continue;
        Pyramid altPyr = buildPyramid(
            session->frames[f].data(), w, h, session->blackLevel
        );
        alignFrameTiles(refPyr, altPyr, tilesX, tilesY, allShifts[f]);
    }

    const uint16_t* refData = session->frames[refIdx].data();
    const float tau = std::max(14.0f, session->noiseSigma * 2.6f);
    const float invTau = 1.0f / tau;
    const int whiteLvl = session->whiteLevel;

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
                int shiftX[kMaxFrames];
                int shiftY[kMaxFrames];
                for (int f = 0; f < numFrames; ++f) {
                    if (f == refIdx) {
                        tileWeights[f] = 1.0f;
                        shiftX[f] = 0;
                        shiftY[f] = 0;
                        continue;
                    }
                    const Shift2D s = allShifts[f][tileIdx];
                    const int dxFull = s.dx * 2;
                    const int dyFull = s.dy * 2;
                    shiftX[f] = dxFull;
                    shiftY[f] = dyFull;

                    if (x0 + dxFull < 0 || y0 + dyFull < 0 ||
                        x1 + dxFull > w || y1 + dyFull > h) {
                        tileWeights[f] = 0.0f;
                        continue;
                    }

                    const uint16_t* altData = session->frames[f].data();
                    int64_t diffSum = 0;
                    int samples = 0;
                    for (int y = y0; y < y1; y += 2) {
                        const uint16_t* rRow = refData + static_cast<size_t>(y) * w;
                        const uint16_t* aRow = altData + static_cast<size_t>(y + dyFull) * w;
                        for (int x = x0; x < x1; x += 2) {
                            int d = static_cast<int>(rRow[x]) - static_cast<int>(aRow[x + dxFull]);
                            diffSum += (d < 0 ? -d : d);
                            ++samples;
                        }
                    }
                    float meanDiff = samples > 0 ? (static_cast<float>(diffSum) / samples) : 999.0f;
                    float tileTau = tau;
                    if (calibrated[f] && calibrated[refIdx]) {
                        const float signal = refData[y0*w+x0];
                        const float range = session->whiteLevel-session->blackLevel;
                        tileTau = 3.f*std::sqrt(m55::noiseVariance(signal, session->blackLevel, range, noise+f*8) +
                            m55::noiseVariance(signal, session->blackLevel, range, noise+refIdx*8));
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
                        const float refVal = static_cast<float>(rRow[x]);
                        float accVal = refVal;
                        float accW = 1.0f;

                        for (int f = 0; f < numFrames; ++f) {
                            if (f == refIdx) continue;
                            const float tw = tileWeights[f];
                            if (tw < 0.04f) continue;

                            const uint16_t* altData = session->frames[f].data();
                            const float altVal = static_cast<float>(
                                altData[static_cast<size_t>(y + shiftY[f]) * w + (x + shiftX[f])]
                            );
                            float pw;
                            if (calibrated[f] && calibrated[refIdx]) {
                                const int channel = (y%2)*2 + x%2; // verified GBRG channel layout
                                const float range = session->whiteLevel-session->blackLevel;
                                const float rv = m55::noiseVariance(refVal, session->blackLevel, range, noise+refIdx*8+channel*2);
                                const float av = m55::noiseVariance(altVal, session->blackLevel, range, noise+f*8+channel*2);
                                const float d = (altVal-refVal)/(4.685f*std::sqrt(rv+av));
                                const float gate = std::max(0.f, 1.f-d*d);
                                // Tukey rejects motion outside the noise confidence interval.
                                // Variance weighting prefers cleaner frames without smoothing the reference.
                                pw = tw*gate*gate*std::clamp(rv/av, .25f, 4.f);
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

    // Release up to 192 MiB before allocating the tone-mapping pyramid.
    session->frames.clear();
    {
        if (useLocalToneMapping) {
            renderPreviewLocalToneMap(
                outRaw, w, h, session->blackLevel, session->whiteLevel,
                rGain, gGain, bGain, outRgba
            );
        } else {
            renderPreviewGlobalFilmic(
                outRaw, w, h, session->blackLevel, session->whiteLevel,
                rGain, gGain, bGain, outRgba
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
