# Camera App Design Specification — Samsung Galaxy M55 5G (SM-M556B)

> **Archived pre-probe design.** The optional probes and guesses below are historical, not shipping instructions. The verified constraints and feature gates in [M55 capability decisions](docs/m55-capabilities.md) supersede them.

**Target Device:** Samsung Galaxy M55 5G (`SM-M556B`, board `taro`, SoC Qualcomm Snapdragon 7 Gen 1 `SM7450`, ~7 GB RAM, Android 16 / SDK 36, One UI `80500`)  
**Source of Truth:** Local `dumpsys media.camera` & `getprop` (`report_full_redacted.txt`, `camera_profile_M55.md`) + verified Android/Samsung/academic documentation.  
**Design Philosophy:** Single-device engineering. Prioritise real photographic quality, deterministic manual control, and thermal/memory stability on SM-M556B over cross-device portability.

---

## 1. Research Findings & Open Questions Table

| # | Question | Answer / Finding | Confidence | Source URL / Evidence |
|---|---|---|---|---|
| 1 | Can a normal third-party app open hidden IDs `20`, `24`, `37`, `51` on a Samsung phone running Android 16? | **Likely blocked or restricted on stock package names; UNVERIFIED on SM-M556B Android 16 until Phase 0.** `getCameraIdList()` only exposes `"0"` and `"1"`. Samsung's CameraService historically restricts hidden/auxiliary IDs to an internal package-name allowlist (e.g., `com.sec.android.app.camera`, `com.samsung.android.scan3d`). Because `com.samsung.android.scan3d` is already installed on your phone (`report_full_redacted.txt`), a non-root custom app cannot reuse that package name due to signature collision. Calling `openCamera("20", ...)` directly may throw `IllegalArgumentException` or `CameraAccessException` (`CAMERA_DISABLED`/`CAMERA_ERROR`). Must be tested in Phase 0. | Medium (general Samsung behavior) / **Unknown** (SM-M556B Android 16) | [Stack Overflow — Eddy Talvala (Android Camera team)](https://stackoverflow.com/questions/76754339/how-to-check-if-a-hidden-camera-id-can-be-used-to-open-camera-camera2-api), [GitHub scrcpy #4675](https://github.com/Genymobile/scrcpy/issues/4675), `report_full_redacted.txt` |
| 2 | Can it capture 50MP via ID `37`, and is that useful or just a binned/remosaic result? | **UNVERIFIED if ID `37` opens.** In `dumpsys`, ID `37` advertises `ULTRA_HIGH_RESOLUTION_SENSOR`, `binningFactor = [2, 2]`, `pixelArraySizeMaximumResolution = 8160x6144`, and `availableStreamConfigurationsMaximumResolution` (8160x6120 JPEG/YUV, 8160x6144 RAW). Using it requires `CaptureRequest.SENSOR_PIXEL_MODE = SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION` (API 31+). Note: `com.qti.node.remosaic` is present in vendor tags, meaning 50MP on a Quad-Bayer (`2x2` binned) sensor is a **remosaic** output—useful in bright daylight for fine detail, but noisier and capped at `0.25s` max exposure (vs `6.18s` on ID `0`). | High (API & HAL metadata) / **Unknown** (3rd-party access) | [AOSP CameraCharacteristics.java](https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/hardware/camera2/CameraCharacteristics.java), [Android CaptureResult Docs](https://developer.android.com/reference/android/hardware/camera2/CaptureResult), `report_full_redacted.txt` |
| 3 | Does the phone's OIS work automatically during Camera2 capture? | **Likely YES (hardware-managed by default), but UNVERIFIED on SM-M556B.** `availableOpticalStabilization = [0]` (`OFF` only) means apps cannot toggle OIS via standard Camera2 keys. However, OIS is a self-contained VCM + gyro MCU loop inside the camera module; on many Samsung devices, when not exposed to Camera2, OIS remains active by default in the HAL/firmware. Note also vendor tag `0x80030008 (OISEnable)` in `com.hq.metadata` (Huaqin JDM ODM), which is private. Must be verified empirically in Phase 0 with a 1/4s handheld test. | Medium | [Stack Overflow — Eddy Talvala](https://stackoverflow.com/questions/66233908/camera2-setting-optical-stabilization-does-nothing-ois), [Samsung CamCyclopedia: OIS](https://community.samsung.com/in/conversations/camcyclopedia/OIS-Optical-Image-Stabilization/r2_13484524), [Open Camera Discussion](https://sourceforge.net/p/opencamera/discussion/general/thread/e2674f05/) |
| 4 | Can third-party apps use Samsung's vendor session keys (`enableMFNR`, `HDRVideoMode`) or Samsung Camera Extensions? | **Vendor session keys: UNVERIFIED / fragile.** `enableMFNR` (`0x806c0002`, `org.codeaurora.qcamera3.sessionParameters`) is listed in `availableSessionKeys` on ID `0`, so constructing a `CaptureRequest.Key<Int>` via reflection/constructor *may* be accepted by the HAL—or silently ignored if gated by `com.hq.metadata.ApkRunning`. **CameraX Extensions: Likely YES** for Night/HDR/Bokeh on public IDs, because `com.android.cameraextensions` and `com.samsung.android.sdk.camera.processor` are present on the device, though JDM devices (`com.sec.feature.jdm_sensoralgo`) vary in which extension modes are enabled. Test both in Phase 0. | Medium | [Samsung Galaxy Camera Ecosystem](https://community.samsung.com/in/conversations/camcyclopedia/Samsung-Galaxy-Camera-Ecosystem/r2_13958899), `report_full_redacted.txt` |
| 5 | Which sensor models are in this phone? | **UNKNOWN.** Samsung does not publish sensor part numbers for the Galaxy M55 5G (50MP f/1.8 OIS main, 8MP f/2.2 ultrawide, 2MP f/2.4 macro, 50MP f/2.45 front), and `dumpsys media.camera` / `getprop` do not expose sensor model strings. We will not guess. | Unknown | [Samsung India M55 Specs](https://www.samsung.com/in/smartphones/galaxy-m/galaxy-m55-5g-light-green-128gb-sm-m556blgains/), [91mobiles M55 Specs](https://www.91mobiles.com/samsung-galaxy-m55-5g-price-in-india), `report_full_redacted.txt` |
| 6 | **Bonus finding:** Is Ultra HDR (`JPEG_R`) actually usable? | **Likely NO (disabled at system property level).** Although format `54` (`JPEG_R` / Ultra HDR) appears in `availableStreamConfigurations`, `getprop` shows `[ro.camera.disableJpegR]: [true]`. Do not rely on HAL-generated Ultra HDR without verifying in Phase 0. | High | `report_full_redacted.txt` |
| 7 | **Bonus finding:** Memory limits for RAW bursts on 7 GB RAM | Java/Kotlin heap is strictly capped at `256 MB` (`dalvik.vm.heapgrowthlimit`) or `512 MB` (`dalvik.vm.heapsize` with `largeHeap="true"`). A single 12.5MP 16-bit unpacked `RAW_SENSOR` buffer (`4080x3072x2`) is **~25.1 MB**; an 8-frame burst is **~200 MB**. A 50MP RAW buffer (`8160x6144x2`) is **~100.3 MB**; an 8-frame burst is **~802 MB** (instant OOM in JVM, heavy DMA-BUF/LMK pressure even in native). All burst buffers must live in native/DirectByteBuffer/ImageReader memory and be streamed/accumulated in C++. | High | `report_full_redacted.txt` (`MemTotal: 7.23 GB`, `MemAvailable: 3.39 GB`, `dalvik.vm.heapgrowthlimit: 256m`) |

---

## 2. Recommended Technology Stack

| Component | Recommendation | Exact Version | Confidence | Justification & Source |
|---|---|---|---|---|
| **Language** | Kotlin (App/UI/Camera2) + C++20 (V2 Night Mode only) | Kotlin `2.1.x` (or latest AGP-bundled), C++20 | High | Coroutines/Flow simplify Camera2's async state machine; C++20 + ARMv8 NEON is mandatory in V2 to align/merge 12.5MP 10-bit RAW frames without hitting the 256 MB JVM heap limit. |
| **SDK Levels** | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 34` | Android 16 (SDK 36) | High | Single-device app for SM-M556B running Android 16 (`ro.build.version.sdk = 36`). Setting `minSdk = 34` avoids legacy compatibility branches while keeping full access to modern Camera2 APIs (`SENSOR_PIXEL_MODE`, `SessionConfiguration`, `DngCreator`). |
| **Camera API** | **Camera2 API (Primary)** | Android Platform SDK 36 | High | **Why not CameraX for the main engine?** CameraX abstracts away `RAW_SENSOR`, `DngCreator`, `captureBurst()`, manual `CONTROL_AE_MODE_OFF` (ISO/shutter), manual focus distance, and hidden camera ID probing. Furthermore, `Camera2Interop` is being deprecated in newer CameraX releases ([Android Docs: Migrate Camera2 to CameraX](https://developer.android.com/agents/skills/camera/camerax/references/camera2-to-camerax)). Use pure Camera2 for full control. |
| **CameraX Extensions (Optional Probe Only)** | `androidx.camera:camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-extensions` | `1.5.1` (stable on Maven) | Medium | Include **only in Phase 0** to test whether Samsung's `com.android.cameraextensions` exposes `NIGHT` or `HDR` modes. If Extensions Night Mode works well, it can be an optional mode; otherwise drop CameraX from the production app to keep the binary lean. ([Maven Repository](https://mvnrepository.com/artifact/androidx.camera/camera-core)) |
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
4. `:probe` *(Phase 0 only)* — Standalone diagnostic screen/app to test all open questions on SM-M556B.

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
- **Lens Switching (Proven IDs Only):** Initially `0` (Main) and `1` (Front); dynamically add `20` (Ultrawide) / `37` (50MP) / `51` (Macro) **only if Phase 0 proves they open**.
- **Minimal HUD:** Live exposure readout (ISO/shutter), 3x3 grid, level indicator, quick-view last photo.

### Tier 2: V2 (Quality & Computational Photography — ~3–5 Weeks)
- **Burst Night Mode (RAW Align & Merge):** 6–8 frame `RAW_SENSOR` burst on ID `0` -> C++20 NEON tile alignment + robust temporal merge -> clean 16-bit DNG + tone-mapped JPEG.
- **Zero-Shutter-Lag (ZSL) Ring Buffer:** Keep last 3–4 RAW frames in memory for instant daytime capture.
- **Live Luma Histogram & Focus Peaking:** Lightweight YUV/GLES shader on preview.
- **Exposure Bracketing (AEB):** 3-frame (`-2, 0, +2 EV`) RAW burst for external HDR merging (e.g., Lightroom/Darktable).
- **50MP Mode (Conditional):** Enabled *only* if Phase 0 proves ID `37` opens and produces real remosaic detail.

### Tier 3: V3 (Nice-to-Have / Polish)
- **Custom Local Tone Mapping (HDR+ style):** Exposure fusion / Laplacian pyramid in C++ for night JPEGs directly on-device.
- **Pro Presets:** Save/load custom manual profiles (e.g., "Astro 6s ISO 800", "Street 1/500s").
- **Thermal & Battery Guard:** Monitor `PowerManager.getCurrentThermalStatus()` and throttle burst count if thermal status $\ge$ `THERMAL_STATUS_MODERATE`.
- **CameraX Extensions Night/HDR Toggle:** Included *only* if Phase 0 proves Samsung's Extensions vendor library delivers superior results.

---

## 5. Phase Plan & Phase 0 Decision Tree

### Phase 0: Capability Probe App (2–3 Days — Mandatory First Step)
Build a minimal single-Activity Kotlin app (`:probe`) with a scrollable `TextView` / "Export Log" button that runs 6 automated tests on your SM-M556B and prints PASS/FAIL + exact exception/metrics:
1. **Hidden ID Probe:** Loop `["0", "1", "20", "24", "37", "38", "51"]`. For each, call `getCameraCharacteristics(id)` and `openCamera(id, ...)`. Log whether it opens, creates a preview session, and captures 1 JPEG + 1 RAW frame.
2. **ID 37 50MP Probe:** If ID `37` opens, configure `ImageReader(8160, 6120, JPEG)` and `ImageReader(8160, 6144, RAW_SENSOR)` with `SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION`. Save both and inspect 100% crop vs ID `0` upscaled 2x.
3. **OIS Empirical Probe:** Capture 5 handheld shots at `1/4s` (`250ms`) on ID `0` in Camera2 vs Samsung Stock Pro Mode at `1/4s`. Compare motion blur visually to confirm whether hardware OIS runs automatically.
4. **Vendor Session Key Probe:** Construct `CaptureRequest.Key("org.codeaurora.qcamera3.sessionParameters.enableMFNR", Int::class.java)` and pass it in `SessionConfiguration.setSessionParameters()`. Log whether the session configures without error and compare low-light JPEG noise with `enableMFNR = 1` vs `0`.
5. **CameraX Extensions Probe:** Query `ExtensionsManager.isExtensionAvailable(cameraSelector, ExtensionMode.NIGHT)` and `ExtensionMode.HDR` on ID `0`.
6. **Ultra HDR (`JPEG_R`) Probe:** Attempt to open a `JPEG_R` (`ImageFormat.JPEG_R`) `ImageReader` on ID `0` to confirm if `ro.camera.disableJpegR=true` blocks it.

### Decision Tree (Driven by Phase 0 Results)
- **If ID `37` opens AND 100% crops beat 2x-upscaled ID `0`:** Add a "50MP Daylight" mode in V2 (cap burst size to 1 frame; warn user max exposure is `0.25s`).
  - **Else:** Drop ID `37` completely; stay on 12.5MP binned ID `0` for all modes.
- **If ID `20` (Ultrawide) or `24` (Logical) opens:** Add `0.5x` Ultrawide button to the lens switcher in MVP (respecting ID `20`'s fixed focus, `BGGR` Bayer, black level `65`, max exposure `0.33s`).
  - **Else:** Restrict lens switcher to `1x` (ID `0`) and `Front` (ID `1`). Do **not** waste time on package-name spoofing (blocked by preinstalled `com.samsung.android.scan3d` without root).
- **If OIS is confirmed active in Camera2:** Set handheld Night Mode per-frame exposure ceiling to `1/8s–1/4s` (`125–250 ms`).
  - **Else (OIS inactive):** Cap handheld Night Mode per-frame exposure to `1/20s–1/15s` (`50–66 ms`) and rely on more frames (8–10) + alignment.
- **If `enableMFNR` works AND reduces JPEG noise:** Enable it for standard Auto JPEG mode (keep OFF for RAW bursts).
  - **Else:** Ignore vendor session keys; rely on our own RAW pipeline.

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
| **Hidden IDs (`20`, `24`, `37`, `51`) blocked by Samsung CameraService** | High | Test in Phase 0. Design MVP around public IDs `0` and `1` so the app is 100% useful even if hidden IDs fail. |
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
| **1. Daylight High-Detail** (brick wall, tree foliage, text sign) | Bright sun | Auto + RAW+JPEG (and 50MP if ID 37 works) | Fine texture, oversharpening halos (Samsung tends to oversharpen), DNG color accuracy in Lightroom/Snapseed. |
| **2. High-Contrast Backlit** (window interior / sunset) | High DR | Auto + `-1.0 EV` RAW | Highlight clipping, shadow recovery latitude in DNG vs Stock/GCam HDR. |
| **3. Handheld Low-Light** (dim street / indoor lamp) | ~5–20 lux | Custom Night Burst (6–8 frames) vs Stock Night vs GCam Night Sight | Shadow noise, chroma blotching, motion blur (OIS check), ghosting on moving cars/people. |
| **4. Long Exposure Tripod** (night sky / static street) | < 1 lux | Manual `4s–6s`, ISO `400–800`, RAW | Hot pixels, amp glow, black-level uniformity (`64`), focus infinity accuracy. |
| **5. Stability & Thermal Stress** | Indoor | 20 consecutive RAW+JPEG shots + 5 consecutive Night Bursts | Frame drops, `ImageReader` stalls, peak RAM (`adb shell dumpsys meminfo`), battery temp (`dumpsys battery`). |

### Acceptance Criteria for MVP
- Zero crashes or HAL disconnects across 20 consecutive RAW+JPEG captures.
- DNGs open cleanly in Google Photos, Snapseed, and Adobe Lightroom with accurate white balance and no purple/green tint.
- Manual ISO, shutter (up to `6.18s`), and focus distance match `TotalCaptureResult` values within 5%.