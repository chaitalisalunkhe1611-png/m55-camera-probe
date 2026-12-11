#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define M55_HAS_NEON 1
#else
#define M55_HAS_NEON 0
#endif

namespace {

constexpr const char* kLogTag = "M55NightNative";
constexpr int kNumThreads = 4;  // Snapdragon 7 Gen 1 has 4 big Cortex-A710 cores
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

// Fast center-crop green-channel Laplacian variance for reference frame selection
double computeSharpnessScore(const uint16_t* raw, int width, int height) {
    const int x0 = (width / 4) & ~1;
    const int x1 = ((width * 3) / 4) & ~1;
    const int y0 = (height / 4) & ~1;
    const int y1 = ((height * 3) / 4) & ~1;

    double sumSq = 0.0;
    int64_t count = 0;
    // Step by 4 pixels (2 Bayer quads) for speed; G0 is at (even y, even x) in GBRG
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
                // Load 16 uint16 pixels from each row as de-interleaved even/odd pairs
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

    std::vector<std::thread> threads;
    threads.reserve(kNumThreads);
    for (int t = 0; t < kNumThreads; ++t) threads.emplace_back(worker, t);
    for (auto& th : threads) th.join();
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
    if (ax < 0 || ay < 0 || ax + patchSize > w || ay + patchSize > h) {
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

    std::vector<std::thread> threads;
    threads.reserve(kNumThreads);
    for (int t = 0; t < kNumThreads; ++t) threads.emplace_back(worker, t);
    for (auto& th : threads) th.join();
}

// Fast half-res GBRG demosaic + white balance + filmic S-curve + sRGB gamma into RGBA8888
void renderPreviewRgba(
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

    // Precompute sRGB gamma + subtle filmic highlight rolloff LUT (4096 entries)
    constexpr int kLutSize = 4096;
    uint8_t gammaLut[kLutSize];
    for (int i = 0; i < kLutSize; ++i) {
        float x = static_cast<float>(i) / static_cast<float>(kLutSize - 1);
        // Gentle shadow lift + ACES-like filmic shoulder
        float exposed = x * 1.45f;
        float mapped = (exposed * (2.51f * exposed + 0.03f)) /
                       (exposed * (2.43f * exposed + 0.59f) + 0.14f);
        mapped = std::clamp(mapped, 0.0f, 1.0f);
        float srgb = (mapped <= 0.0031308f)
                         ? (12.92f * mapped)
                         : (1.055f * std::pow(mapped, 1.0f / 2.4f) - 0.055f);
        gammaLut[i] = static_cast<uint8_t>(std::clamp(srgb * 255.0f + 0.5f, 0.0f, 255.0f));
    }

    auto worker = [&](int tIdx) {
        const int yStart = (ph * tIdx) / kNumThreads;
        const int yEnd = (ph * (tIdx + 1)) / kNumThreads;
        for (int py = yStart; py < yEnd; ++py) {
            const uint16_t* r0 = mergedRaw + (py * 2) * width;
            const uint16_t* r1 = r0 + width;
            uint8_t* dst = outRgba + static_cast<size_t>(py) * pw * 4;
            for (int px = 0; px < pw; ++px) {
                int x = px * 2;
                // SM-M556B ID 0 & ID 1 Bayer CFA is GBRG:
                // Row 0: G0, B
                // Row 1: R,  G1
                float g0 = std::max(0.0f, static_cast<float>(r0[x]) - blackLevel) * invRange;
                float b  = std::max(0.0f, static_cast<float>(r0[x + 1]) - blackLevel) * invRange;
                float r  = std::max(0.0f, static_cast<float>(r1[x]) - blackLevel) * invRange;
                float g1 = std::max(0.0f, static_cast<float>(r1[x + 1]) - blackLevel) * invRange;
                float g  = 0.5f * (g0 + g1);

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

    std::vector<std::thread> threads;
    threads.reserve(kNumThreads);
    for (int t = 0; t < kNumThreads; ++t) threads.emplace_back(worker, t);
    for (auto& th : threads) th.join();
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
) {
    auto* session = new BurstSession();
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
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jint JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeAddFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject rawDirectBuffer,
    jint rowStrideBytes
) {
    auto* session = reinterpret_cast<BurstSession*>(handle);
    if (!session || !rawDirectBuffer) return -1;
    if (static_cast<int>(session->frames.size()) >= session->maxFrames) {
        return static_cast<jint>(session->frames.size());
    }

    auto* srcBytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rawDirectBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(rawDirectBuffer);
    if (!srcBytes || capacity <= 0) return -1;

    const int w = session->width;
    const int h = session->height;
    const size_t rowBytes = static_cast<size_t>(w) * sizeof(uint16_t);
    std::vector<uint16_t> frame(static_cast<size_t>(w) * h);

    if (static_cast<size_t>(rowStrideBytes) == rowBytes) {
        const size_t copyBytes = std::min(static_cast<size_t>(capacity), rowBytes * h);
        std::memcpy(frame.data(), srcBytes, copyBytes);
    } else {
        for (int y = 0; y < h; ++y) {
            const size_t offset = static_cast<size_t>(y) * static_cast<size_t>(rowStrideBytes);
            if (offset + rowBytes <= static_cast<size_t>(capacity)) {
                std::memcpy(frame.data() + static_cast<size_t>(y) * w, srcBytes + offset, rowBytes);
            }
        }
    }

    // Score only first 3 frames to pick sharpest reference with minimal shutter lag
    double score = 0.0;
    if (session->frames.size() < 3) {
        score = computeSharpnessScore(frame.data(), w, h);
    }
    session->sharpnessScores.push_back(score);
    session->frames.push_back(std::move(frame));

    return static_cast<jint>(session->frames.size());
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
    jfloat bGain
) {
    auto* session = reinterpret_cast<BurstSession*>(handle);
    if (!session) return -1;

    const int numFrames = static_cast<int>(session->frames.size());
    if (numFrames <= 0 || !outMergedRawBuffer) {
        delete session;
        return -1;
    }

    auto* outRaw = static_cast<uint16_t*>(env->GetDirectBufferAddress(outMergedRawBuffer));
    auto* outRgba = outPreviewRgbaBuffer
                        ? static_cast<uint8_t*>(env->GetDirectBufferAddress(outPreviewRgbaBuffer))
                        : nullptr;
    if (!outRaw) {
        delete session;
        return -1;
    }

    const int w = session->width;
    const int h = session->height;
    const size_t numPixels = static_cast<size_t>(w) * h;

    // 1. Pick sharpest reference frame among first 3 frames
    int refIdx = 0;
    const int refCandidates = std::min(3, numFrames);
    for (int i = 1; i < refCandidates; ++i) {
        if (session->sharpnessScores[i] > session->sharpnessScores[refIdx]) {
            refIdx = i;
        }
    }

    if (numFrames == 1) {
        std::memcpy(outRaw, session->frames[0].data(), numPixels * sizeof(uint16_t));
        if (outRgba) {
            renderPreviewRgba(
                outRaw, w, h, session->blackLevel, session->whiteLevel,
                rGain, gGain, bGain, outRgba
            );
        }
        delete session;
        return 0;
    }

    // 2. Build reference pyramid + align all alternate frames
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

    // 3. Robust noise-adaptive temporal merge (4 threads)
    const uint16_t* refData = session->frames[refIdx].data();
    const float tau = std::max(14.0f, session->noiseSigma * 2.6f);
    const float invTau = 1.0f / tau;
    const int whiteLvl = session->whiteLevel;

    auto mergeWorker = [&](int tIdx) {
        const int tyStart = (tilesY * tIdx) / kNumThreads;
        const int tyEnd = (tilesY * (tIdx + 1)) / kNumThreads;
        const int fullTile = kTileSizeHalf * 2;  // 32x32 full-res Bayer pixels

        for (int ty = tyStart; ty < tyEnd; ++ty) {
            const int y0 = ty * fullTile;
            const int y1 = std::min(y0 + fullTile, h);
            for (int tx = 0; tx < tilesX; ++tx) {
                const int x0 = tx * fullTile;
                const int x1 = std::min(x0 + fullTile, w);
                const size_t tileIdx = static_cast<size_t>(ty) * tilesX + tx;

                // Precompute per-frame robust tile weight for this 32x32 block
                float tileWeights[16];
                int shiftX[16];
                int shiftY[16];
                for (int f = 0; f < numFrames; ++f) {
                    if (f == refIdx) {
                        tileWeights[f] = 1.0f;
                        shiftX[f] = 0;
                        shiftY[f] = 0;
                        continue;
                    }
                    const Shift2D s = allShifts[f][tileIdx];
                    const int dxFull = s.dx * 2;  // Strictly even -> preserves GBRG Bayer phase
                    const int dyFull = s.dy * 2;
                    shiftX[f] = dxFull;
                    shiftY[f] = dyFull;

                    if (x0 + dxFull < 0 || y0 + dyFull < 0 ||
                        x1 + dxFull > w || y1 + dyFull > h) {
                        tileWeights[f] = 0.0f;
                        continue;
                    }

                    // Measure tile L1 difference on subsampled 2x2 grid for ghost rejection
                    const uint16_t* altData = session->frames[f].data();
                    int64_t diffSum = 0;
                    int samples = 0;
                    for (int y = y0; y < y1; y += 2) {
                        const uint16_t* rRow = refData + static_cast<size_t>(y) * w;
                        const uint16_t* aRow = altData + static_cast<size_t>(y + dyFull) * w + dxFull;
                        for (int x = x0; x < x1; x += 2) {
                            int d = static_cast<int>(rRow[x]) - static_cast<int>(aRow[x]);
                            diffSum += (d < 0 ? -d : d);
                            ++samples;
                        }
                    }
                    float meanDiff = samples > 0 ? (static_cast<float>(diffSum) / samples) : 999.0f;
                    float ratio = meanDiff * invTau;
                    float r2 = ratio * ratio;
                    tileWeights[f] = 1.0f / (1.0f + r2 * r2);  // Smooth Tukey/Wiener falloff
                }

                // Accumulate pixels in tile with per-pixel outlier clamping to avoid seam/ghost edges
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
                            const float d = std::abs(altVal - refVal) * invPixelTau;
                            const float pw = tw / (1.0f + d * d);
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

    std::vector<std::thread> threads;
    threads.reserve(kNumThreads);
    for (int t = 0; t < kNumThreads; ++t) threads.emplace_back(mergeWorker, t);
    for (auto& th : threads) th.join();

    if (outRgba) {
        renderPreviewRgba(
            outRaw, w, h, session->blackLevel, session->whiteLevel,
            rGain, gGain, bGain, outRgba
        );
    }

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Merged %d RAW frames (%dx%d), refIdx=%d",
        numFrames, w, h, refIdx
    );

    delete session;
    return static_cast<jint>(refIdx);
}

JNIEXPORT void JNICALL
Java_com_m55_camera_night_NightBurstProcessor_nativeCancelBurst(
    JNIEnv*,
    jobject,
    jlong handle
) {
    auto* session = reinterpret_cast<BurstSession*>(handle);
    delete session;
}

}  // extern "C"
