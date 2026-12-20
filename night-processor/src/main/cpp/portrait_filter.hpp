#pragma once
#include <cstdint>

namespace m55 {
enum PortraitResult { Invalid = -1, NoSubject = 0, Rendered = 1 };

// In-place, upright, opaque RGBA8888. Mask is row-major foreground confidence.
PortraitResult portrait(uint8_t* rgba, int w, int h, int stride, const float* mask,
                        int maskW, int maskH, float aperture) noexcept;

// RGB-guided guided-filter matte refinement (He et al., TPAMI 2013) on a
// quarter-res RGBA8888 working buffer: refines the alpha plane in place using
// the buffer's colour as guidance; confident alpha (<= 5 or >= 250) is kept.
// Exposed for host tests (tests/portrait_test.cpp).
void guidedMatte(const uint8_t* rgba, int w, int h, uint8_t* matte, int radius, float eps);
} // namespace m55
