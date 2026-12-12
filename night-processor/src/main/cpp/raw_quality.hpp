#pragma once
#include "parallel.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace m55 {
inline float noiseVariance(float dn, float black, float range, const float* pair) {
    const float x = std::clamp((dn-black)/range, 0.f, 1.f);
    return std::max(.25f, (pair[0]*x+pair[1])*range*range);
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
} // namespace m55
