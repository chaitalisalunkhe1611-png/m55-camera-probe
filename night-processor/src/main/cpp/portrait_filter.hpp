#pragma once
#include <cstdint>

namespace m55 {
enum PortraitResult { Invalid = -1, NoSubject = 0, Rendered = 1 };

// In-place, upright, opaque RGBA8888. Mask is row-major foreground confidence.
PortraitResult portrait(uint8_t* rgba, int w, int h, int stride, const float* mask,
                        int maskW, int maskH, float aperture) noexcept;
} // namespace m55
