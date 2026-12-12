# M55 Camera — Phase 3 (V2/V3 Polish — Final)

Dedicated pure Camera2 + C++20/ARM64 NEON camera application built specifically for **Samsung Galaxy M55 5G (`SM-M556B`)** running Android 16 (SDK 36).

## Features Included (Phases 1–3 Complete)
- **Phase 1 (MVP):** Pure Camera2 12.5MP JPEG + 10-bit `GBRG` RAW DNG capture on proven public IDs `0` (Main) and `1` (Front), full manual ISO (`100–6400`), shutter (`1/43000s–6.18s`), manual focus (`0.0–10.0` diopters), EV compensation, Kelvin/preset WB, tap-to-focus, AE/AF lock, rule-of-thirds grid, and horizon level.
- **Phase 2 (V2 Night Mode):** Native C++20/ARM64 NEON (`:night-processor`) 6-frame / 8-frame RAW burst capture, sharpest-reference selection, 3-level pyramid `16x16` L1/SAD tile alignment (preserving `GBRG` Bayer phase), Tukey/Wiener ghost-rejecting temporal merge, and merged 12.5MP `.dng` + `.jpg` output.
- **Phase 3 (V2/V3 Polish — Final):**
  - **Live 64-Bin Luma Histogram (`HIST`)** with shadow/highlight clipping dots computed natively from the YUV preview stream.
  - **Real-Time Sobel Focus Peaking (`PEAK`)** rendered in native C++ at portrait viewfinder orientation.
  - **3-Frame Exposure Bracketing (`AEB`)** capturing `-2 EV`, `0 EV`, and `+2 EV` RAW DNGs (+ `0 EV` preview JPEG) in one burst for Lightroom/Darktable HDR.
  - **4-Level Laplacian Local Tone Mapping (`LTM ON` / `FILMIC`)** in C++20 for Night Mode preview JPEGs (HDR+ style exposure fusion lifting shadows while protecting highlights).
  - **Pro Presets (`PRESETS`)** with built-in SM-M556B profiles (`Astro 6s`, `Street 1/500`, `Night Handheld`) plus save/delete custom presets.
  - **Thermal & Battery Guard** via `PowerManager.getCurrentThermalStatus()` automatically throttling Night bursts to `4F` at `>= MODERATE` thermal state.

## Build (GitHub Actions)
Push to `main` to trigger `.github/workflows/build-apk.yml` (Gradle 8.13, AGP 8.13.0, JDK 17, NDK r27 `arm64-v8a`, 16 KB page-aligned).
