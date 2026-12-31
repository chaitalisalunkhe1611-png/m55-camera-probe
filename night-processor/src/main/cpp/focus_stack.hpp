#pragma once
// Pass-8C focus stacking on demosaiced JPEG frames
// (docs/research-pass-8.md §5C): global translation+scale registration
// (focus breathing), 6-level int16 Laplacian pyramid fusion, half-res
// chroma from the level-1 luma decision. One frame at a time; only the
// fused pyramid and the current pyramid coexist.
#include "parallel.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

namespace m55 {

// Normalised transform: aligned(p) = sample(cur, c + k*(p-c) + t*(size-1))
// with c = (size-1)/2 per axis; t is in fractions of the axis length.
struct StackTransform {
    float scale = 1.f;
    float tx = 0.f; // fraction of width
    float ty = 0.f; // fraction of height
    float residual = std::numeric_limits<float>::max();
    bool ok = false;
};

inline float sampleBilinearU8(const uint8_t* img, int w, int h, float fx, float fy) {
    const float cx = std::clamp(fx, 0.f, float(w - 1));
    const float cy = std::clamp(fy, 0.f, float(h - 1));
    const int x0 = int(cx), y0 = int(cy);
    const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    const float ax = cx - x0, ay = cy - y0;
    const float top = img[static_cast<size_t>(y0) * w + x0] * (1 - ax) +
                      img[static_cast<size_t>(y0) * w + x1] * ax;
    const float bot = img[static_cast<size_t>(y1) * w + x0] * (1 - ax) +
                      img[static_cast<size_t>(y1) * w + x1] * ax;
    return top * (1 - ay) + bot * ay;
}

inline void downsamplePlaneU8(const uint8_t* src, int sw, int sh, uint8_t* dst) {
    const int dw = (sw + 1) / 2, dh = (sh + 1) / 2;
    for (int y = 0; y < dh; ++y) {
        const int sy = y * 2;
        const int uy = std::max(sy - 1, 0), dy = std::min(sy + 1, sh - 1);
        for (int x = 0; x < dw; ++x) {
            const int sx = x * 2;
            const int lx = std::max(sx - 1, 0), rx = std::min(sx + 1, sw - 1);
            const int sum = src[static_cast<size_t>(uy) * sw + lx] +
                            2 * src[static_cast<size_t>(uy) * sw + sx] +
                            src[static_cast<size_t>(uy) * sw + rx] +
                            2 * src[static_cast<size_t>(sy) * sw + lx] +
                            4 * src[static_cast<size_t>(sy) * sw + sx] +
                            2 * src[static_cast<size_t>(sy) * sw + rx] +
                            src[static_cast<size_t>(dy) * sw + lx] +
                            2 * src[static_cast<size_t>(dy) * sw + sx] +
                            src[static_cast<size_t>(dy) * sw + rx];
            dst[static_cast<size_t>(y) * dw + x] = static_cast<uint8_t>((sum + 8) >> 4);
        }
    }
}

inline float sadForTransform(const uint8_t* ref, const uint8_t* cur, int w, int h,
                             float k, float txPx, float tyPx, int step) {
    const float cx = (w - 1) * 0.5f, cy = (h - 1) * 0.5f;
    double sum = 0.0;
    int64_t n = 0;
    for (int y = 0; y < h; y += step) {
        for (int x = 0; x < w; x += step) {
            const float sx = cx + k * (x - cx) + txPx;
            const float sy = cy + k * (y - cy) + tyPx;
            if (sx < 0.f || sx > w - 1 || sy < 0.f || sy > h - 1) continue;
            const float v = sampleBilinearU8(cur, w, h, sx, sy);
            sum += std::abs(float(ref[static_cast<size_t>(y) * w + x]) - v);
            ++n;
        }
    }
    return n > 0 ? float(sum / double(n)) : std::numeric_limits<float>::max();
}

// Coarse-to-fine (k, tx, ty) search on two same-size luma planes, then a
// sub-pixel parabolic refinement. Returns the normalised transform.
inline StackTransform estimateRegistration(const uint8_t* ref, const uint8_t* cur, int w, int h) {
    StackTransform best;
    if (!ref || !cur || w < 32 || h < 32) return best;
    // Coarse plane: quarter of the input (min dims 64x48 for the search).
    const int shrink = std::max(1, std::min(w / 192, h / 144));
    std::vector<uint8_t> refC, curC;
    const uint8_t *refS = ref, *curS = cur;
    int sw = w, sh = h;
    if (shrink > 1) {
        refC.resize(static_cast<size_t>((w + shrink - 1) / shrink) * ((h + shrink - 1) / shrink));
        curC.resize(refC.size());
        // Box-average by the shrink factor (planes here are luma already).
        const int dw = (w + shrink - 1) / shrink, dh = (h + shrink - 1) / shrink;
        auto box = [&](const uint8_t* src, uint8_t* dst) {
            for (int y = 0; y < dh; ++y) for (int x = 0; x < dw; ++x) {
                int s = 0, c = 0;
                for (int dy = 0; dy < shrink; ++dy) for (int dx = 0; dx < shrink; ++dx) {
                    const int sx = x * shrink + dx, sy = y * shrink + dy;
                    if (sx < w && sy < h) { s += src[static_cast<size_t>(sy) * w + sx]; ++c; }
                }
                dst[static_cast<size_t>(y) * dw + x] = static_cast<uint8_t>(c ? s / c : 0);
            }
        };
        box(ref, refC.data());
        box(cur, curC.data());
        refS = refC.data(); curS = curC.data();
        sw = dw; sh = dh;
    }
    float bestK = 1.f, bestTx = 0.f, bestTy = 0.f;
    float bestSad = sadForTransform(refS, curS, sw, sh, 1.f, 0.f, 0.f, 2);
    for (float k = 0.96f; k <= 1.0401f; k += 0.004f) {
        for (int ty = -8; ty <= 8; ++ty) for (int tx = -8; tx <= 8; ++tx) {
            if (k == 1.f && tx == 0 && ty == 0) continue;
            const float sad = sadForTransform(refS, curS, sw, sh, k, float(tx), float(ty), 2);
            if (sad < bestSad) { bestSad = sad; bestK = k; bestTx = float(tx); bestTy = float(ty); }
        }
    }
    // Refine on the original planes: k ±0.004 step 0.001, t ±3 px (scaled).
    const float scaleToFull = float(shrink);
    const float fullTx = bestTx * scaleToFull, fullTy = bestTy * scaleToFull;
    float rSad = sadForTransform(ref, cur, w, h, bestK, fullTx, fullTy, 4);
    float rK = bestK, rTx = fullTx, rTy = fullTy;
    for (float dk = -0.004f; dk <= 0.0041f; dk += 0.001f) {
        for (int dty = -3; dty <= 3; ++dty) for (int dtx = -3; dtx <= 3; ++dtx) {
            const float sad = sadForTransform(ref, cur, w, h, bestK + dk, fullTx + dtx, fullTy + dty, 4);
            if (sad < rSad) { rSad = sad; rK = bestK + dk; rTx = fullTx + dtx; rTy = fullTy + dty; }
        }
    }
    // Parabolic sub-pixel on tx/ty at the winner.
    auto subPx = [&](float centre, float step, bool isX) {
        const float s0 = sadForTransform(ref, cur, w, h, rK,
                                         isX ? centre - step : rTx, isX ? rTy : centre - step, 3);
        const float s1 = sadForTransform(ref, cur, w, h, rK,
                                         isX ? centre : rTx, isX ? rTy : centre, 3);
        const float s2 = sadForTransform(ref, cur, w, h, rK,
                                         isX ? centre + step : rTx, isX ? rTy : centre + step, 3);
        const float denom = s0 - 2.f * s1 + s2;
        if (denom <= 1e-6f) return 0.f;
        return std::clamp(0.5f * (s0 - s2) / denom, -1.f, 1.f) * step;
    };
    rTx += subPx(rTx, 1.f, true);
    rTy += subPx(rTy, 1.f, false);
    const float residual = sadForTransform(ref, cur, w, h, rK, rTx, rTy, 2);
    const float identityFull = sadForTransform(ref, cur, w, h, 1.f, 0.f, 0.f, 2);
    best.scale = rK;
    best.tx = rTx / float(std::max(1, w - 1));
    best.ty = rTy / float(std::max(1, h - 1));
    best.residual = residual;
    // Blur differences between focus steps inflate any photometric
    // residual even when perfectly aligned, so acceptance compares the
    // fit against identity at the SAME resolution: accept when the fit
    // is good absolutely (<=24 DN) or clearly better than identity and
    // not worse than identity. Random/unrelated frames fail both.
    // (A ratio test alone is fooled by bilinear warp smoothing of noise,
    // which drops SAD ~25% for unrelated frames; the absolute cap binds.)
    best.ok = residual <= 24.f && residual <= identityFull + 2.f;
    return best;
}

// Fixed-point (16.16) bilinear warp of an RGBA frame by a normalised
// transform. out(p) = src(c + k*(p-c) + t*(size-1)).
inline void warpRgbaFixed(const uint8_t* src, int w, int h, const StackTransform& t, uint8_t* dst) {
    const int64_t cx16 = int64_t((w - 1) * 0.5f * 65536.f);
    const int64_t cy16 = int64_t((h - 1) * 0.5f * 65536.f);
    const int64_t k16 = int64_t(t.scale * 65536.f);
    const int64_t tx16 = int64_t(t.tx * float(w - 1) * 65536.f);
    const int64_t ty16 = int64_t(t.ty * float(h - 1) * 65536.f);
    for (int y = 0; y < h; ++y) {
        const int64_t sy16 = cy16 + (k16 * (int64_t(y) * 65536 - cy16) >> 16) + ty16;
        int64_t syi = sy16 >> 16;
        const int64_t fy = sy16 & 0xFFFF;
        const int y0 = int(std::clamp<int64_t>(syi, 0, h - 1));
        const int y1 = std::min(y0 + 1, h - 1);
        const uint8_t* r0 = src + static_cast<size_t>(y0) * w * 4;
        const uint8_t* r1 = src + static_cast<size_t>(y1) * w * 4;
        uint8_t* out = dst + static_cast<size_t>(y) * w * 4;
        for (int x = 0; x < w; ++x) {
            const int64_t sx16 = cx16 + (k16 * (int64_t(x) * 65536 - cx16) >> 16) + tx16;
            const int64_t sxi = sx16 >> 16;
            const int64_t fx = sx16 & 0xFFFF;
            const int x0 = int(std::clamp<int64_t>(sxi, 0, w - 1));
            const int x1 = std::min(x0 + 1, w - 1);
            const int64_t w00 = (65536 - fx) * (65536 - fy);
            const int64_t w10 = fx * (65536 - fy);
            const int64_t w01 = (65536 - fx) * fy;
            const int64_t w11 = fx * fy;
            for (int c = 0; c < 4; ++c) {
                const int64_t v = int64_t(r0[x0 * 4 + c]) * w00 + int64_t(r0[x1 * 4 + c]) * w10 +
                                  int64_t(r1[x0 * 4 + c]) * w01 + int64_t(r1[x1 * 4 + c]) * w11;
                out[x * 4 + c] = static_cast<uint8_t>(std::clamp<int64_t>((v + (1 << 31)) >> 32, 0, 255));
            }
            (void)syi;
        }
    }
}

struct Pyramid {
    // levels 0..4 Laplacian, level 5 Gaussian base. dims[level] = (wL, hL).
    std::vector<std::vector<int16_t>> lap;
    std::vector<int16_t> base;
    int dims[6][2] = {};
    void clear() {
        lap.clear(); base.clear();
        std::memset(dims, 0, sizeof(dims));
    }
};

inline int16_t clampI16(int v) { return static_cast<int16_t>(std::clamp(v, -32768, 32767)); }

inline void downsampleI16(const int16_t* src, int sw, int sh, int16_t* dst) {
    const int dw = (sw + 1) / 2, dh = (sh + 1) / 2;
    for (int y = 0; y < dh; ++y) {
        const int sy = y * 2;
        const int uy = std::max(sy - 1, 0), dy = std::min(sy + 1, sh - 1);
        for (int x = 0; x < dw; ++x) {
            const int sx = x * 2;
            const int lx = std::max(sx - 1, 0), rx = std::min(sx + 1, sw - 1);
            const int sum = src[static_cast<size_t>(uy) * sw + lx] +
                            2 * src[static_cast<size_t>(uy) * sw + sx] +
                            src[static_cast<size_t>(uy) * sw + rx] +
                            2 * src[static_cast<size_t>(sy) * sw + lx] +
                            4 * src[static_cast<size_t>(sy) * sw + sx] +
                            2 * src[static_cast<size_t>(sy) * sw + rx] +
                            src[static_cast<size_t>(dy) * sw + lx] +
                            2 * src[static_cast<size_t>(dy) * sw + sx] +
                            src[static_cast<size_t>(dy) * sw + rx];
            dst[static_cast<size_t>(y) * dw + x] = clampI16((sum + 8) >> 4);
        }
    }
}

inline void upsampleI16(const int16_t* src, int sw, int sh, int16_t* dst, int dw, int dh) {
    for (int y = 0; y < dh; ++y) {
        float fy = (y + 0.5f) * float(sh) / float(dh) - 0.5f;
        fy = std::clamp(fy, 0.f, float(sh - 1));
        const int y0 = int(fy), y1 = std::min(y0 + 1, sh - 1);
        const float ay = fy - y0;
        for (int x = 0; x < dw; ++x) {
            float fx = (x + 0.5f) * float(sw) / float(dw) - 0.5f;
            fx = std::clamp(fx, 0.f, float(sw - 1));
            const int x0 = int(fx), x1 = std::min(x0 + 1, sw - 1);
            const float ax = fx - x0;
            const float top = src[static_cast<size_t>(y0) * sw + x0] * (1 - ax) +
                              src[static_cast<size_t>(y0) * sw + x1] * ax;
            const float bot = src[static_cast<size_t>(y1) * sw + x0] * (1 - ax) +
                              src[static_cast<size_t>(y1) * sw + x1] * ax;
            dst[static_cast<size_t>(y) * dw + x] = clampI16(int(top * (1 - ay) + bot * ay + 0.5f));
        }
    }
}

inline void buildPyramidFromLuma(const uint8_t* luma, int w, int h, Pyramid& p) {
    p.clear();
    p.lap.resize(5);
    std::vector<int16_t> g(static_cast<size_t>(w) * h);
    for (size_t i = 0; i < g.size(); ++i) g[i] = luma[i];
    p.dims[0][0] = w; p.dims[0][1] = h;
    for (int level = 0; level < 5; ++level) {
        const int sw = p.dims[level][0], sh = p.dims[level][1];
        const int dw = (sw + 1) / 2, dh = (sh + 1) / 2;
        p.dims[level + 1][0] = dw; p.dims[level + 1][1] = dh;
        std::vector<int16_t> next(static_cast<size_t>(dw) * dh);
        downsampleI16(g.data(), sw, sh, next.data());
        // Upsample directly into the laplacian buffer, then subtract in
        // place -- no separate full-size upsample temporary.
        p.lap[level].assign(g.size(), 0);
        upsampleI16(next.data(), dw, dh, p.lap[level].data(), sw, sh);
        for (size_t i = 0; i < g.size(); ++i)
            p.lap[level][i] = clampI16(int(g[i]) - int(p.lap[level][i]));
        g = std::move(next);
    }
    p.base = std::move(g);
}

class FocusStacker {
public:
    bool begin(int w, int h, int refIndex, int frameCount) {
        if (w < 32 || h < 32 || (w & 1) || (h & 1) || frameCount < 2 || frameCount > 16) return false;
        w_ = w; h_ = h; refIndex_ = refIndex; frameCount_ = frameCount;
        cw_ = w / 2; ch_ = h / 2;
        fused_.clear(); current_.clear();
        fusedChroma_[0].assign(static_cast<size_t>(cw_) * ch_, 0);
        fusedChroma_[1].assign(static_cast<size_t>(cw_) * ch_, 0);
        transforms_.clear();
        seen_.assign(frameCount, false);
        added_ = 0;
        haveRef_ = false;
        return true;
    }

    // Buffer sizes the JNI layer checks before touching caller memory. finish() also reads
    // the full frame from its output buffer, so the output needs the whole frame, not the crop.
    size_t rgbaBytes() const { return static_cast<size_t>(w_) * h_ * 4; }

    // rgba: w*h*4. Returns 0 ok, -1 bad args/order, -2 registration failed
    // (caller keeps the bracket only), -3 duplicate index.
    int addFrame(const uint8_t* rgba, int index) {
        if (!rgba || index < 0 || index >= frameCount_ || seen_[index]) return -3;
        if (added_ == 0 && index != refIndex_) return -1;
        std::vector<uint8_t> luma(static_cast<size_t>(w_) * h_);
        extractLuma(rgba, luma.data());
        StackTransform t;
        if (index == refIndex_) {
            haveRef_ = true;
            buildPyramidFromLuma(luma.data(), w_, h_, fused_);
            extractChroma(rgba, fusedChroma_[0].data(), fusedChroma_[1].data());
            t.ok = true;
        } else {
            // Quarter-res registration planes.
            const int qw = (w_ + 3) / 4, qh = (h_ + 3) / 4;
            std::vector<uint8_t> curQ(static_cast<size_t>(qw) * qh);
            // downsamplePlaneU8 halves once; apply twice for quarter res.
            std::vector<uint8_t> tmp(static_cast<size_t>((w_ + 1) / 2) * ((h_ + 1) / 2));
            downsamplePlaneU8(luma.data(), w_, h_, tmp.data());
            downsamplePlaneU8(tmp.data(), (w_ + 1) / 2, (h_ + 1) / 2, curQ.data());
            t = estimateRegistration(refQuarter_.data(), curQ.data(), qw, qh);
            if (!t.ok) return -2;
            // Sub-pixel estimates at full-res scale only add resampling
            // blur; snap a near-identity fit to exact identity.
            if (std::abs(t.tx * float(w_ - 1)) < 1.f && std::abs(t.ty * float(h_ - 1)) < 1.f &&
                std::abs(t.scale - 1.f) < 5e-4f) {
                t.scale = 1.f; t.tx = 0.f; t.ty = 0.f;
            }
            aligned_.resize(static_cast<size_t>(w_) * h_ * 4);
            warpRgbaFixed(rgba, w_, h_, t, aligned_.data());
            extractLuma(aligned_.data(), luma.data());
            std::vector<int16_t> cb(static_cast<size_t>(cw_) * ch_), cr(static_cast<size_t>(cw_) * ch_);
            extractChroma(aligned_.data(), cb.data(), cr.data());
            // Release the 48 MB aligned frame before the pyramid build
            // allocates its transient planes (peak discipline, §5C).
            std::vector<uint8_t>().swap(aligned_);
            buildPyramidFromLuma(luma.data(), w_, h_, current_);
            fuseCurrent();
            fuseChroma(cb.data(), cr.data());
            current_.clear();
        }
        if (index == refIndex_) {
            const int qw = (w_ + 3) / 4, qh = (h_ + 3) / 4;
            refQuarter_.assign(static_cast<size_t>(qw) * qh, 0);
            std::vector<uint8_t> tmp(static_cast<size_t>((w_ + 1) / 2) * ((h_ + 1) / 2));
            downsamplePlaneU8(luma.data(), w_, h_, tmp.data());
            downsamplePlaneU8(tmp.data(), (w_ + 1) / 2, (h_ + 1) / 2, refQuarter_.data());
        }
        seen_[index] = true;
        transforms_.push_back(t);
        ++added_;
        return 0;
    }

    int added() const { return added_; }

    // Collapses the fused pyramid, applies the crop covered by every
    // accepted transform, writes cropped RGBA. Returns false when fewer
    // than 2 frames were fused. clampedOut counts clamped samples.
    bool finish(uint8_t* outRgba, int& outW, int& outH, int& clampedOut) {
        if (!outRgba || added_ < 2 || !haveRef_) return false;
        clampedOut = 0;
        // Collapse: G5 base -> upsample+add down to level 0.
        // Free per-frame buffers before the collapse allocates its planes.
        std::vector<uint8_t>().swap(aligned_);
        std::vector<uint8_t>().swap(refQuarter_);
        std::vector<int16_t> g = fused_.base;
        int gw = fused_.dims[5][0], gh = fused_.dims[5][1];
        for (int level = 4; level >= 0; --level) {
            const int dw = fused_.dims[level][0], dh = fused_.dims[level][1];
            std::vector<int16_t> up(static_cast<size_t>(dw) * dh, 0);
            upsampleI16(g.data(), gw, gh, up.data(), dw, dh);
            for (size_t i = 0; i < up.size(); ++i)
                up[i] = clampI16(int(fused_.lap[level][i]) + int(up[i]));
            g = std::move(up);
            gw = dw; gh = dh;
        }
        // Full-res luma + on-the-fly bilinear chroma, written directly into
        // the caller's full-size buffer (cropped in place below).
        auto sampleI16 = [&](const int16_t* src, int sw, int sh, float fx, float fy) {
            fx = std::clamp(fx, 0.f, float(sw - 1));
            fy = std::clamp(fy, 0.f, float(sh - 1));
            const int x0 = int(fx), y0 = int(fy);
            const int x1 = std::min(x0 + 1, sw - 1), y1 = std::min(y0 + 1, sh - 1);
            const float ax = fx - x0, ay = fy - y0;
            const float top = src[static_cast<size_t>(y0) * sw + x0] * (1 - ax) +
                              src[static_cast<size_t>(y0) * sw + x1] * ax;
            const float bot = src[static_cast<size_t>(y1) * sw + x0] * (1 - ax) +
                              src[static_cast<size_t>(y1) * sw + x1] * ax;
            return top * (1 - ay) + bot * ay;
        };
        for (int y = 0; y < h_; ++y) {
            const float cyy = (y + 0.5f) * float(ch_) / float(h_) - 0.5f;
            for (int x = 0; x < w_; ++x) {
                const size_t i = static_cast<size_t>(y) * w_ + x;
                const float cxx = (x + 0.5f) * float(cw_) / float(w_) - 0.5f;
                const int yyv = g[i];
                const int cb = int(sampleI16(fusedChroma_[0].data(), cw_, ch_, cxx, cyy) + 0.5f) - 128;
                const int cr = int(sampleI16(fusedChroma_[1].data(), cw_, ch_, cxx, cyy) + 0.5f) - 128;
                const int r = yyv + ((cr * 91881) >> 16);
                const int gg = yyv - ((cb * 22553 + cr * 46802) >> 16);
                const int bv = yyv + ((cb * 116130) >> 16);
                auto cl = [&](int v) {
                    if (v < 0) { ++clampedOut; return 0; }
                    if (v > 255) { ++clampedOut; return 255; }
                    return v;
                };
                const int ycl = std::clamp(yyv, 0, 255);
                if (yyv != ycl) ++clampedOut;
                uint8_t* px = outRgba + i * 4;
                px[0] = static_cast<uint8_t>(cl(r));
                px[1] = static_cast<uint8_t>(cl(gg));
                px[2] = static_cast<uint8_t>(cl(bv));
                px[3] = 255;
            }
        }
        // Crop to the intersection covered by all transforms.
        int left = 0, top = 0, right = w_ - 1, bottom = h_ - 1;
        for (const auto& t : transforms_) {
            if (!t.ok) continue;
            const float cx = (w_ - 1) * 0.5f, cy = (h_ - 1) * 0.5f;
            const float corners[4][2] = {{0.f, 0.f}, {float(w_ - 1), 0.f},
                                         {0.f, float(h_ - 1)}, {float(w_ - 1), float(h_ - 1)}};
            float minX = 1e9f, maxX = -1e9f, minY = 1e9f, maxY = -1e9f;
            for (auto& c : corners) {
                const float px = cx + (c[0] - cx - t.tx * float(w_ - 1)) / t.scale;
                const float py = cy + (c[1] - cy - t.ty * float(h_ - 1)) / t.scale;
                minX = std::min(minX, px); maxX = std::max(maxX, px);
                minY = std::min(minY, py); maxY = std::max(maxY, py);
            }
            left = std::max(left, int(std::ceil(minX)) + 1);
            top = std::max(top, int(std::ceil(minY)) + 1);
            right = std::min(right, int(std::floor(maxX)) - 1);
            bottom = std::min(bottom, int(std::floor(maxY)) - 1);
        }
        left = std::clamp(left, 0, w_ - 1); top = std::clamp(top, 0, h_ - 1);
        right = std::clamp(right, left, w_ - 1); bottom = std::clamp(bottom, top, h_ - 1);
        outW = right - left + 1;
        outH = bottom - top + 1;
        for (int y = top; y <= bottom; ++y) {
            std::memmove(outRgba + static_cast<size_t>(y - top) * outW * 4,
                         outRgba + (static_cast<size_t>(y) * w_ + left) * 4,
                         static_cast<size_t>(outW) * 4);
        }
        return true;
    }

    void cancel() {
        fused_.clear(); current_.clear();
        refQuarter_.clear(); aligned_.clear();
        transforms_.clear(); added_ = 0; haveRef_ = false;
    }

private:
    void extractLuma(const uint8_t* rgba, uint8_t* luma) const {
        const size_t n = static_cast<size_t>(w_) * h_;
        for (size_t i = 0; i < n; ++i) {
            const int r = rgba[i * 4], g = rgba[i * 4 + 1], b = rgba[i * 4 + 2];
            luma[i] = static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
        }
    }

    void extractChroma(const uint8_t* rgba, int16_t* cb, int16_t* cr) const {
        for (int y = 0; y < ch_; ++y) {
            for (int x = 0; x < cw_; ++x) {
                int sr = 0, sg = 0, sb = 0;
                for (int dy = 0; dy < 2; ++dy) for (int dx = 0; dx < 2; ++dx) {
                    const uint8_t* p = rgba + (static_cast<size_t>(y * 2 + dy) * w_ + x * 2 + dx) * 4;
                    sr += p[0]; sg += p[1]; sb += p[2];
                }
                const int r = sr >> 2, g = sg >> 2, b = sb >> 2;
                const size_t i = static_cast<size_t>(y) * cw_ + x;
                // BT.601 full-range JFIF chroma around the pixel luma.
                const int yv = (77 * r + 150 * g + 29 * b) >> 8;
                cb[i] = clampI16(128 + ((b - yv) * 128) / 255);
                cr[i] = clampI16(128 + ((r - yv) * 128) / 255);
            }
        }
    }

    void fuseCurrent() {
        decision1_.assign(static_cast<size_t>(current_.dims[1][0]) * current_.dims[1][1], 0);
        for (int level = 0; level < 6; ++level) {
            const bool isBase = level == 5;
            const int lw = isBase ? fused_.dims[5][0] : fused_.dims[level][0];
            const int lh = isBase ? fused_.dims[5][1] : fused_.dims[level][1];
            int16_t* fusedData = isBase ? fused_.base.data() : fused_.lap[level].data();
            const int16_t* curData = isBase ? current_.base.data() : current_.lap[level].data();
            const int eps = 16 * (level + 1);
            // 3-row snapshot ring of original fused rows.
            std::vector<int16_t> ring[3];
            for (auto& buf : ring) buf.assign(lw, 0);
            auto loadRow = [&](std::vector<int16_t>& dst, int y) {
                const int yy = std::clamp(y, 0, lh - 1);
                std::memcpy(dst.data(), fusedData + static_cast<size_t>(yy) * lw,
                            static_cast<size_t>(lw) * sizeof(int16_t));
            };
            int idxPrev = 0, idxCurr = 1, idxNext = 2;
            loadRow(ring[idxPrev], 0);
            loadRow(ring[idxCurr], 0);
            loadRow(ring[idxNext], 1);
            std::vector<int16_t>& fusedRow = ring[0]; // placeholder ref (unused name shadowing avoided below)
            (void)fusedRow;
            for (int y = 0; y < lh; ++y) {
                int16_t* outRow = fusedData + static_cast<size_t>(y) * lw;
                const int16_t* rP = ring[idxPrev].data();
                const int16_t* rC = ring[idxCurr].data();
                const int16_t* rN = ring[idxNext].data();
                const int yu = std::max(y - 1, 0), yd = std::min(y + 1, lh - 1);
                const int16_t* cU = curData + static_cast<size_t>(yu) * lw;
                const int16_t* cC = curData + static_cast<size_t>(y) * lw;
                const int16_t* cD = curData + static_cast<size_t>(yd) * lw;
                for (int x = 0; x < lw; ++x) {
                    const int xl = std::max(x - 1, 0), xr = std::min(x + 1, lw - 1);
                    if (isBase) {
                        outRow[x] = clampI16((int(rC[x]) + int(cC[x]) + 1) >> 1);
                        continue;
                    }
                    const int eF = std::abs(rP[xl]) + std::abs(rP[x]) + std::abs(rP[xr]) +
                                   std::abs(rC[xl]) + std::abs(rC[x]) + std::abs(rC[xr]) +
                                   std::abs(rN[xl]) + std::abs(rN[x]) + std::abs(rN[xr]);
                    const int eC = std::abs(cU[xl]) + std::abs(cU[x]) + std::abs(cU[xr]) +
                                   std::abs(cC[xl]) + std::abs(cC[x]) + std::abs(cC[xr]) +
                                   std::abs(cD[xl]) + std::abs(cD[x]) + std::abs(cD[xr]);
                    const bool curWins = eC > eF && (eF >= eps || eC >= eps);
                    if (curWins) {
                        outRow[x] = cC[x];
                        if (level == 1) decision1_[static_cast<size_t>(y) * lw + x] = 1;
                    }
                }
                // Rotate the snapshot ring; refill the freed buffer with y+2.
                const int freed = idxPrev;
                idxPrev = idxCurr; idxCurr = idxNext; idxNext = freed;
                loadRow(ring[idxNext], y + 2);
            }
        }
    }

    void fuseChroma(const int16_t* cb, const int16_t* cr) {
        auto smooth = [&](const int16_t* src, int x, int y) {
            int s = 0, c = 0;
            for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
                const int xx = std::clamp(x + dx, 0, cw_ - 1);
                const int yy = std::clamp(y + dy, 0, ch_ - 1);
                s += src[static_cast<size_t>(yy) * cw_ + xx];
                ++c;
            }
            return (s + c / 2) / c;
        };
        for (int y = 0; y < ch_; ++y) {
            for (int x = 0; x < cw_; ++x) {
                const size_t i = static_cast<size_t>(y) * cw_ + x;
                if (decision1_[i]) {
                    fusedChroma_[0][i] = clampI16(smooth(cb, x, y));
                    fusedChroma_[1][i] = clampI16(smooth(cr, x, y));
                }
            }
        }
    }

    int w_ = 0, h_ = 0, cw_ = 0, ch_ = 0;
    int refIndex_ = 0, frameCount_ = 0, added_ = 0;
    bool haveRef_ = false;
    Pyramid fused_, current_;
    std::vector<uint8_t> refQuarter_, aligned_;
    std::vector<int16_t> fusedChroma_[2];
    std::vector<uint8_t> decision1_;
    std::vector<StackTransform> transforms_;
    std::vector<bool> seen_;
};

} // namespace m55
