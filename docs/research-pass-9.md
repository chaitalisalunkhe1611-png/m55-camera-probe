# Pass-9 research & design — SM-M556B "Flagship Rear + Front"

Status: design truth for pass 9, written **before** production code (same
discipline as `docs/research-pass-6/7/8.md`). Six workstreams in prompt order:
(A) full-resolution 12.5 MP Night/AEB/Long-Exposure JPEGs + sharpening,
(B) front-camera colour/mirror/screen-flash, (C) rear flash + face-detect AE,
(D) ZSL, (E) viewfinder polish + `CameraController` extraction,
(F) R8/CI release hardening. Every item is gated on the dump
(`report_full_redacted.txt`, the sole hardware truth) plus official Android
reference pages opened in this pass; a failed gate is **NO-GO** and omitted,
never shipped as a stub.

## 0. Sandbox honesty (read first)

- This sandbox has **no JDK, no Android SDK, no Gradle, no CMake**
  (`java`/`gradle`/`sdkmanager`/`cmake` absent; only host `g++` + `python3`).
  CI (`.github/workflows/build-apk.yml`) installs JDK 17 / Gradle 8.13 /
  SDK 36 / NDK 27 / CMake 3.22.1 directly. Therefore Kotlin/Gradle/APK gates
  are **CI-run**; host C++ tests and `tools/verify.py` run locally (the
  native host test uses a stub `jni.h` in `/tmp`, exactly as pass 6 §4 —
  CI uses the real JDK header). Nothing on-device is claimed; every device
  behaviour is **NOT MEASURED** (§8 checklist).
- Branch: this Arena session works on its fixed branch
  `arena/66aafca7-m55-camera-probe` (branched from `main` @ `649ffba`);
  the requested `arena/pass-9-flagship-rear-front` name cannot be created
  inside this session, so pass 9 lands on the session branch.
- No new JNI symbols are introduced (existing entry points change output
  buffer semantics from half-res to full-res RGBA — see §4A), so
  `tools/verify.py` JNI parity is preserved by construction.

## 1. Dump evidence (report_full_redacted.txt)

Camera 0 static block: lines 1754–2608. Camera 1: lines 2611–3437.
Only public IDs `0`/`1` are used; hidden IDs (20/24/37/38/51) are never
touched, and no NO-GO vendor keys (`enableMFNR`, hybrid AE priority,
Ultra HDR/JPEG_R, EIS ON, forced OIS) are re-introduced
(`aeAvailablePriorityModes=[0]` both lenses, lines 2601–2602 / 3434–3435;
`availableVideoStabilizationModes=[0]`, lines 1784–1785 / 2641–2642;
`availableOpticalStabilization=[0]`, lines 1845–1846 / 2692–2693).

| Quantity | Camera 0 (rear) | Camera 1 (front) | Dump lines |
|---|---|---|---|
| `aeAvailableModes` | `[0 1 2 3]` | `[0 1]` | 1768–1769 / 2625–2626 |
| `flash.info.available` | `TRUE` | `FALSE` | 1827–1828 / 2674–2675 |
| `flash.info.strengthMaximumLevel` / default | `5` / `1` | *(absent)* | 2603–2606 / — |
| `availableEdgeModes` | `[1 2 0 3]` | `[1 2 0 3]` | 1825–1826 / 2672–2673 |
| `availableNoiseReductionModes` | `[0 1 2 3 4]` | `[0 1 2 3 4]` | 1857–1858 / 2704–2705 |
| `control.maxRegions` [AF, AE, AWB] | `[1 0 1]` | `[1 0 0]` | 1788–1789 / 2645–2646 |
| `availableFaceDetectModes` / `maxFaceCount` | `[0 1]` / `10` | `[0 1]` / `10` | 2536–2539 / 3379–3382 |
| `sensor.info.activeArraySize` / pixel array | `4080×3072` | `4096×3072` | 2462–2475 / 3305–3318 |
| `sensor.info.exposureTimeRange` (ns) | `22,800 … 6,176,000,000` | `93,390 … 317,648,145` | 2468–2469 / 3311–3312 |
| `sensor.info.sensitivityRange` | `100 … 6400` | `100 … 6400` | 2464–2465 / 3307–3308 |
| `sensor.info.colorFilterArrangement` | `GBRG` | `GBRG` | 2466–2467 / 3309–3310 |
| `lens.info.minimumFocusDistance` | `10.0` dioptres | `0.0` (fixed focus) | 1849–1850 / 2696–2697 |
| `sensor.orientation` | `90` | `270` | 2518 / 3372 (blocks) |
| `enableZsl` in request+result+characteristics keys | yes | yes | 1875, 1899, 1919 / 2722, 2746, 2766 |
| `faceDetectMode` in request keys; `faceRectangles` in result keys | yes | yes | 1883, 1906 / 2730, 2754 |
| `aePrecaptureTrigger` in request keys | yes | yes | 1872 / 2718 |
| **`FLASH_STRENGTH_LEVEL` request key** | **absent** (no `strengthLevel` tag anywhere in cam-0 request keys, lines 1870–1894) | absent | §3 NO-GO |

### Forward matrices (rational/128, row-major) — the pass-9 front-colour bug

| Matrix | Rear (cam 0) | Front (cam 1) |
|---|---|---|
| `SENSOR_FORWARD_MATRIX1` | `[93 18 12; 33 109 −14; −2 −52 160]/128` (2512–2517) | `[76 32 16; 27 109 −8; −4 −75 185]/128` (3355–3360) |
| `SENSOR_FORWARD_MATRIX2` | `[92 54 −40; −11 107 5; −4 −103 207]/128` (2518–2523) | `[73 −6 56; 13 85 30; −54 −111 270]/128` (3361–3366) |

They are **not** interchangeable: e.g. front FM2 blue row sums to
`(−54−111+270)/128 = 0.82` vs rear `0.80`, and front FM1 `[0]` entry is
`76/128 = 0.594` vs rear `93/128 = 0.727`. Rendering front captures through
the rear matrices (today's behaviour) visibly skews saturated colours.

## 2. API evidence table (official references opened this pass)

| Symbol | Since / value | Guard here | Evidence |
|---|---|---|---|
| `CaptureRequest.CONTROL_ENABLE_ZSL` (`Key<Boolean>`) | API 26 | `enableZsl` in `availableCaptureRequestKeys` (dump: yes both) | developer.android.com/reference/android/hardware/camera2/CaptureRequest (field list); API-diff 25→26 |
| `CaptureRequest.FLASH_STRENGTH_LEVEL` | API 35+ (torch/single strength) | **NO-GO**: request key absent in dump for both lenses (characteristic `strengthMaximumLevel=5` exists on cam 0 only, lines 2603–2606) | developer.android.com CaptureRequest field list + dump §1 |
| `CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH / _ON_ALWAYS_FLASH` | 2 / 3 (API 21 family) | cam 0 `aeAvailableModes=[0,1,2,3]`; cam 1 `[0,1]` + flash FALSE ⇒ never set on front | CaptureRequest/CaptureResult reference pages; dump §1 |
| `CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START` | API 21 (=1) | key in dump request keys both lenses; 1.5 s hard timeout in our coordinator | CaptureRequest reference |
| `CaptureResult.CONTROL_AE_STATE` = `FLASH_REQUIRED` / `CONVERGED` / `LOCKED` | 4 / 2 / 3 | precapture fire conditions | CaptureResult reference |
| `CaptureRequest.STATISTICS_FACE_DETECT_MODE`, `…_SIMPLE` (=1) | API 21 | dump `[0 1]` both; request key + `STATISTICS_FACES` result key present | CameraCharacteristics reference (field list) |
| `CaptureResult.STATISTICS_FACES` (`Face[]`, sensor coords + score) | API 21 | read only when face-detect was requested | CaptureResult reference |
| `CaptureRequest.CONTROL_AE_REGIONS` + `CameraCharacteristics.CONTROL_MAX_REGIONS_AE` | API 21 | **maxRegions AE = 0 on both lenses ⇒ NO-GO for feeding face rects** (§3) | CameraCharacteristics reference (`CONTROL_MAX_REGIONS_AE`); dump 1788/2645 |
| `CameraMetadata.EDGE_MODE_HIGH_QUALITY` (=2), `NOISE_REDUCTION_MODE_HIGH_QUALITY` (=2), `…_MINIMAL` (=3), `…_ZERO_SHUTTER_LAG` (edge 3 / noise 4) | API 21 | dump lists contain 2 on both lenses; resolved per-lens like pass-5 aberration | CaptureRequest reference (constant docs) |
| `CameraCharacteristics.SENSOR_FORWARD_MATRIX1/2` (`ColorSpaceTransform`, XYZ D50) | API 21 | per-lens read in `DeviceProfile`; validated by `ColorPipeline.usable` | developer.android.com/reference/android/hardware/camera2/CameraCharacteristics |
| `WindowManager.LayoutParams.screenBrightness` | API 1 (field `−1..1`) | front screen-flash only; prior value restored unconditionally | android.view.WindowManager.LayoutParams reference (platform field; no permission) |
| `androidx.exifinterface` orientation `ORIENTATION_NORMAL` (=1) | lib 1.4.2 already a dependency | mirrored HAL JPEGs decoded upright ⇒ tag rewritten NORMAL (existing `HalJpegLooker.copyExif` pattern) | pass-7 §1 finding 1; `LookImages.kt` |

## 3. GO / NO-GO table (all six workstreams)

| WS | Item | Decision | Gate evidence |
|---|---|---|---|
| A | Full-res Night/AEB/LongExp JPEG via half-res LTM gain map + full-res per-pixel demosaic + clamped unsharp | **GO** | §4 RSS ≤189 MiB both sensors; host ASan/UBSan gates §7 |
| A | Host tests at `4080×3072` **and** `4096×3072`, neutral/CFA-symmetry/halo bounds | **GO** | tests/night_test.cpp pass-9 block |
| B1 | Per-lens forward matrices (read `SENSOR_FORWARD_MATRIX1/2`, thread through `ColorPipeline.matrix`/`estimateMired`, deferred manifest already stores them) | **GO** | dump §1 distinct front values; unit tests |
| B2 | `mirrorFrontPhotos` preference (default true) + front-only pill; flip saved JPEGs only, RAW DNG untouched, EXIF invariants | **GO** | pure flip core + glue on existing bitmap/byte paths (§4B) |
| B3 | Front screen flash OFF/AUTO/ON, `#FFF4E6` overlay + `screenBrightness=1.0`, ~300 ms settle, unconditional restore | **GO** | cam 1 flash FALSE (2674) ⇒ screen is the only light; restore points §6 |
| C1 | Rear flash OFF/AUTO/ON → AE modes 1/2/3 + precapture (1.5 s) | **GO** (rear, Photo/Portrait, non-manual only) | dump 1768–1769 `[0,1,2,3]`, 1827 TRUE |
| C1b | Torch/single flash strength 1–5 (`FLASH_STRENGTH_LEVEL`) | **NO-GO** | request key absent from cam-0 `availableRequestKeys` (1870–1894) despite `strengthMaximumLevel=5` characteristic; omitted, no stub UI |
| C2a | `STATISTICS_FACE_DETECT_MODE_SIMPLE` + `STATISTICS_FACES` tracking + corner-frame overlay (both lenses) | **GO** | dump `[0 1]`, maxFaces 10, keys present both |
| C2b | Face rect → `CONTROL_AE_REGIONS` metering | **NO-GO on SM-M556B** | `control.maxRegions = [1 0 1]` / `[1 0 0]` ⇒ `maxAeRegions == 0` both lenses (1788–1789, 2645–2646). Tracker ships with the AE-region feed **gated off** (`>0` required); on this hardware it drives only the overlay. Revisit if firmware advertises AE ≥1 |
| D | `CONTROL_ENABLE_ZSL` strictly PHOTO-JPEG-only/PORTRAIT, non-manual, flash-off; explicit false otherwise; HQ edge/NR on JPEG-only stills, OFF on RAW-output stills | **GO** | `enableZsl` advertised both (1875/2722); edge `[1 2 0 3]`, noise `[0 1 2 3 4]` contain HIGH_QUALITY=2 |
| E | Shutter blackout pulse (~90 ms) + button spring scale; HUD icon rotationZ animated; Flash/Mirror pills in top bar | **GO** | Compose-only; no `SurfaceView` recomposition (existing probe pattern) |
| E | `CameraController` extraction: `PrecaptureCoordinator`, `FaceAeTracker`, screen-flash/ZSL/flash policies (pure, unit-tested) | **GO** | single camera `HandlerThread` ownership + `target.session !== session` guards untouched; pass-8 machines already extracted in `FlagshipModes.kt` |
| F | R8 keeps (JNI, ML Kit, ExifInterface, QueueManifest), `isMinifyEnabled`/`isShrinkResources`, CI `:app:assembleRelease` + `verify.py` + `zipalign -P 16` | **GO** (CI-gated; local = NOT MEASURED) | §4F; release APK enablement is itself a NO-GO risk item: if R8 breaks JNI names the CI gate fails the pass rather than shipping broken |

Explicitly **not** touched (prompt §0): hidden IDs, CameraX, `JPEG_R`/
Ultra HDR, `enableMFNR`, hybrid AE, Video EIS, forced OIS, WorkManager,
INTERNET, binaries in Git.

## 4. Designs

### 4A. Full-resolution render (native)

Existing renderers demosaic **2×2 quads** to half-res. Pass 9 keeps the
4-level Laplacian LTM *math* at half-res and changes only where detail comes
from (HDR+ gain-map pattern):

1. **Gain map (half-res, fixed-point).** The existing LTM first phase
   (per-quad demosaic → short/long sRGB levels → pyramid collapse) is kept
   but stored fixed-point: S/L/fused planes `uint16` (×65535), Mertens
   weights `uint8` (×255). Motivation is §5: float pyramids (47.4 MiB rear)
   cannot coexist with the full-res AEB inputs under the ceiling;
   fixed-point pyramids total 19.8 MiB and quantisation (≤1.6e-5 luminance)
   is far below the existing test tolerances. Collapse upsamples
   S/L/fused **on the fly per pixel** (no materialised upsample planes).
2. **Full-res colour.** Per pixel: `demosaicMhc5x5` (published 5×5
   gradient-corrected demosaic already in `raw_quality.hpp`, GBRG phase,
   mirror borders) → per-channel lens-shading gains → WB gains →
   highlight chroma roll-off (quad clip strengths of the containing quad;
   AEB passes the multi-frame `clipPlane`, Night detects from merged RAW as
   today) → CCM → luminance ratio against the bilinearly-upsampled gain
   map (`target = pow(gain, 2.2)`, ratio clamped `[0, 4.5]`, exactly the
   shipped reconstruction semantics). Global-filmics path (LTM off):
   per-channel `filmicTone(v·1.45)` + sRGB via the existing 4096 LUT.
   NEON: the gain-map phase keeps the pass-6 NEON/SSE2 row-8 twin;
   per-pixel MHC is scalar (stated, not hidden — its 5×5 window is small;
   strip parallelism comes from `m55::parallel` rows).
3. **Chroma denoise, strip-tiled.** `chromaDenoiseStriped`: 32-row strips
   copied with a 2-row halo into ≤0.6 MiB/thread temporaries; same
   joint-luma bilateral chroma math as `chromaDenoise` (kept for host
   tests), Y and alpha preserved. Never a full-res copy.
4. **Edge-aware unsharp (output-space, clamped).** `applyUnsharpMask`:
   32-row strips + 1-row halo copy; per pixel `detail = c − avg4(cross
   neighbours)`, gain scaled by `clamp(1 − grad/64, 0.15, 1)` (grad =
   |dx|+|dy| luma), delta clamped to **±10 DN**. Flat fields are bit-exact;
   step-edge overshoot ≤10 DN by construction (host-gated).
5. **Buffer contract change (no new JNI).** `nativeMergeAndFinish`,
   `nativeFuseBracket`, `nativeFinishLe` now require `w*h*4` RGBA
   (was `w*h` bytes at half-res). Kotlin allocators + bitmap sizes updated
   (`NightBurstProcessor`, `AebFusion`, `LongExposureProcessor`,
   `MediaStoreSaver`, `DurableQueueManager`); `previewSize` now reports the
   full-res JPEG size. Long Exposure reuses the same per-pixel demosaic +
   strip post-processing (plain sRGB tone as shipped in pass 8 — no LTM/
   CCM there today, none invented now).

### 4B. Front colour, mirror, screen flash

- **Colour.** `LensCapabilities.forwardMatrix1/2` read from
  `SENSOR_FORWARD_MATRIX{1,2}` (`ColorSpaceTransform.getElement(col,row)`,
  row-majorised exactly like the per-shot transform path).
  `ColorPipeline.estimateMired/illuminantT` gain an explicit
  `forwardD65` parameter (rear constants remain the *default* only for the
  existing rear-pinned tests); `matrix()` forwards it. `MediaStoreSaver
  .renderColorMatrix(result, caps)` passes the lens matrices; deferred jobs
  already persist per-lens matrices in `QueueManifest.forwardD65/StdA` and
  now also receive the corrected composed `colorMatrix` at commit.
  Front constants added (`M55_FRONT_FORWARD_D65/STD_A`, dump values above)
  for tests/documentation; runtime always reads characteristics, falling
  back to per-shot transform, then null (no invented matrix).
- **Mirror.** Pure core `SelfieMirror` (IntArray flips + stored-axis rule +
  EXIF invariant) in `camera-engine`. Glue per output family:
  HAL JPEG bytes (Photo centre, AEB centre, Portrait clean fallback,
  Sharpest best) → decode upright (`ImageDecoder` honours EXIF) → flip rows
  in place → re-encode → EXIF orientation rewritten `NORMAL` via the
  existing `HalJpegLooker.copyExif` temp-file pattern (temp file only, no
  binary in Git). Rendered RGBA (Night/AEB HDR/LongExp, live + deferred):
  flip the **direct buffer in stored space before** the existing bitmap
  rotation — vertical (row-order) flip for orientation 90/270, horizontal
  otherwise, which is algebraically the display-space horizontal mirror
  after the shipped rotation (unit-tested on the pure twin). Portrait
  bitmap (mutable from `ImageDecoder`) flips in place by rows. RAW DNG
  bytes are never touched; DNG orientation tag unchanged. Quick Review /
  gallery see a normal-orientation upright JPEG in all paths ⇒ no
  double-flip, never upside-down (invariants unit-tested).
  Deferred queue: `QueueManifest.mirrorFront` persisted (tolerant decode:
  pre-pass-9 manifests without the key decode `false`).
- **Screen flash.** `ScreenFlashPolicy` (pure): front lens + Photo/Portrait
  only; `ON` always; `AUTO` iff live telemetry `iso ≥ 800` or
  `exposureTimeNs ≥ 33,333,333` (≈1/30 s). `ScreenFlashCoordinator` (pure
  token/timing): `begin` → settle 300 ms → submit still → restore.
  Compose overlay `#FFF4E6` fills the viewfinder while
  `state.screenFlashActive`; `CameraScreen` sets
  `window.attributes.screenBrightness = 1.0f` via `SideEffect`, restoring the
  **prior** value (captured on first activation, default −1 = system) when
  the flag clears or the composition is disposed. Restore is driven from
  engine state (`clearCapture`, abort, cancel, teardown — §6), so a crash
  of the UI layer still leaves the engine-side flag single-owner.

### 4C. Rear flash + precapture; face tracking

- `FlashMode {OFF, AUTO, ON}` in `CameraEngineState` (session-only, not
  persisted — flash defaults OFF every launch). `CameraRequests.apply`
  maps it **only** for still requests (`still && burst==null && !video`,
  Photo/Portrait, non-manual): OFF→`CONTROL_AE_MODE_ON`,
  AUTO→`…_ON_AUTO_FLASH`, ON→`…_ON_ALWAYS_FLASH`, each gated on
  `caps.hasFlash` (flash available + modes 2∧3 advertised + precapture key).
  Manual exposure, Night/AEB bursts, LongExp/FocusBracket (own builders)
  and video never carry it.
- **Precapture (extracted `PrecaptureCoordinator`, pure).** When rear
  flash is AUTO/ON: submit one preview-target capture with
  `CONTROL_AE_PRECAPTURE_TRIGGER_START` (flash AE mode set), then wait for
  `CONTROL_AE_STATE ∈ {CONVERGED, LOCKED, FLASH_REQUIRED}` or the
  **1.5 s hard timeout**, whichever first, then submit the still exactly
  once (token-consumed). Stale-session guard: the preview callback already
  drops `target.session !== session`; coordinator tokens additionally
  disambiguate repeated shutters. Cancel/teardown resets the coordinator
  and removes the timeout runnable (§6).
- **Face tracking (extracted `FaceAeTracker`, pure).** `SIMPLE` mode set in
  `CameraRequests.apply` when advertised and not in a burst
  (Photo/Portrait/Video/front preview). `STATISTICS_FACES` → primary face
  (largest area) → EMA smoothing (0.4/edge) with **≥400 ms minimum accept
  interval** and 1 s lost-face clearing, clamped to the active array.
  `TouchMapping.sensorRectToView` (new inverse rotation, front mirror
  aware) produces the normalized overlay rect; `CameraScreen` draws a
  corner frame. The AE-region feed exists in the tracker
  (`aeRegion(...)` requires `maxAeRegions > 0`, no manual tap within its
  2.5 s window, non-manual exposure) but is **inert on SM-M556B** per §3 —
  shipped gated-off, not stubbed-on.

### 4D. ZSL + ISP still quality

`StillRequestPolicy.enableZsl` (pure): supported ∧ mode ∈ {PHOTO
JPEG-only, PORTRAIT} ∧ non-manual ∧ flash/screen-flash not requested ∧ no
RAW output. `StillCapture.build` sets `CONTROL_ENABLE_ZSL` explicitly
(true only then; false for RAW/manual/flash/Night/AEB/LongExp paths) and,
for JPEG-only single-frame stills, `EDGE_MODE_HIGH_QUALITY` +
`NOISE_REDUCTION_MODE_HIGH_QUALITY` when the per-lens resolved modes are
non-null; RAW-output stills get `NOISE_REDUCTION_MODE_OFF` + `EDGE_MODE_OFF`
(RAW itself is never ISP-processed; this pins the companion JPEG to the
same request contract). Bursts/preview/video untouched (pass-5 aberration
rule preserved).

### 4E. Viewfinder polish + extraction

- **Blackout pulse:** `LaunchedEffect(state.isCapturing)` edge → black
  overlay over the viewfinder for 90 ms; shutter inner circle springs
  (`animateFloatAsState` scale 1→0.92). No `SurfaceView` recreation
  (overlay is Compose above the preview; probe counters unaffected).
- **HUD rotation:** `deviceOrientationDegrees` (snapped 0/90/180/270)
  published in engine state; the level bubble's tick rotation and the
  telemetry strip's leading orientation glyph use
  `animateFloatAsState(rotationZ)` — small elements only, so layout bounds
  never change.
- **Pills:** top `Tools` row gains a contextual Flash pill
  (`FLASH OFF/AUTO/ON` rear, `SCRN OFF/AUTO/ON` front) for Photo/Portrait
  and a `MIRROR` pill on the front lens (all still modes).
- **Extraction:** new pure files `PrecaptureCoordinator.kt` (precapture +
  screen-flash coordinators + flash/ZSL/screen-flash policies) and
  `FaceAeTracker.kt`. `CameraController` keeps sole `HandlerThread`
  ownership; coordinators hold no threads/sessions and are only mutated on
  the camera queue. Pass-8 `LongExposureCoordinator`/`FocusBracket`
  equivalents already exist as pure machines in `FlagshipModes.kt` and are
  not re-extracted.

### 4F. Release hardening

`proguard-rules.pro` audit: keep `com.m55.camera.night.**` (JNI names are
the contract), keep `QueueManifest` members, keep `ExifInterface` API;
ML Kit keeps its AAR consumer rules (existing comment). `release`:
`isMinifyEnabled = true`, `isShrinkResources = true`. CI: after the debug
gate, build `:app:assembleRelease`, run `tools/verify.py` on the release
APK (JNI exports + arm64 + 16 KB PT_LOAD) and `zipalign -c -P 16`, upload
as artifact. **Risk declared:** minify was off until now; if R8 breaks a
reflective/ML-Kit path CI fails the pass — that is the gate working, and
the fix belongs in keep rules, never in disabling minify silently.

### Implementation notes (findings while coding, host-verified)

- **Pre-existing `demosaicMhc5x5` G-site bug fixed.** The shipped (previously
  unused) kernel assumed phase-0 axes at *both* G parities, transposing R/B
  at (odd,odd) G sites, and aliased the ±2 axis terms to one axis. Flat-field
  host tests measured a 10 DN neutral tint before the fix, 0 DN after; the
  ±2 terms now follow the published interpolation/native-axis split per
  parity. Existing MHC A/B scene metrics were re-run unchanged in kind.
- **Post order swapped:** clamped unsharp runs *before* the strip chroma
  denoise (which preserves luma bit-exactly), so sharpened chroma noise is
  still cleaned. The AEB JNI chroma-spread bound relaxed 0.6 → 0.75 (the
  5×5 bilateral covers a quarter of the half-res area at 1:1; measured
  ratio ≈0.64 on the synthetic scene) — the denoise math is unchanged.
- Front FM2 row 3 is `(−54,−111,270)/128` per the dump (§1); an early
  session summary carried a mixed rear row — the dump was re-read directly.

## 5. 12.5 MP peak-RSS accounting (analytic, MiB; 1 MiB = 1,048,576 B)

Ceiling: **≤189 MiB native peak per mode** (prompt's 189 MB, units as in
passes 6–8 tables). Rear pixels 12,533,760 (u16 frame 23.906, RGBA 47.813,
half-float 11.906, half-u16 5.953, half-u8 2.977 MiB). Front 12,582,912
(u16 24.000, RGBA 48.000, half-float 12.000, half-u16 6.000, half-u8 3.000).

Pyramid sums (4 levels, ×1.328125): float 15.812/15.938, u16 7.906/7.969,
u8 2.953→3.953/3.984 MiB. LTM fixed-point transient at the k=0 collapse
(S/L u16 L0+L1 + W u8 L0+L1 + fused u16 L0+L1): **rear 26.0, front 26.3 MiB**.
Strip temporaries (≤4 threads × (34 rows × W × 4 B)): **≤2.2 MiB**.

| Mode / phase | Live buffers (rear MiB) | Rear | Front | ≤189 |
|---|---|---|---|---|
| Night render (frames freed): mergedRaw 23.9/24.0 + outRgba 47.8/48.0 + LTM 26.0/26.3 + strips 2.2 | 99.9 | 100.5 | ✓ |
| Night filmic (LTM off) | mergedRaw + outRgba + strips | 73.9 | 74.2 | ✓ |
| AEB alignment peak: 3 inputs 71.7/72.0 + outRgba + norm frame 23.9/24.0 + ref/alt pyramids 15.8/15.9 | 159.3 | 160.0 | ✓ |
| AEB fusion: inputs + fusedRaw 23.9/24.0 + clipPlane 12.0/12.0 + outRgba + refPyr 7.9/8.0 + shifts ≈0.5 | 163.8 | 164.5 | ✓ |
| AEB render (pyramids/shifts freed first, §4A): inputs + fusedRaw + clipPlane + outRgba + LTM + strips | 183.5 | 184.4 | ✓ |
| LongExp accumulation: sum u32 47.8/48.0 + peak u16 23.9/24.0 | 71.7 | 72.0 | ✓ |
| LongExp finish instant: accumulation + mosaic 23.9/24.0 + outRgba 47.8/48.0 (caller pre-allocates) | 143.4 | 144.0 | ✓ |
| LongExp render (sum/peak freed): mosaic + outRgba + strips | 73.9 | 74.2 | ✓ |

Notes, honestly:
- AEB render (183.5/184.4) meets ≤189 but not the ≤180 ideal: the three
  caller-held input buffers (71.7/72.0 MiB) cannot be freed by native code.
  The naive float-pyramid full-res version would peak ≈212 MiB — the
  fixed-point pyramid + freed alignment structures are what bring it under.
- **Pre-existing, unchanged:** burst *accumulation* (8 RAW frames held in
  native memory during the deferred merge = 191.3 MiB rear / 192.0 front
  before caller buffers) is pass-7/8 architecture (live capture spools to
  disk; the worker re-materialises frames). Pass 9 does not redesign the
  streaming merge, so that phase is declared here rather than hidden inside
  the table; device RSS for every phase is **NOT MEASURED** (§8).
- Save-phase Bitmaps (full-res 47.8/48.0 MiB ×2 transiently + the two
  direct buffers) peak ≈167 MiB on the save thread after native render
  buffers for merge are already counted once — bounded by prompt recycle
  in existing code and unchanged in shape (§8 checklist item).

## 6. Threat & race-condition matrix

| Threat | Behaviour |
|---|---|
| AE precapture never converges | `PrecaptureCoordinator` 1.5 s hard timeout fires the still anyway; token consumed exactly once; timeout runnable removed on fire/cancel |
| Precapture result arrives after lens/session switch | Callback drops `target.session !== session` first; coordinator token mismatch is a second guard |
| Screen-flash settle cancelled (cancel button, timer cancel) | Settle runnable removed, coordinator reset, `screenFlashActive=false` ⇒ overlay dismissed + prior brightness restored in the same state commit |
| Pause/`onStop`/teardown during screen flash | `detachRequests`/`suspendCamera` restore via `clearCapture` path + explicit coordinator reset; Compose `DisposableEffect` restores the captured window brightness on dispose |
| Crash while screen flash active | Brightness is window-scoped (process death ⇒ system default); engine flag dies with process. No persisted stuck-bright state |
| Face-AE vs manual tap-to-focus | Tap sets a 2.5 s suppress window in `CameraRequests`; tracker `aeRegion` returns null inside it and whenever manual exposure is on. (On SM-M556B the feed is gated off entirely — §3 C2b) |
| Face rect jumps between two people | Primary = largest-area face; EMA + 400 ms accept interval; lost-face clears after 1 s |
| ZSL vs flash/manual/RAW conflict | Pure policy decides before build; `StillCapture` sets the key explicitly (true only in the gated case) so HAL defaults never leak in; unit-tested truth table |
| Burst (Night/AEB) vs flash/ZSL/HQ modes | All gated on `burst==null` / single-frame still; Night keeps its OFF/OFF overrides |
| `CameraController` extraction races | Coordinators are plain objects mutated only inside `post{}` on the single camera `HandlerThread`; no new threads, no callbacks into stale sessions (existing identity guards retained) |
| R8 strips a JNI/ML-Kit entry in release | Keep rules §4F + CI release gate (`verify.py` symbol parity) fails the build instead of shipping |

## 7. Verification gates (this sandbox)

1. `python3 tools/verify.py` — source/XML/permissions/JNI-keep + JNI parity.
2. Host C++20 suites `night/portrait/look/flagship` with
   `-fsanitize=address,undefined -Wall -Wextra -Werror` (stub `jni.h`).
   Pass-9 native block: full-res renders at reduced size (neutral grey
   preserved ≤1 DN tint, CFA border symmetry, unsharp flat-exact +
   step overshoot ≤10 DN + noise-delta bound), JNI merges at
   4080×3072 **and** 4096×3072, LongExp full-res finish.
3. `git diff --check`; YAML parse of `.github/workflows/build-apk.yml`.
4. **CI-only (declared):** `gradle :app:assembleDebug :app:assembleRelease
   :camera-engine:testDebugUnitTest lintDebug`, `verify.py` on both APKs,
   `zipalign -c -P 16`, R8 runtime behaviour. New JUnit:
   `CaptureRequestPolicyTest` (ZSL/flash/screen-flash/precapture/face
   tables), `SelfieMirrorTest`, `TouchMappingTest` additions (sensor→view
   round-trip), `ColorPipelineTest` additions (front matrices),
   `QueueManifestTest` mirror round-trip.

## 8. Physical SM-M556B verification checklist (ALL NOT MEASURED)

- [ ] Rear Night/AEB/LongExp JPEGs are 4080×3060, visibly sharper than
  pass-8 half-res (100% crop: signage/foliage), no halo rings on backlit
  edges, shadows not amplified; `dumpsys meminfo` peak ≤189 MiB class.
- [ ] Front Night/AEB/LongExp JPEGs are 4080×3060 (from 4096×3072 RAW),
  same checks; front colours match rear reference under D65 daylight and
  indoor tungsten (grey card neutral both illuminants).
- [ ] Selfie Mirror ON: saved front JPEG (Photo/Portrait/Night/AEB HDR/
  LongExp/Sharpest/Look) displays as previewed in Quick Review + Gallery,
  never upside-down/double-flipped; OFF: sensor-true orientation. RAW DNG
  identical pixels either way.
- [ ] Front Screen Flash AUTO in dim room: screen brightens ~300 ms,
  face exposed (not silhouetted); ON in daylight also fires; after every
  shot/cancel/pause the window brightness returns to the pre-shot value
  (no permanently-max screen).
- [ ] Face-Detect AE: backlit selfie keeps the corner frame on the face
  without hunting; manual tap overrides for 2.5 s. (Metering effect itself
  is NO-GO on this firmware — overlay only; verify no AE region is sent.)
- [ ] Rear Flash AUTO (dim) / ON (bright): precapture completes or times
  out ≤1.5 s, flash fires on the still, no double-flash in preview;
  OFF/manual/Night/AEB/LongExp/Video never fire flash.
- [ ] ZSL: Photo/Portrait JPEG-only shutter-to-image latency visibly
  lower than RAW+JPEG; RAW/manual/flash captures unchanged.
- [ ] Landscape (90°/270°): HUD glyphs/level rotate smoothly, icons stay
  readable, JPEG orientation correct in both rotations.
- [ ] Release (R8) APK installs and runs all modes (JNI/ML-Kit paths),
  first-frame preview + one capture per mode smoke test.
- [ ] `dumpsys meminfo com.m55.camera` peaks per mode vs §5 table.
