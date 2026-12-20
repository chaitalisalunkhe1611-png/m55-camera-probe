#pragma once
#include "parallel.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>
#include <utility>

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

// Edge-directed green at R/B sites, then color-difference reconstruction at
// the quad centre. Output stays half-size; no 150 MB full-size float RGB image.
inline void demosaicQuad(const uint16_t* raw, int w, int h, int x, int y,
                         int black, float inv, float& r, float& g, float& b) {
    auto sample = [&](int xx, int yy) {
        // Mirror at the border, retaining Bayer parity.
        if (xx<0) xx=-xx;
        if (yy<0) yy=-yy;
        if (xx>=w) xx=2*w-2-xx;
        if (yy>=h) yy=2*h-2-yy;
        return float(raw[yy*w+xx]);
    };
    auto green = [&](int xx, int yy) {
        const float l=sample(xx-1,yy), rr=sample(xx+1,yy);
        const float u=sample(xx,yy-1), d=sample(xx,yy+1);
        const float c=sample(xx,yy);
        const float dh=std::abs(l-rr)+std::abs(2*c-sample(xx-2,yy)-sample(xx+2,yy));
        const float dv=std::abs(u-d)+std::abs(2*c-sample(xx,yy-2)-sample(xx,yy+2));
        return (dh+dv<1.f) ? (l+rr+u+d)*.25f : ((l+rr)*(dv+1.f)+(u+d)*(dh+1.f))/(2.f*(dh+dv+2.f));
    };
    const float centreG=(sample(x,y)+sample(x+1,y+1))*.5f;
    r=std::max(0.f, sample(x,y+1)-green(x,y+1)+centreG-black)*inv;
    b=std::max(0.f, sample(x+1,y)-green(x+1,y)+centreG-black)*inv;
    g=std::max(0.f, centreG-black)*inv;
}

inline void demosaicMhc5x5(const uint16_t* raw, int w, int h, int x, int y,
                           int black, float inv, float& r, float& g, float& b);

// Hamilton-Adams green estimate at a red/blue CFA site. Direction costs use
// first- and second-derivative terms; ties average the two reconstructions.
inline float hamiltonAdamsGreen(const uint16_t* raw, int w, int h, int x, int y, int black) {
    auto sample = [&](int xx, int yy) {
        xx = xx < 0 ? -xx : (xx >= w ? 2*w-2-xx : xx);
        yy = yy < 0 ? -yy : (yy >= h ? 2*h-2-yy : yy);
        return float(raw[static_cast<size_t>(yy)*w+xx]);
    };
    const float c = sample(x,y);
    const float l=sample(x-1,y), r=sample(x+1,y), u=sample(x,y-1), d=sample(x,y+1);
    const float gh = .5f*(l+r) + .25f*(2.f*c-sample(x-2,y)-sample(x+2,y));
    const float gv = .5f*(u+d) + .25f*(2.f*c-sample(x,y-2)-sample(x,y+2));
    const float dh = std::abs(l-r)+std::abs(2.f*c-sample(x-2,y)-sample(x+2,y));
    const float dv = std::abs(u-d)+std::abs(2.f*c-sample(x,y-2)-sample(x,y+2));
    const float eps = 1.f;
    return std::max(0.f, (gh*(dv+eps)+gv*(dh+eps))/(dh+dv+2.f*eps)-black);
}

// Experimental half-size hybrid: retain MHC 5x5 color-difference estimates,
// but replace green at the two R/B sites with Hamilton-Adams. It is deliberately
// separate from the shipped renderer until scene regressions pass. A caller can
// process consecutive output strips; each output row reads a four-RAW-row halo
// and no full-frame RGB plane is materialized.
inline void demosaicHybridQuad(const uint16_t* raw, int w, int h, int x, int y,
                               int black, float inv, float& r, float& g, float& b) {
    float rs, gs, bs;
    demosaicMhc5x5(raw,w,h,x,y,black,inv,rs,gs,bs);
    float sumR=rs, sumG=gs, sumB=bs;
    for (const auto& [sx,sy] : {std::pair{x+1,y}, std::pair{x,y+1}, std::pair{x+1,y+1}}) {
        demosaicMhc5x5(raw,w,h,sx,sy,black,inv,rs,gs,bs);
        if (((sy&1)*2+(sx&1)) == 1 || ((sy&1)*2+(sx&1)) == 2)
            gs = hamiltonAdamsGreen(raw,w,h,sx,sy,black)*inv;
        sumR+=rs; sumG+=gs; sumB+=bs;
    }
    r=sumR*.25f; g=sumG*.25f; b=sumB*.25f;
}

// Strip scratch budget for a 2040-pixel-wide output and 64-row strips is
// exactly 3*2040*64*sizeof(float) = 1,566,720 bytes (1.494 MiB). The four-row
// Bayer halo is read in-place, so it adds no copied input allocation.
inline constexpr size_t hybridStripScratchBytes(int halfWidth, int stripRows) {
    return size_t(3)*size_t(halfWidth)*size_t(stripRows)*sizeof(float);
}

inline std::vector<float> demosaicHybridStrip(const uint16_t* raw, int w, int h,
                                              int firstOutputRow, int outputRows,
                                              int black, float inv) {
    const int halfW=w/2, halfH=h/2;
    if (!raw || w<6 || h<6 || (w&1) || (h&1) || firstOutputRow<0 || outputRows<=0 ||
        firstOutputRow>halfH-outputRows) return {};
    std::vector<float> rgb(hybridStripScratchBytes(halfW,outputRows)/sizeof(float));
    for (int row=0; row<outputRows; ++row) {
        const int py=firstOutputRow+row;
        for (int px=0; px<halfW; ++px) {
            float r,g,b;
            demosaicHybridQuad(raw,w,h,px*2,py*2,black,inv,r,g,b);
            const size_t i=(size_t(row)*halfW+px)*3;
            rgb[i]=r; rgb[i+1]=g; rgb[i+2]=b;
        }
    }
    return rgb;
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
// paper's closed form. GBRG phase: G at (even, even) and (odd, odd), B at
// (even, odd), R at (odd, even). Per-site entry point: a strip/tile driver
// only needs a 5-row sliding window of RAW — no full-res float plane.
// ---------------------------------------------------------------------
inline void demosaicMhc5x5(const uint16_t* raw, int w, int h, int x, int y,
                           int black, float inv, float& r, float& g, float& b) {
    auto sample = [&](int xx, int yy) {
        if (xx < 0) xx = -xx;
        if (yy < 0) yy = -yy;
        if (xx >= w) xx = 2 * w - 2 - xx;
        if (yy >= h) yy = 2 * h - 2 - yy;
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
        const float rAx = sample(x, y-1) + sample(x, y+1);   // R column
        const float bAx = sample(x-1, y) + sample(x+1, y);   // B row
        const float rAxis2 = sample(x, y-2) + sample(x, y+2);   // interpolation axis
        const float bAxis2 = sample(x-2, y) + sample(x+2, y);
        const float bAxis2b = sample(x, y-2) + sample(x, y+2);
        const float rAxis2b = sample(x-2, y) + sample(x+2, y);
        r = (0.5f*rAx + 0.625f*c + 0.0625f*rAxis2 - 0.125f*rAxis2b - 0.125f*gDiag) * inv;
        b = (0.5f*bAx + 0.625f*c + 0.0625f*bAxis2 - 0.125f*bAxis2b - 0.125f*gDiag) * inv;
    }
}
} // namespace m55
