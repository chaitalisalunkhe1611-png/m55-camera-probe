#pragma once
// Pass-8A streaming RAW accumulator (docs/research-pass-8.md §5A).
// Memory is independent of frame count: sum[u32] (+ peak[u16] for Trails)
// plus the caller's single input frame. No frames are retained.
#include "parallel.hpp"
#include "raw_quality.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>
#include <cstring>
#include <vector>

namespace m55 {

inline uint16_t loadU16(const uint8_t* p) {
    uint16_t v;
    std::memcpy(&v, p, 2);
    return v;
}

class LongExposureAccumulator {
public:
    // blacks/noise: 4 CFA channels (row-major quad order), noise = [S,O]x4
    // (NaN pair entries fall back to the first-two-frames estimate, then to
    // fallbackSigma). maxFrames is a defensive native bound (run policy caps
    // at 64; overflow proof in research-pass-8 §6 covers 4096 easily).
    bool begin(int w, int h, bool trails, const float* blacks, int white,
               const float* noise, float fallbackSigma, int maxFrames = 64) {
        if (w <= 0 || h <= 0 || w > 4096 || h > 3072 ||
            static_cast<int64_t>(w) * h > 4096LL * 3072LL || white < 2 || white > 65535) return false;
        if (maxFrames < 1 || maxFrames > 4096 || !std::isfinite(fallbackSigma) || fallbackSigma < 0.f) return false;
        const double fallbackVariance = double(fallbackSigma) * double(fallbackSigma);
        if (!std::isfinite(fallbackVariance) || fallbackVariance > std::numeric_limits<float>::max()) return false;
        int roundedBlacks[4];
        for (int i = 0; i < 4; ++i) {
            const float value = blacks ? blacks[i] : 64.f;
            if (!std::isfinite(value) || value < 0.f || value > 65535.f || value >= float(white)) return false;
            roundedBlacks[i] = int(value + 0.5f);
            // Rendering rounds the calibration to integer CFA offsets.  Do
            // not accept a value which becomes equal to the white level.
            if (roundedBlacks[i] >= white) return false;
        }
        w_ = w; h_ = h; trails_ = trails; white_ = white; maxFrames_ = maxFrames;
        fallbackVar_ = static_cast<float>(fallbackVariance);
        for (int i = 0; i < 4; ++i) {
            black_[i] = roundedBlacks[i];
            noise_[i * 2] = noise ? noise[i * 2] : std::numeric_limits<float>::quiet_NaN();
            noise_[i * 2 + 1] = noise ? noise[i * 2 + 1] : std::numeric_limits<float>::quiet_NaN();
        }
        const size_t n = static_cast<size_t>(w) * h;
        sum_.assign(n, 0);
        if (trails_) {
            peak_.assign(n, 0);
        } else {
            // A processor can be reused for a different mode.  Do not retain
            // the previous trails peak plane (or charge its RSS to Silk).
            std::vector<uint16_t>().swap(peak_);
        }
        count_ = 0;
        for (int i = 0; i < 4; ++i) { diffSq_[i] = 0.0; diffN_[i] = 0; }
        return true;
    }

    int frameCount() const { return count_; }
    int width() const { return w_; }
    int height() const { return h_; }
    bool trails() const { return trails_; }
    size_t bytesHeld() const { return sum_.size() * 4 + peak_.size() * 2; }

    void cancel() {
        std::vector<uint32_t>().swap(sum_);
        std::vector<uint16_t>().swap(peak_);
        count_ = 0;
    }

    // Suppressed, black-subtracted sample at (x,y) of one input plane.
    inline int32_t sampleSub(const uint8_t* base, int rowStrideBytes, int x, int y) const {
        auto rawAt = [&](int xx, int yy) -> int {
            return loadU16(base + static_cast<size_t>(yy) * rowStrideBytes + 2u * xx);
        };
        int v = rawAt(x, y);
        // Streaming form of m55::suppressHotPixels thresholds (same-CFA axis
        // neighbours at ±2 in the input plane; no frame copy is made).
        if (x >= 2 && y >= 2 && x + 2 < w_ && y + 2 < h_) {
            const int a = rawAt(x - 2, y), b = rawAt(x + 2, y);
            const int c = rawAt(x, y - 2), d = rawAt(x, y + 2);
            const int mx = std::max(std::max(a, b), std::max(c, d));
            const int mean = (a + b + c + d + 2) >> 2;
            if (v > mx + 48 && v > mean + 96) v = mean;
        }
        const int ch = (y & 1) * 2 + (x & 1);
        const int sub = v - black_[ch];
        return sub > 0 ? sub : 0;
    }

    // Returns the accepted frame count (>0), or -1 on bad input / cap.
    int addFrame(const uint8_t* base, int rowStrideBytes) {
        if (!base || sum_.empty() || count_ >= maxFrames_) return -1;
        if (rowStrideBytes < w_ * 2) return -1;
        const bool estimateNoise = trails_ && count_ == 1;
        if (trails_) {
            for (int qy = 0; qy + 1 < h_; qy += 2) {
                size_t quadBase = static_cast<size_t>(qy) * w_;
                for (int qx = 0; qx + 1 < w_; qx += 2) {
                    const size_t i0 = quadBase + qx;
                    const int32_t s0 = sampleSub(base, rowStrideBytes, qx, qy);
                    const int32_t s1 = sampleSub(base, rowStrideBytes, qx + 1, qy);
                    const int32_t s2 = sampleSub(base, rowStrideBytes, qx, qy + 1);
                    const int32_t s3 = sampleSub(base, rowStrideBytes, qx + 1, qy + 1);
                    if (estimateNoise) {
                        accumulateDiff(i0, s0, qx, qy);
                        accumulateDiff(i0 + 1, s1, qx + 1, qy);
                        accumulateDiff(i0 + w_, s2, qx, qy + 1);
                        accumulateDiff(i0 + w_ + 1, s3, qx + 1, qy + 1);
                    }
                    sum_[i0] += static_cast<uint32_t>(s0);
                    sum_[i0 + 1] += static_cast<uint32_t>(s1);
                    sum_[i0 + w_] += static_cast<uint32_t>(s2);
                    sum_[i0 + w_ + 1] += static_cast<uint32_t>(s3);
                    const int quadSum = s0 + s1 + s2 + s3;
                    const int stored = peak_[i0] + peak_[i0 + 1] + peak_[i0 + w_] + peak_[i0 + w_ + 1];
                    if (quadSum > stored) {
                        peak_[i0] = static_cast<uint16_t>(s0);
                        peak_[i0 + 1] = static_cast<uint16_t>(s1);
                        peak_[i0 + w_] = static_cast<uint16_t>(s2);
                        peak_[i0 + w_ + 1] = static_cast<uint16_t>(s3);
                    }
                }
                // Odd tail column (w odd): accumulate without peak quad.
                if (w_ & 1) {
                    for (int y = qy; y < qy + 2 && y < h_; ++y) {
                        const int32_t s = sampleSub(base, rowStrideBytes, w_ - 1, y);
                        sum_[static_cast<size_t>(y) * w_ + (w_ - 1)] += static_cast<uint32_t>(s);
                    }
                }
            }
            if (h_ & 1) {
                const int y = h_ - 1;
                for (int x = 0; x < w_; ++x) {
                    const int32_t s = sampleSub(base, rowStrideBytes, x, y);
                    sum_[static_cast<size_t>(y) * w_ + x] += static_cast<uint32_t>(s);
                }
            }
        } else {
            for (int y = 0; y < h_; ++y) {
                size_t row = static_cast<size_t>(y) * w_;
                for (int x = 0; x < w_; ++x) {
                    sum_[row + x] += static_cast<uint32_t>(sampleSub(base, rowStrideBytes, x, y));
                }
            }
        }
        return ++count_;
    }

    float channelVariance(int ch, float meanSub) const {
        const float* pair = &noise_[ch * 2];
        if (std::isfinite(pair[0]) && std::isfinite(pair[1]) && pair[0] >= 0.f && pair[1] >= 0.f) {
            return noiseVariance(meanSub + float(black_[ch]), float(black_[ch]),
                                 float(std::max(1, white_ - black_[ch])), pair);
        }
        if (diffN_[ch] > 0) {
            const double estimated = diffSq_[ch] / (2.0 * double(diffN_[ch]));
            if (estimated > 0.0 && std::isfinite(estimated)) return float(estimated);
        }
        return fallbackVar_;
    }

    // Computes the finished mosaic into caller storage, frees sum/peak,
    // then renders half-res RGBA. Returns frame count, or -1 when empty.
    int finish(uint16_t* mosaic, uint8_t* rgba, float rGain, float gGain, float bGain) {
        if (!mosaic || count_ <= 0 || sum_.empty()) return -1;
        const int n = count_;
        const int halfN = n / 2;
        if (!trails_) {
            m55::parallel([&](int t) {
                const int y0 = h_ * t / kNumThreads;
                const int y1 = h_ * (t + 1) / kNumThreads;
                for (int y = y0; y < y1; ++y) {
                    const int chRow = (y & 1) * 2;
                    const size_t row = static_cast<size_t>(y) * w_;
                    for (int x = 0; x < w_; ++x) {
                        const int ch = chRow + (x & 1);
                        const uint32_t mean = (sum_[row + x] + uint32_t(halfN)) / uint32_t(n);
                        int out = int(mean) + black_[ch];
                        mosaic[row + x] = static_cast<uint16_t>(std::clamp(out, 0, white_));
                    }
                }
            });
        } else {
            m55::parallel([&](int t) {
                const int qh = (h_ + 1) / 2;
                const int qy0 = qh * t / kNumThreads;
                const int qy1 = qh * (t + 1) / kNumThreads;
                for (int qy = qy0; qy < qy1; ++qy) {
                    const int y = qy * 2;
                    if (y + 1 >= h_) {
                        for (int x = 0; x < w_; ++x) {
                            const size_t i = static_cast<size_t>(y) * w_ + x;
                            const int ch = (y & 1) * 2 + (x & 1);
                            const int out = int((sum_[i] + uint32_t(halfN)) / uint32_t(n)) + black_[ch];
                            mosaic[i] = static_cast<uint16_t>(std::clamp(out, 0, white_));
                        }
                        continue;
                    }
                    for (int x = 0; x + 1 < w_; x += 2) finishTrailsQuad(mosaic, x, y, n);
                    if (w_ & 1) {
                        for (int yy = y; yy < y + 2; ++yy) {
                            const size_t i = static_cast<size_t>(yy) * w_ + (w_ - 1);
                            const int ch = (yy & 1) * 2 + ((w_ - 1) & 1);
                            const int out = int((sum_[i] + uint32_t(halfN)) / uint32_t(n)) + black_[ch];
                            mosaic[i] = static_cast<uint16_t>(std::clamp(out, 0, white_));
                        }
                    }
                }
            });
        }
        // Free accumulator buffers before rendering (research-pass-8 §5A.3).
        std::vector<uint32_t>().swap(sum_);
        std::vector<uint16_t>().swap(peak_);
        const int frames = count_;
        count_ = 0;
        if (rgba) renderRgba(mosaic, rgba, rGain, gGain, bGain);
        return frames;
    }

private:
    void accumulateDiff(size_t idx, int32_t curSub, int x, int y) {
        const double d = double(curSub) - double(sum_[idx]);
        const int ch = (y & 1) * 2 + (x & 1);
        diffSq_[ch] += d * d;
        diffN_[ch] += 1;
    }

    void finishTrailsQuad(uint16_t* mosaic, int x, int y, int n) {
        const size_t i0 = static_cast<size_t>(y) * w_ + x;
        const size_t idx[4] = {i0, i0 + 1, i0 + w_, i0 + w_ + 1};
        const int xs[4] = {x, x + 1, x, x + 1};
        const int ys[4] = {y, y, y + 1, y + 1};
        float meanSub[4];
        double varSum = 0.0; // variance of the peak quad-sum + mean quad-sum
        int meanSum = 0, peakSum = 0;
        for (int k = 0; k < 4; ++k) {
            meanSub[k] = float(sum_[idx[k]]) / float(n);
            meanSum += int(meanSub[k] + 0.5f);
            peakSum += peak_[idx[k]];
            const int ch = (ys[k] & 1) * 2 + (xs[k] & 1);
            varSum += double(channelVariance(ch, meanSub[k]));
        }
        const double sigma = std::sqrt(varSum * (1.0 + 1.0 / double(n)));
        const double diff = double(peakSum - meanSum);
        double wgt = 0.0;
        if (sigma > 0.0 && std::isfinite(sigma)) {
            double t = (diff - 3.0 * sigma) / (3.0 * sigma);
            t = std::clamp(t, 0.0, 1.0);
            wgt = t * t * (3.0 - 2.0 * t);
        }
        for (int k = 0; k < 4; ++k) {
            const int ch = (ys[k] & 1) * 2 + (xs[k] & 1);
            const double mixed = double(meanSub[k]) + wgt * (double(peak_[idx[k]]) - double(meanSub[k]));
            int out = int(std::floor(mixed + 0.5)) + black_[ch];
            mosaic[idx[k]] = static_cast<uint16_t>(std::clamp(out, 0, white_));
        }
    }

    void renderRgba(const uint16_t* mosaic, uint8_t* rgba, float rGain, float gGain, float bGain) {
        const int pw = w_ / 2, ph = h_ / 2;
        const int blackScalar = (black_[0] + black_[1] + black_[2] + black_[3] + 2) / 4;
        const bool uniformBlack = black_[0] == black_[1] && black_[0] == black_[2] &&
                                  black_[0] == black_[3];
        const float inv = 1.0f / float(std::max(1, white_ - blackScalar));
        float channelInv[4];
        for (int ch = 0; ch < 4; ++ch) {
            channelInv[ch] = 1.0f / float(std::max(1, white_ - black_[ch]));
        }
        m55::parallel([&](int t) {
            const int y0 = ph * t / kNumThreads;
            const int y1 = ph * (t + 1) / kNumThreads;
            for (int py = y0; py < y1; ++py) {
                uint8_t* dst = rgba + static_cast<size_t>(py) * pw * 4;
                for (int px = 0; px < pw; ++px) {
                    float r, g, b;
                    if (uniformBlack) {
                        demosaicQuad(mosaic, w_, h_, px * 2, py * 2, blackScalar, inv, r, g, b);
                    } else {
                        demosaicQuad(mosaic, w_, h_, px * 2, py * 2, black_, channelInv, r, g, b);
                    }
                    auto enc = [](float v) -> uint8_t {
                        if (!std::isfinite(v)) return 0;
                        const float c = std::clamp(v, 0.f, 1.f);
                        const float srgb = c <= 0.0031308f ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
                        return static_cast<uint8_t>(std::clamp(srgb, 0.f, 1.f) * 255.f + 0.5f);
                    };
                    dst[px * 4] = enc(r * rGain);
                    dst[px * 4 + 1] = enc(g * gGain);
                    dst[px * 4 + 2] = enc(b * bGain);
                    dst[px * 4 + 3] = 255;
                }
            }
        });
    }

    int w_ = 0, h_ = 0, white_ = 1023, maxFrames_ = 64;
    bool trails_ = false;
    int black_[4] = {64, 64, 64, 64};
    float noise_[8] = {std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN(),
                       std::numeric_limits<float>::quiet_NaN()};
    float fallbackVar_ = 144.f;
    std::vector<uint32_t> sum_;
    std::vector<uint16_t> peak_;
    int count_ = 0;
    double diffSq_[4] = {0, 0, 0, 0};
    int64_t diffN_[4] = {0, 0, 0, 0};
};

} // namespace m55
