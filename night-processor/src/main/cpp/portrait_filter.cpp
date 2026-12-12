#include "portrait_filter.hpp"
#include "parallel.hpp"

#include <algorithm>
#include <cmath>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace m55 {
namespace {
constexpr int kScale = 4;
constexpr int kRadius = 13;
struct Pixel { uint8_t r, g, b, a; };
struct alignas(16) Sum { uint32_t v[4]; };

int luma(int r, int g, int b) { return (77 * r + 150 * g + 29 * b) >> 8; }
int luma(Pixel p) { return luma(p.r, p.g, p.b); }

// Use pixel centres; mask and full bitmap can have different dimensions.
uint8_t confidence(const float* mask, int w, int h, float x, float y) {
    x = std::clamp(x, 0.f, float(w - 1));
    y = std::clamp(y, 0.f, float(h - 1));
    const int x0 = int(x), y0 = int(y);
    const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    const float u = x - x0, v = y - y0;
    const float a = mask[y0*w+x0]*(1-u) + mask[y0*w+x1]*u;
    const float b = mask[y1*w+x0]*(1-u) + mask[y1*w+x1]*u;
    return uint8_t(std::clamp(a*(1-v) + b*v, 0.f, 1.f)*255.f + 0.5f);
}

// A joint bilateral feather, confined to the uncertain trimap. Do not average
// across strong luma discontinuities such as a dark hair / bright sky boundary.
int feather(const Pixel* image, int w, int h, int x, int y) {
    const Pixel p = image[y*w+x];
    if (p.a <= 5 || p.a >= 250) return p.a;
    const int guide = luma(p);
    int value = 0, weight = 0;
    for (int j = std::max(0, y-2); j <= std::min(y+2, h-1); ++j) {
        for (int i = std::max(0, x-2); i <= std::min(x+2, w-1); ++i) {
            const Pixel corner = image[j*w+i];
            const int k = (3-std::abs(j-y)) * (3-std::abs(i-x)) *
                          std::max(0, 64-std::max({std::abs(guide-luma(corner)),
                              std::abs(int(p.r)-corner.r), std::abs(int(p.g)-corner.g), std::abs(int(p.b)-corner.b)}));
            value += k * corner.a;
            weight += k;
        }
    }
    return value / weight; // centre always has nonzero weight
}

// A disc is a stack of horizontal chords. One four-channel prefix subtraction
// per chord rather than sampling every tap of a variable-radius kernel.
Pixel disc(const Sum* prefix, int w, int h, int x, int y, const int* chords,
           int radius, Pixel centre) {
    Sum total{};
#if defined(__aarch64__)
    uint32x4_t acc = vdupq_n_u32(0);
#endif
    for (int j = std::max(-y, -radius); j <= std::min(h-1-y, radius); ++j) {
        const Sum* row = prefix + (y+j)*(w+1);
        const int dx = chords[std::abs(j)];
        const Sum& left = row[std::max(0, x-dx)];
        const Sum& right = row[std::min(w, x+dx+1)];
#if defined(__aarch64__)
        acc = vaddq_u32(acc, vsubq_u32(vld1q_u32(right.v), vld1q_u32(left.v)));
#else
        for (int c=0; c<4; ++c) total.v[c] += right.v[c] - left.v[c];
#endif
    }
#if defined(__aarch64__)
    vst1q_u32(total.v, acc);
#endif
    if (total.v[3] == 0) return centre;
    const float inv = 1.f / total.v[3];
    return {uint8_t(total.v[0]*inv + .5f), uint8_t(total.v[1]*inv + .5f),
            uint8_t(total.v[2]*inv + .5f), centre.a};
}

// Fixed-point bilinear weights (denominator 8 in each dimension). For mixed
// neighbourhoods reweight the matte against full-resolution luma before mixing.
void composite(uint8_t* dst, int pitch, const Pixel* src, const Pixel* blur, int u, int v) {
    const Pixel a = blur[0], b = blur[1], c = blur[pitch], d = blur[pitch+1];
    if ((a.a & b.a & c.a & d.a) == 255) return;
    const int wa = (8-u)*(8-v), wb = u*(8-v), wc = (8-u)*v, wd = u*v;
    const int r = (wa*a.r + wb*b.r + wc*c.r + wd*d.r + 32) >> 6;
    const int g = (wa*a.g + wb*b.g + wc*c.g + wd*d.g + 32) >> 6;
    const int bl = (wa*a.b + wb*b.b + wc*c.b + wd*d.b + 32) >> 6;
    int alpha = 0;
    if (a.a | b.a | c.a | d.a) {
        const int guide = luma(dst[0], dst[1], dst[2]);
        auto edge = [guide, dst](Pixel p) {
            const int distance = std::max({std::abs(luma(p)-guide), std::abs(int(p.r)-dst[0]),
                std::abs(int(p.g)-dst[1]), std::abs(int(p.b)-dst[2])});
            return std::max(2, 64-distance);
        };
        const int ka=wa*edge(src[0]), kb=wb*edge(src[1]);
        const int kc=wc*edge(src[pitch]), kd=wd*edge(src[pitch+1]);
        alpha = (ka*a.a + kb*b.a + kc*c.a + kd*d.a) / (ka+kb+kc+kd);
    }
    const int bg = 255 - alpha;
    dst[0] = (alpha*dst[0] + bg*r + 127) / 255;
    dst[1] = (alpha*dst[1] + bg*g + 127) / 255;
    dst[2] = (alpha*dst[2] + bg*bl + 127) / 255;
}
} // namespace

PortraitResult portrait(uint8_t* rgba, int w, int h, int stride, const float* mask,
                        int maskW, int maskH, float aperture) noexcept try {
    if (!rgba || !mask || w < 16 || h < 16 || w > 4080 || h > 4080 || w*h > 4080*3060 ||
        stride < w*4 || stride > 65536 || maskW < 2 || maskH < 2 || maskW > 1024 || maskH > 1024 ||
        !std::isfinite(aperture) || aperture < 1.4f || aperture > 8.f) return Invalid;
    int foreground = 0, background = 0;
    for (int i=0; i<maskW*maskH; ++i) {
        const float f = mask[i];
        if (!std::isfinite(f) || f < 0.f || f > 1.f) return Invalid;
        foreground += f > .60f;
        background += f < .40f;
    }
    if (std::min(foreground, background) <= maskW*maskH/500) return NoSubject;

    const int sw = (w+kScale-1)/kScale, sh = (h+kScale-1)/kScale;
    std::vector<Pixel> small(sw*sh), blurred(sw*sh);
    std::vector<Sum> prefix((sw+1)*sh);
    parallel([&](int t) {
        for (int y=sh*t/kNumThreads; y<sh*(t+1)/kNumThreads; ++y) {
            for (int x=0; x<sw; ++x) {
                const int x0 = x*kScale, y0 = y*kScale;
                const int x1 = std::min(w, x0+kScale), y1 = std::min(h, y0+kScale);
                int r=0, g=0, b=0;
                for (int j=y0; j<y1; ++j) {
                    const uint8_t* p = rgba + stride*j + 4*x0;
                    for (int i=x0; i<x1; ++i, p+=4) { r+=p[0]; g+=p[1]; b+=p[2]; }
                }
                const int n = (x1-x0)*(y1-y0);
                const uint8_t alpha = confidence(mask, maskW, maskH,
                    (x0+x1)*.5f*maskW/w - .5f, (y0+y1)*.5f*maskH/h - .5f);
                small[y*sw+x] = {uint8_t(r/n), uint8_t(g/n), uint8_t(b/n), alpha};
            }
        }
    });
    parallel([&](int t) {
        for (int y=sh*t/kNumThreads; y<sh*(t+1)/kNumThreads; ++y) {
            Sum* row = prefix.data() + y*(sw+1);
            Sum acc{};
            for (int x=0; x<sw; ++x) {
                Pixel p = small[y*sw+x];
                const int matte = feather(small.data(), sw, sh, x, y);
                p.a = uint8_t(matte); // retain soft hair confidence, do not crush the trimap
                blurred[y*sw+x] = p;
                // Normalized background convolution avoids colour bleeding from the person.
                // Approximate highlight-preserving radiance weighting. Bounded at 4x
                // to avoid overflow and to keep tiny lamps from dominating faces.
                const int highlight = std::max(0, luma(p)-192);
                const int k = std::max(0, 160-matte)*(1+highlight*3/63);
                acc.v[0] += k*p.r; acc.v[1] += k*p.g; acc.v[2] += k*p.b; acc.v[3] += k;
                row[x+1] = acc;
            }
        }
    });
    int chords[kRadius+1][kRadius+1]{};
    for (int r=1; r<=kRadius; ++r) {
        for (int dy=0; dy<=r; ++dy) chords[r][dy] = int(std::sqrt(r*r - dy*dy));
    }
    const float strength = (1.f/aperture - 1.f/8.f) / (1.f/1.4f - 1.f/8.f);
    const float base = 1.5f + (kRadius-1.5f)*strength;
    parallel([&](int t) {
        for (int y=sh*t/kNumThreads; y<sh*(t+1)/kNumThreads; ++y) {
            for (int x=0; x<sw; ++x) {
                Pixel& p = blurred[y*sw+x];
                if (p.a == 255) continue;
                const int radius = std::clamp(int(base*(1.f-p.a/340.f)+.5f), 1, kRadius);
                p = disc(prefix.data(), sw, sh, x, y, chords[radius], radius, p);
            }
        }
    });
    parallel([&](int t) {
        for (int y=h*t/kNumThreads; y<h*(t+1)/kNumThreads; ++y) {
            const int fy = std::clamp(2*y-3, 0, (sh-1)*8-1);
            uint8_t* dst = rgba + y*stride;
            for (int x=0; x<w; ++x, dst+=4) {
                const int fx = std::clamp(2*x-3, 0, (sw-1)*8-1);
                const int idx = (fy>>3)*sw + (fx>>3);
                composite(dst, sw, small.data()+idx, blurred.data()+idx, fx&7, fy&7);
            }
        }
    });
    return Rendered;
} catch (...) {
    return Invalid;
}
} // namespace m55
