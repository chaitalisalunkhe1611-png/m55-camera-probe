# Camera App Design Specification — Samsung Galaxy M55 5G (SM-M556B)

> **Archived pre-probe design.** The optional probes and guesses below are historical, not shipping instructions. The verified constraints and feature gates in [M55 capability decisions](docs/m55-capabilities.md) supersede them.

**Target Device:** Samsung Galaxy M55 5G (`SM-M556B`, board `taro`, SoC Qualcomm Snapdragon 7 Gen 1 `SM7450`, ~7 GB RAM, Android 16 / SDK 36, One UI `80500`)  
**Source of Truth:** Local `dumpsys media.camera` & `getprop` (`report_full_redacted.txt`, `camera_profile_M55.md`) + verified Android/Samsung/academic documentation.  
**Design Philosophy:** Single-device engineering. Prioritise real photographic quality, deterministic manual control, and thermal/memory stability on SM-M556B over cross-device portability.

---

## 1. Research Findings & Open Questions Table

| # | Question | Answer / Finding | Confidence | Source URL / Evidence |
|---|---|---|---|---|
| 1 | Historical hidden-camera-ID probe | **Dropped per constraints.** The implementation uses public Camera2 IDs `0` and `1` only; do not enumerate or open hidden IDs. See `camera_profile_M55.md` for the supported public profile. | Out of scope | `camera_profile_M55.md` |
| 2 | Historical ID 37 / 50 MP capture probe | **Dropped per constraints.** Do not enumerate or configure ID 37, maximum-resolution sensor mode, or a 50 MP capture. The factual supported-camera profile is maintained in `camera_profile_M55.md`. | Out of scope | `camera_profile_M55.md` (public IDs 0/1 only) |
| 3 | Does the phone's OIS work automatically during Camera2 capture? | **Likely YES (hardware-managed by default), but UNVERIFIED on SM-M556B.** `availableOpticalStabilization = [0]` (`OFF` only) means apps cannot toggle OIS via standard Camera2 keys. However, OIS is a self-contained VCM + gyro MCU loop inside the camera module; on many Samsung devices, when not exposed to Camera2, OIS remains active by default in the HAL/firmware. Note also vendor tag `0x80030008 (OISEnable)` in `com.hq.metadata` (Huaqin JDM ODM), which is private. Must be verified empirically in Phase 0 with a 1/4s handheld test. | Medium | [Stack Overflow — Eddy Talvala](https://stackoverflow.com/questions/66233908/camera2-setting-optical-stabilization-does-nothing-ois), [Samsung CamCyclopedia: OIS](https://community.samsung.com/in/conversations/camcyclopedia/OIS-Optical-Image-Stabilization/r2_13484524), [Open Camera Discussion](https://sourceforge.net/p/opencamera/discussion/general/thread/e2674f05/) |
| 4 | Historical vendor-key / extension probe | **Dropped per constraints.** No vendor `enableMFNR` key or CameraX extension is probed or enabled. | Out of scope | `camera_profile_M55.md` |
| 5 | Which sensor models are in this phone? | **UNKNOWN.** Samsung does not publish sensor part numbers for the Galaxy M55 5G, and `dumpsys media.camera` / `getprop` do not expose sensor model strings. We will not infer a capture resolution from product-line marketing. | Unknown | `report_full_redacted.txt` |
| 6 | Historical Ultra HDR (`JPEG_R`) probe | **Dropped per constraints.** No `JPEG_R` output path is configured or tested. | Out of scope | `report_full_redacted.txt` |
| 7 | Memory limits for RAW bursts | The supported 12.5 MP RAW profile requires bounded native/direct-buffer ownership; the eight-frame buffer footprint is approximately 200 MB. Higher-resolution capture paths are out of scope. | High | `report_full_redacted.txt` (`MemTotal: 7.23 GB`, `MemAvailable: 3.39 GB`, `dalvik.vm.heapgrowthlimit: 256m`) |

---

## 2. Recommended Technology Stack

| Component | Recommendation | Exact Version | Confidence | Justification & Source |
|---|---|---|---|---|
| **Language** | Kotlin (App/UI/Camera2) + C++20 (V2 Night Mode only) | Kotlin `2.1.x` (or latest AGP-bundled), C++20 | High | Coroutines/Flow simplify Camera2's async state machine; C++20 + ARMv8 NEON is mandatory in V2 to align/merge 12.5MP 10-bit RAW frames without hitting the 256 MB JVM heap limit. |
| **SDK Levels** | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 34` | Android 16 (SDK 36) | High | Single-device app for SM-M556B running Android 16 (`ro.build.version.sdk = 36`). Setting `minSdk = 34` avoids legacy compatibility branches while keeping full access to modern Camera2 APIs (`SENSOR_PIXEL_MODE`, `SessionConfiguration`, `DngCreator`). |
| **Camera API** | **Camera2 API (Primary)** | Android Platform SDK 36 | High | Use Camera2 for `RAW_SENSOR`, `DngCreator`, burst capture, manual exposure/focus, and the two supported public IDs. Hidden-ID probing and CameraX integration are dropped per constraints. |
| **CameraX Extensions** | None | N/A | Out of scope | Dropped per constraints; no CameraX dependency or extension probe is included. |
| **UI Framework** | Jetpack Compose + Material 3 | Compose BOM `2025.10.00` (or latest stable) | High | Fast to build pro camera HUDs (manual sliders, histogram, focus peaking, lens switcher) with clean unidirectional state flow. Use `AndroidView` wrapping a `SurfaceView` for the zero-copy camera preview. |
| **DNG Writing** | `android.hardware.camera2.DngCreator` | Platform SDK 36 | High | Reads `CameraCharacteristics` (black level `64`, white level `1023`, Bayer `GBRG` on ID 0/1, `BGGR` on ID 20/51, color matrices `colorTransform1/2`, `forwardMatrix1/2`, `calibrationTransform1/2`) and `TotalCaptureResult` (`dynamicBlackLevel`, `neutralColorPoint`, `noiseProfile`) automatically to emit spec-compliant DNGs. ([Android Camera2 Docs](https://developer.android.com/reference/android/hardware/camera2/package-summary)) |
| **EXIF / MediaStore** | `androidx.exifinterface:exifinterface` | `1.3.7` | High | Reliable EXIF tagging for JPEGs and proper `MediaStore.Images.Media` scoped-storage writes on Android 16. |
| **NDK / Native** | Android NDK (r27+ LTS) + CMake — **V2 ONLY** | NDK `27.x` (LTS) | High | **Do NOT add NDK in MVP.** Add in V2 strictly for the Night Mode RAW burst alignment/merge engine (ARM64 NEON intrinsics). |
| **OpenCV** | **NOT recommended for production** | N/A | High | OpenCV's Android AAR adds ~30–50 MB, is awkward with 10-bit unpacked Bayer `RAW_SENSOR` (`uint16_t` GBRG), and is slower than a focused ~400-line C++20/NEON tile-alignment + temporal merge kernel. |

---

## 3. Architecture

### Modules (Single-Person Maintainable)
1. `:app` — Compose UI, HUD (ISO/Shutter/Focus/EV/WB dials, histogram, shutter button, gallery thumbnail), lifecycle binding.
2. `:camera-engine` — Pure Camera2 wrapper:
   - `CameraController`: Opens/closes `CameraDevice`, manages `CameraCaptureSession`, handles 3A state machine (AF/AE lock, tap-to-focus, manual overrides).
   - `CapturePipeline`: Configures output surfaces (`SurfaceView` preview, `ImageReader(JPEG)`, `ImageReader(RAW_SENSOR)`), dispatches single, RAW+JPEG, and burst requests.
   - `DngWriter` & `JpegWriter`: Pairs `Image` buffers with their matching `TotalCaptureResult` by `SENSOR_TIMESTAMP` and writes to `MediaStore`.
3. `:night-processor` *(V2 only, NDK C++20)* — JNI bridge + native Bayer align-and-merge engine, outputting a denoised 16-bit Bayer buffer back to `DngCreator` (or a tone-mapped JPEG).
4. The historical `:probe` module is dropped per constraints; validation uses only supported public IDs and recorded profile evidence.

### Threading Model
- **Main Thread (UI):** Compose rendering, user input, `SurfaceView` lifecycle. Never touches `Image` buffers or disk I/O.
- **`CameraThread` (`HandlerThread`, `THREAD_PRIORITY_URGENT_DISPLAY`):** All `CameraDevice`, `CameraCaptureSession`, and `CaptureCallback` calls.
- **`ImageReaderThread` (`HandlerThread`):** Receives `onImageAvailable()`, copies/hands off `Image` + matches `TotalCaptureResult`, immediately closes `Image` to avoid stalling the HAL (`pipelineMaxDepth = 8`).
- **`IoDispatcher` (`Dispatchers.IO`):** `DngCreator.writeImage()`, JPEG saving, `MediaStore` commits.
- **`ComputeDispatcher` (`Dispatchers.Default` / C++ thread pool, 4 threads on Cortex-A710 big cores):** V2 Night Mode alignment & merging.

### Capture Pipeline Diagram
```text
[Compose UI / Manual Controls]
        │ (StateFlow: ISO, Shutter, Focus, WB, EV, Mode)
        ▼
[CameraController (CameraThread)]
        │ builds CaptureRequest (TEMPLATE_PREVIEW / TEMPLATE_STILL_CAPTURE)
        ▼
[Camera2 HAL (SM7450 / device@3.7)]
   ├──► Surface 1: SurfaceView (1440x1080 / 4:3 Preview @ 30fps)
   ├──► Surface 2: ImageReader (JPEG, 4080x3060, maxImages=3)
   └──► Surface 3: ImageReader (RAW_SENSOR, 4080x3072, maxImages=4 [MVP] / 8 [V2])
                 │
                 ▼ (Match by SENSOR_TIMESTAMP)
         [FramePairer (ImageReaderThread)]
           ├── Single / RAW+JPEG ──► [IoDispatcher] ──► DngCreator + JPEG ──► MediaStore
           └── Night Burst (V2)  ──► [JNI -> C++20 NEON Align & Merge]
                                        ├──► Merged 16-bit Bayer ──► DngCreator ──► .dng
                                        └──► Basic Demosaic/ToneMap ──► .jpg (optional)
```

---

## 4. Tiered Feature List

### Tier 1: MVP (Must-Have — 1 Person, ~2–3 Weeks)
- **Public Camera Capture:** Full-resolution 12.5MP JPEG (`4080x3060`) on Main (`ID 0`) and Front (`ID 1`).
- **RAW + JPEG Capture:** Simultaneous `RAW_SENSOR` (`4080x3072` on ID 0, `4096x3072` on ID 1) saved as valid `.dng` via `DngCreator` + `.jpg`.
- **Full Manual Controls (ID 0):**
  - ISO (`100–6400`, analog max `6400`).
  - Shutter speed (`1/43000s` to `6.18s`, `22800 ns` – `6176000000 ns`).
  - Manual Focus (`0.0` infinity to `10.0` diopters / ~10 cm min focus).
  - Exposure Compensation (`-2.0` to `+2.0 EV` in `1/6 EV` steps, `-12..+12`).
  - White Balance (Auto + presets + manual Kelvin/RGB gains via `COLOR_CORRECTION_GAINS`).
- **Tap-to-Focus & AE/AF Lock:** Metering regions (`maxRegions = [1, 0, 1]` on ID 0).
- **Lens Switching:** Public IDs `0` (Main) and `1` (Front) only. Hidden IDs are dropped per constraints.
- **Minimal HUD:** Live exposure readout (ISO/shutter), 3x3 grid, level indicator, quick-view last photo.

### Tier 2: V2 (Quality & Computational Photography — ~3–5 Weeks)
- **Burst Night Mode (RAW Align & Merge):** 6–8 frame `RAW_SENSOR` burst on ID `0` -> C++20 NEON tile alignment + robust temporal merge -> clean 16-bit DNG + tone-mapped JPEG.
- **Zero-Shutter-Lag (ZSL) Ring Buffer:** Keep last 3–4 RAW frames in memory for instant daytime capture.
- **Live Luma Histogram & Focus Peaking:** Lightweight YUV/GLES shader on preview.
- **Exposure Bracketing (AEB):** 3-frame (`-2, 0, +2 EV`) RAW burst for external HDR merging (e.g., Lightroom/Darktable).
- **50 MP / ID 37 mode:** Dropped per constraints; do not implement or claim.

### Tier 3: V3 (Nice-to-Have / Polish)
- **Custom Local Tone Mapping (HDR+ style):** Exposure fusion / Laplacian pyramid in C++ for night JPEGs directly on-device.
- **Pro Presets:** Save/load custom manual profiles (e.g., "Astro 6s ISO 800", "Street 1/500s").
- **Thermal & Battery Guard:** Monitor `PowerManager.getCurrentThermalStatus()` and throttle burst count if thermal status $\ge$ `THERMAL_STATUS_MODERATE`.
- **CameraX Extensions Night/HDR Toggle:** Dropped per constraints; not part of the supported capture path.

---

## 5. Phase Plan & Phase 0 Decision Tree

### Archived Phase 0 probe plan — dropped per constraints

The legacy probe plan below is retained only as history. Do not implement or run
it: the supported surface is public Camera2 IDs `0` and `1`, 12.5 MP maximum,
and 4K30 maximum. Hidden-ID enumeration, ID 37 / 50 MP, vendor `enableMFNR`,
CameraX extensions, and `JPEG_R` probes are **dropped per constraints**. The
observed public-camera profile and factual capability tables remain in
`camera_profile_M55.md`.

- The old hidden-ID open/capture loop (including IDs `20`, `24`, `37`, `38`,
  and `51`) is dropped per constraints; use only IDs `0` and `1`.
- The old ID 37 50 MP `ImageReader` and maximum-resolution path is dropped per
  constraints; do not configure or claim a 50 MP mode.
- The OIS empirical test remains a manual validation question only; it does not
  authorize changing exposure policy based on assumption.
- The vendor session-key, CameraX extension, and Ultra HDR (`JPEG_R`) probes
  are dropped per constraints.

### Decision tree — superseded

- Hidden-camera and 50 MP branches are dropped per constraints. Keep capture
  sizes at or below the public 12.5 MP profiles in `camera_profile_M55.md`.
- The switcher is restricted to public ID `0` (rear) and ID `1` (front).
- No vendor session-key or unsupported extension path is enabled.

### Subsequent Phases
- **Phase 1 (MVP):** Camera2 core, preview, JPEG + DNG capture, full manual controls, lens switcher for proven IDs.
- **Phase 2 (V2 Night Mode):** NDK C++20 RAW burst capture + tile alignment + temporal merge + DNG output.
- **Phase 3 (V2/V3 Polish):** Histogram, focus peaking, AEB, local tone mapping, thermal guard.

---

## 6. Image Pipeline Design for Night Mode (V2)

Based on Hasinoff et al., *"Burst Photography for High Dynamic Range and Low-Light Imaging on Mobile Cameras"* (SIGGRAPH Asia 2016) ([Stanford PDF](https://graphics.stanford.edu/papers/hdrp/hasinoff-hdrplus-sigasia16.pdf)), adapted for SM7450 (Snapdragon 7 Gen 1) and 10-bit `GBRG` RAW:

### Capture Strategy
- **Frame Count:** **6 to 8 frames** (12.5MP `4080x3072` `RAW_SENSOR`).
  - *Why not 15+ frames?* At 25.1 MB/frame, 8 frames = ~200 MB native RAM (safe within `MemAvailable` ~3.4 GB) and keeps capture time under ~1.0–1.5s handheld.
- **Exposure:** Constant exposure across all frames (no bracketing), slightly underexposed (`-0.5` to `-1.0 EV`) to protect highlights (streetlights, signs). Cap per-frame shutter at `1/8s` (if OIS works) or `1/15s` (if OIS is off), ISO up to `3200–6400`.
- **Reference Frame Selection:** Pick the sharpest frame among the first 3 frames (measured via fast downsampled green-channel Laplacian variance) to minimize shutter lag and motion blur.

### Alignment & Merge (C++20 + ARM64 NEON)
1. **Black-Level Subtraction:** Subtract `64` (or `TotalCaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL`) from each 10-bit pixel (`0..1023`).
2. **Coarse-to-Fine Tile Alignment:**
   - Average each `2x2` Bayer quad (`G, B, R, G`) into a half-res (`2040x1536`) grayscale plane.
   - Build a 3-level Gaussian pyramid (`2040x1536` $\rightarrow$ `1020x768` $\rightarrow$ `510x384`).
   - Run `16x16` block matching (L1/SAD distance) coarse-to-fine to get per-tile `(dx, dy)` integer shifts (snapped to even pixel offsets to preserve `GBRG` Bayer phase).
3. **Robust Temporal Merge (Spatial/Frequency):**
   - For each aligned tile, compute per-tile difference against the reference frame.
   - Use a **Tukey/Wiener-style weight** based on the sensor's `noiseProfile` (read from `TotalCaptureResult.SENSOR_NOISE_PROFILE`): pixels/tiles within expected shot+read noise are averaged; moving objects (large residual) fall back toward the reference frame to prevent ghosting.
4. **Output:** Write the merged 16-bit linear Bayer buffer to a `.dng` via `DngCreator` (giving maximum editing latitude) and optionally run a fast bilinear/Malvar-He-Cutler demosaic + S-curve tone map for an instant preview `.jpg`.

### Expected Quality Gain & Honest Limits vs. GCam & Samsung Stock
- **Expected Gain:** Merging $N=8$ aligned frames reduces random shot/read noise by roughly $\sqrt{8} \approx 2.8\times$ (~1.5 stops cleaner shadows, noticeably less chroma blotching, cleaner DNGs for Lightroom/Snapseed).
- **Where a Custom App CANNOT Beat GCam or Samsung Stock (Plain Truth):**
  1. **No Proprietary AI/NPU Denoising:** Samsung Stock uses Qualcomm Hexagon DSP/NPU (`libmmcamera_mfnr_t4.so`, `com.arcsoft.node.supernightraw`, `isAIDE2Enabled`), and GCam uses Google's proprietary Sabre/HDR+ multi-frame demosaic + ML tone mapping. A solo-built C++ CPU pipeline cannot match their deep-learning denoisers or semantic sky/face tone mapping.
  2. **No Sub-Pixel Super-Resolution (Sabre):** Implementing true sub-pixel Bayer super-resolution + hand-tremor fusion without artifacts is a multi-year team effort.
  3. **Where Your App CAN Win:** **Predictable, un-oversharpened, zero-watercolor-smearing DNGs**, full manual shutter up to `6.18s` (tripod/astro), zero-bloat UI, and exact control over exposure/focus without Samsung's aggressive noise-reduction smoothing.

---

## 7. Risks & Unknowns List

| Risk / Unknown | Severity | Mitigation |
|---|---|---|
| Hidden camera IDs outside the public pair | Out of scope | Enumeration and opening are dropped per constraints; use only public IDs `0` and `1`. |
| **OIS disabled in Camera2** | Medium | Test empirically in Phase 0. If off, lower handheld shutter ceiling to `1/15s` and rely on burst merging. |
| **`ro.camera.disableJpegR=true` blocks Ultra HDR** | Low | Do not depend on `JPEG_R`; use standard 8-bit JPEG + 10-bit/16-bit DNG. |
| **JDM ODM (`com.hq.metadata`) Camera2 quirks** | Medium | M55 is a JDM device (`com.sec.feature.jdm_sensoralgo`). Test `CONTROL_AE_MODE_OFF` + `RAW_SENSOR` + `DngCreator` color matrices carefully in Phase 0/MVP for tint or black-level drift. |
| **Thermal throttling / LMK kills during 8-frame bursts** | Medium | Keep burst buffers in native C++ memory, process incrementally (accumulate into a single 32-bit accumulator buffer rather than holding all 8 frames if RAM is tight), and monitor `PowerManager.getCurrentThermalStatus()`. |
| **DNG color/vignetting mismatch** | Low | Always pass `TotalCaptureResult` and `CameraCharacteristics` directly to `DngCreator` and verify `lensShadingApplied = TRUE` (per `dumpsys`) so double-correction does not occur. |

---

## 8. Real-Device Test Plan (SM-M556B)

Compare **Custom App (MVP & V2)** vs. **Samsung Stock Camera** vs. **GCam 9.4.103** across 5 repeatable scenes:

| Scene | Lighting | Settings / Mode | What to Inspect (100% Crop & Histogram) |
|---|---|---|---|
| **1. Daylight High-Detail** (brick wall, tree foliage, text sign) | Bright sun | Auto + RAW+JPEG, public IDs 0/1, within 12.5 MP; prior ID 37 / 50 MP branch dropped per constraints | Fine texture, oversharpening halos (Samsung tends to oversharpen), DNG color accuracy in Lightroom/Snapseed. |
| **2. High-Contrast Backlit** (window interior / sunset) | High DR | Auto + `-1.0 EV` RAW | Highlight clipping, shadow recovery latitude in DNG vs Stock/GCam HDR. |
| **3. Handheld Low-Light** (dim street / indoor lamp) | ~5–20 lux | Custom Night Burst (6–8 frames) vs Stock Night vs GCam Night Sight | Shadow noise, chroma blotching, motion blur (OIS check), ghosting on moving cars/people. |
| **4. Long Exposure Tripod** (night sky / static street) | < 1 lux | Manual `4s–6s`, ISO `400–800`, RAW | Hot pixels, amp glow, black-level uniformity (`64`), focus infinity accuracy. |
| **5. Stability & Thermal Stress** | Indoor | 20 consecutive RAW+JPEG shots + 5 consecutive Night Bursts | Frame drops, `ImageReader` stalls, peak RAM (`adb shell dumpsys meminfo`), battery temp (`dumpsys battery`). |

### Acceptance Criteria for MVP
- Zero crashes or HAL disconnects across 20 consecutive RAW+JPEG captures.
- DNGs open cleanly in Google Photos, Snapseed, and Adobe Lightroom with accurate white balance and no purple/green tint.
- Manual ISO, shutter (up to `6.18s`), and focus distance match `TotalCaptureResult` values within 5%.