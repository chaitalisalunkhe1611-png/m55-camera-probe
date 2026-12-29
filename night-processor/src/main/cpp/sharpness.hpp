#pragma once
// Pass-8D reduced-luma sharpness score (docs/research-pass-8.md §5D):
// variance of the Laplacian, brightness-normalised, ROI-weighted.
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace m55 {

inline float sharpnessRegion(const uint8_t* luma, int w, int h,
                             int x0, int y0, int x1, int y1) {
    x0 = std::clamp(x0, 0, w - 1); x1 = std::clamp(x1, 0, w - 1);
    y0 = std::clamp(y0, 0, h - 1); y1 = std::clamp(y1, 0, h - 1);
    if (!luma || x1 - x0 < 8 || y1 - y0 < 8) return 0.f;
    double mean = 0.0;
    int64_t count = 0;
    for (int y = y0; y <= y1; ++y) {
        const uint8_t* row = luma + static_cast<size_t>(y) * w;
        for (int x = x0; x <= x1; ++x) { mean += row[x]; ++count; }
    }
    if (count <= 0) return 0.f;
    mean /= double(count);
    double lapMean = 0.0, lapSq = 0.0;
    int64_t n = 0;
    for (int y = std::max(y0, 1); y < std::min(y1, h - 2); ++y) {
        const uint8_t* c = luma + static_cast<size_t>(y) * w;
        const uint8_t* u = c - w;
        const uint8_t* d = c + w;
        for (int x = std::max(x0, 1); x < std::min(x1, w - 2); ++x) {
            const double lap = 4.0 * c[x] - c[x - 1] - c[x + 1] - u[x] - d[x];
            lapMean += lap;
            lapSq += lap * lap;
            ++n;
        }
    }
    if (n <= 0) return 0.f;
    lapMean /= double(n);
    const double var = lapSq / double(n) - lapMean * lapMean;
    const double denom = (mean + 16.0) * (mean + 16.0);
    const double score = std::max(0.0, var) / denom;
    return std::isfinite(score) ? float(score) : 0.f;
}

// ROI in pixels; pass roiR<=roiL (or any degenerate box) for centre weighting
// handled by the caller supplying the centre box. Combines 40% full-frame
// with 60% ROI when the ROI is usable.
inline float sharpnessScore(const uint8_t* luma, int w, int h,
                            int roiL, int roiT, int roiR, int roiB) {
    if (!luma || w < 16 || h < 16) return 0.f;
    const float full = sharpnessRegion(luma, w, h, 0, 0, w - 1, h - 1);
    const bool roiOk = roiR - roiL >= 16 && roiB - roiT >= 16 &&
                       roiL >= 0 && roiT >= 0 && roiR < w && roiB < h;
    if (!roiOk) return full;
    const float roi = sharpnessRegion(luma, w, h, roiL, roiT, roiR, roiB);
    return 0.4f * full + 0.6f * roi;
}

} // namespace m55
