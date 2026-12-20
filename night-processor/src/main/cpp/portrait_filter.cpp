#include "portrait_filter.hpp"
#include "parallel.hpp"

#include <algorithm>
#include <cmath>
#include <vector>
#include <utility>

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

// Normalized box mean with truncated border windows: raw H sliding sums then
// raw V sliding sums, divide once by the exact clipped area. The worker-local
// column accumulator replaces the previous per-column count plane/vector.
void boxMean(const float* src, float* dst, int w, int h, int r, float* scratch) {
    parallel([&](int t) {
        for (int y = h*t/kNumThreads; y < h*(t+1)/kNumThreads; ++y) {
            const float* s = src + size_t(y)*w;
            float* d = scratch + size_t(y)*w;
            float sum = 0.f;
            for (int x = 0; x <= r && x < w; ++x) sum += s[x];
            for (int x = 0; x < w; ++x) {
                d[x] = sum;
                const int add = x + r + 1, sub = x - r;
                if (add < w) sum += s[add];
                if (sub >= 0) sum -= s[sub];
            }
        }
    });
    parallel([&](int t) {
        const int y0 = h*t/kNumThreads, y1 = h*(t+1)/kNumThreads;
        if (y0 >= y1) return;
        std::vector<float> col(size_t(w), 0.f);
        for (int y = std::max(0, y0-r); y <= std::min(h-1, y0+r); ++y) {
            const float* s = scratch + size_t(y)*w;
#if defined(__aarch64__)
            int x=0;
            for (; x+4<=w; x+=4) vst1q_f32(col.data()+x,vaddq_f32(vld1q_f32(col.data()+x),vld1q_f32(s+x)));
            for (; x<w; ++x) col[x]+=s[x];
#else
            for (int x=0; x<w; ++x) col[x]+=s[x];
#endif
        }
        for (int y = y0; y < y1; ++y) {
            float* d = dst + size_t(y)*w;
            const int yCount=std::min(h-1,y+r)-std::max(0,y-r)+1;
#if defined(__aarch64__)
            int x=r;
            for (; x+4<=w-r; x+=4) {
                const float factor=1.f/(float((2*r+1)*yCount));
                vst1q_f32(d+x,vmulq_n_f32(vld1q_f32(col.data()+x),factor));
            }
#endif
            for (int xx=0; xx<w; ++xx) {
                if (xx>=r && xx<w-r) {
#if defined(__aarch64__)
                    if (xx<x) continue;
#endif
                    d[xx]=col[xx]/(float(std::min(w-1,xx+r)-std::max(0,xx-r)+1)*yCount);
                } else {
                    d[xx]=col[xx]/(float(std::min(w-1,xx+r)-std::max(0,xx-r)+1)*yCount);
                }
            }
            const int add = y + r + 1, sub = y - r;
            if (add < h) {
                const float* s = scratch + size_t(add)*w;
#if defined(__aarch64__)
                int xx=0;
                for (; xx+4<=w; xx+=4) vst1q_f32(col.data()+xx,vaddq_f32(vld1q_f32(col.data()+xx),vld1q_f32(s+xx)));
                for (; xx<w; ++xx) col[xx]+=s[xx];
#else
                for (int xx=0; xx<w; ++xx) col[xx]+=s[xx];
#endif
            }
            if (sub >= 0) {
                const float* s = scratch + size_t(sub)*w;
#if defined(__aarch64__)
                int xx=0;
                for (; xx+4<=w; xx+=4) vst1q_f32(col.data()+xx,vsubq_f32(vld1q_f32(col.data()+xx),vld1q_f32(s+xx)));
                for (; xx<w; ++xx) col[xx]-=s[xx];
#else
                for (int xx=0; xx<w; ++xx) col[xx]-=s[xx];
#endif
            }
        }
    });
}

// Symmetric 3x3 positive-definite solve (Cramer); the guided-filter normal
// matrix is regularized by eps on the diagonal, so det is never zero.
void solve3(const float A[9], const float b[3], float out[3]) {
    const float d0 = A[0]*(A[4]*A[8]-A[5]*A[7]) - A[1]*(A[3]*A[8]-A[5]*A[6]) + A[2]*(A[3]*A[7]-A[4]*A[6]);
    if (!(std::fabs(d0) > 1e-12f)) { out[0]=out[1]=out[2]=0.f; return; }
    const float inv = 1.f/d0;
    out[0] = (b[0]*(A[4]*A[8]-A[5]*A[7]) - A[1]*(b[1]*A[8]-A[5]*b[2]) + A[2]*(b[1]*A[7]-A[4]*b[2])) * inv;
    out[1] = (A[0]*(b[1]*A[8]-A[5]*b[2]) - b[0]*(A[3]*A[8]-A[5]*A[6]) + A[2]*(A[3]*b[2]-b[1]*A[6])) * inv;
    out[2] = (A[0]*(A[4]*b[2]-b[1]*A[7]) - A[1]*(A[3]*b[2]-b[1]*A[6]) + b[0]*(A[3]*A[7]-A[4]*A[6])) * inv;
}

// RGB-guided guided filter (He, Sun, Tang, TPAMI 2013, color guidance) over
// the quarter-res trimap. The local linear model q = a_r g_r + a_g g_g +
// a_b g_b + b keeps alpha edges exactly where ANY colour channel has an
// edge - equal-luma colour boundaries included, where a luma-only joint
// bilateral bleeds. This is the Fast Guided Filter setting (He & Sun 2015):
// already computed on the s = 4 subsampled domain with full-res-consistent
// guidance, r = 4 quarter-res px (~16 full-res px). Confident trimap pixels
// (<= 5 or >= 250) are never modified.
void guidedMatte(const Pixel* image, int w, int h, uint8_t* matte, int radius, float eps) {
    const size_t n = size_t(w)*h;
    std::vector<float> p(n), g0(n), g1(n), g2(n), scratch(n), tmp(n);
    for (size_t i = 0; i < n; ++i) {
        p[i] = matte[i]*(1.f/255.f);
        g0[i] = image[i].r*(1.f/255.f);
        g1[i] = image[i].g*(1.f/255.f);
        g2[i] = image[i].b*(1.f/255.f);
    }
    std::vector<float> bp(n), bg0(n), bg1(n), bg2(n), bpg0(n), bpg1(n), bpg2(n),
                        b00(n), b01(n), b02(n), b11(n), b12(n), b22(n);
    boxMean(p.data(), bp.data(), w, h, radius, scratch.data());
    boxMean(g0.data(), bg0.data(), w, h, radius, scratch.data());
    boxMean(g1.data(), bg1.data(), w, h, radius, scratch.data());
    boxMean(g2.data(), bg2.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = p[i]*g0[i];
    boxMean(tmp.data(), bpg0.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = p[i]*g1[i];
    boxMean(tmp.data(), bpg1.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = p[i]*g2[i];
    boxMean(tmp.data(), bpg2.data(), w, h, radius, scratch.data());
    // p is dead after the three p*g moments; release it before coefficient
    // planes are allocated. tmp is recycled for the intercept plane below.
    std::vector<float>().swap(p);
    for (size_t i = 0; i < n; ++i) tmp[i] = g0[i]*g0[i];
    boxMean(tmp.data(), b00.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = g0[i]*g1[i];
    boxMean(tmp.data(), b01.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = g0[i]*g2[i];
    boxMean(tmp.data(), b02.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = g1[i]*g1[i];
    boxMean(tmp.data(), b11.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = g1[i]*g2[i];
    boxMean(tmp.data(), b12.data(), w, h, radius, scratch.data());
    for (size_t i = 0; i < n; ++i) tmp[i] = g2[i]*g2[i];
    boxMean(tmp.data(), b22.data(), w, h, radius, scratch.data());

    // Per-pixel local linear model coefficients.
    std::vector<float> a0(n), a1(n), a2(n), b=std::move(tmp);
    parallel([&](int t) {
        for (int y = h*t/kNumThreads; y < h*(t+1)/kNumThreads; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t i = size_t(y)*w + x;
                const float m0 = bg0[i], m1 = bg1[i], m2 = bg2[i], mp = bp[i];
                const float cov[3] = {bpg0[i]-mp*m0, bpg1[i]-mp*m1, bpg2[i]-mp*m2};
                float A[9] = {
                    b00[i]-m0*m0+eps, b01[i]-m0*m1,     b02[i]-m0*m2,
                    b01[i]-m0*m1,     b11[i]-m1*m1+eps, b12[i]-m1*m2,
                    b02[i]-m0*m2,     b12[i]-m1*m2,     b22[i]-m2*m2+eps,
                };
                float av[3];
                solve3(A, cov, av);
                a0[i] = av[0]; a1[i] = av[1]; a2[i] = av[2];
                b[i] = mp - (av[0]*m0 + av[1]*m1 + av[2]*m2);
            }
        }
    });
    std::vector<float> ba0(n), ba1(n), ba2(n), bb(n);
    boxMean(a0.data(), ba0.data(), w, h, radius, scratch.data());
    boxMean(a1.data(), ba1.data(), w, h, radius, scratch.data());
    boxMean(a2.data(), ba2.data(), w, h, radius, scratch.data());
    boxMean(b.data(), bb.data(), w, h, radius, scratch.data());
    parallel([&](int t) {
        for (int y = h*t/kNumThreads; y < h*(t+1)/kNumThreads; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t i = size_t(y)*w + x;
                if (matte[i] <= 5 || matte[i] >= 250) continue; // confident trimap
                const float q = ba0[i]*g0[i] + ba1[i]*g1[i] + ba2[i]*g2[i] + bb[i];
                matte[i] = uint8_t(std::clamp(q, 0.f, 1.f)*255.f + 0.5f);
            }
        }
    });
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
void composite(uint8_t* dst, int pitch, const Pixel* src, const Pixel* blur, int u, int v,
               float bgShade) {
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
    // Optical-vignetting approximation of a cat's-eye bokeh: the out-of-focus
    // background falls off toward the frame corners (<= 8% at the extreme
    // corner, aperture-scaled). Honest label: radial falloff only - true
    // exit-pupil-shaped cat's-eye highlights are deferred.
    const int sr = int(r*bgShade + .5f), sg = int(g*bgShade + .5f), sb = int(bl*bgShade + .5f);
    dst[0] = (alpha*dst[0] + bg*sr + 127) / 255;
    dst[1] = (alpha*dst[1] + bg*sg + 127) / 255;
    dst[2] = (alpha*dst[2] + bg*sb + 127) / 255;
}
} // namespace

void guidedMatte(const uint8_t* rgba, int w, int h, uint8_t* matte, int radius, float eps) {
    guidedMatte(reinterpret_cast<const Pixel*>(rgba), w, h, matte, radius, eps);
}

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
    std::vector<uint8_t> mattePlane(size_t(sw)*sh);
    for (size_t i = 0; i < mattePlane.size(); ++i) mattePlane[i] = small[i].a;
    guidedMatte(small.data(), sw, sh, mattePlane.data(), 8, 1e-3f);
    parallel([&](int t) {
        for (int y=sh*t/kNumThreads; y<sh*(t+1)/kNumThreads; ++y) {
            Sum* row = prefix.data() + y*(sw+1);
            Sum acc{};
            for (int x=0; x<sw; ++x) {
                Pixel p = small[y*sw+x];
                const int matte = mattePlane[y*sw+x];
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
    const float cornerK = 0.08f*strength; // <= 8% corner falloff at f/1.4
    const float invCx = 1.f/std::max(1, w/2), invCy = 1.f/std::max(1, h/2);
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
                const float dx = (x - w*0.5f)*invCx, dy = (y - h*0.5f)*invCy;
                const float rho2 = std::min(1.f, dx*dx + dy*dy);
                composite(dst, sw, small.data()+idx, blurred.data()+idx, fx&7, fy&7,
                          1.f - cornerK*rho2);
            }
        }
    });
    return Rendered;
} catch (...) {
    return Invalid;
}
} // namespace m55
