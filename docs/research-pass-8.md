# Pass-8 research & design — SM-M556B "Flagship Modes"

Status: design truth for pass 8, written **before** production code (same
discipline as `docs/research-pass-3/4/5/6/7.md`). This pass adds four gated
features in prompt order — (A) Long Exposure (Silk Water / Light Trails),
(B) Focus Bracketing, (C) Focus Stacking, (D) "Sharpest" burst picker —
each only if its host gates pass; a failed GO item is removed, never shipped
as a stub.

## 0. Sandbox honesty (read first)

This sandbox has **no JDK, no Android SDK, no Gradle** (`java`/`gradle`/
`javap`/`sdkmanager` absent), although CI (`.github/workflows/build-apk.yml`)
installs JDK 17 / Gradle 8.13 / SDK 36 / NDK 27 directly. Therefore:

- The §3 `javap`/`api-versions.xml` evidence could **not** be produced
  locally. Every new symbol below is instead evidenced by (i) an official
  Android Developers reference page actually opened in this pass, (ii) the
  `report_full_redacted.txt` device dump (which lists the key as an
  available request/result/characteristic key on camera 0), and/or (iii)
  existing shipped code in this repo that already compiles against SDK 36
  in CI using the same symbol family. Anything not pinned that way is
  marked **UNVERIFIED** and gated at runtime. CI compilation is the
  javap-equivalent proof for compile-time existence; this is stated here
  rather than claimed.
- Host C++ tests and `tools/verify.py` run locally (g++ present). Kotlin/JVM
  unit tests and the Gradle/APK gates run in CI on this branch's PR.
- Nothing on-device is claimed. Every device behaviour is **NOT MEASURED**
  (§10 checklist).

## 1. Repo findings (paths)

### 1.1 Pass 7 is merged — proceeding

`main` = `add654e` (merge of PR #8). Present and used by this pass:
durable queue (`camera-engine/.../DurableQueueManager.kt`,
`QueueManifest.kt`, `SpoolStore.kt` — atomic `manifest.json.tmp`→fsync→
rename commit protocol, `MAX_PENDING = 2`, 500 MB disk gate, 3-attempt cap,
`RecoveryPlanner`), `HeavyWorkGate` (fair 1-permit semaphore,
`HeavyWorkGate.kt`), `HapticEngine`/`AndroidHapticEngine`
(`Haptics.kt`, pass-7 shutter tiers), looks (`Looks.kt`, `LookImages.kt`,
native `look_lut.hpp`), arc dials (`app/.../ui/ArcDial.kt`), Quick Review
(`app/.../ui/QuickReview.kt`, MediaStore query over `Pictures/M55Camera/`).
No missing pass-7 work; proceeding.

### 1.2 Reader/session ownership — the constraints pass 8 inherits

- `camera-engine/.../SessionOutputs.kt` owns one `CameraCaptureSession`
  plus `ImageReader`s for JPEG (4080×3060), RAW_SENSOR (4080×3072 rear /
  4096×3072 front) and an optional YUV analysis stream, **maxImages = 3**
  each, all callbacks on the single camera `HandlerThread`.
  `CameraController` is the only serialized owner; stale callbacks are
  identity-checked (`target.session !== session`).
- Session configuration: `SessionConfiguration.SESSION_REGULAR` with
  `OutputConfiguration`s for preview+JPEG+RAW (+analysis) — the shipped
  combination for still modes. The dump advertises, for camera 0,
  JPEG 4080×3060 (format 33), RAW_SENSOR 4080×3072 (format 37) as OUTPUT,
  `android.request.maxNumOutputStreams = [1 3 2]`. Whether a given
  combination configures is only known at `onConfigured` time; the
  existing `configurationFailed` fallback (drop analysis, then error)
  stays untouched. Long Exposure (A) therefore reuses the **existing**
  still session and its RAW reader — no new stream set is introduced.
- `CameraController.imageAvailable` acquires exactly one image
  (`acquireNextImage` for stills, `acquireLatestImage` for analysis),
  processes it inside `Image.use`, and the image is closed before the
  callback returns. Pass 8 keeps this rule: accumulate one RAW `Image`,
  close it, continue. Requests in flight ≤ maxImages (3) because the
  repeating request is the only producer and accumulation is synchronous
  on the camera thread.
- Minimum RAW frame duration: the dump's
  `android.scaler.availableMinFrameDurations` flat arrays give, for
  format 37 (RAW_SENSOR), camera 0 4080×3072 → **33,288,948 ns**,
  camera 1 4096×3072 → **33,322,225 ns**. `StreamConfigurationMap
  .getOutputMinFrameDuration(int, Size)` is already used in this repo
  (`VideoProfiles.kt`) against SDK 36; pass 8 reads the RAW value the
  same way at runtime and never hard-codes it (dump values are recorded
  here as evidence, the runtime value wins).
- Still capture today: `StillCapture.kt` builds request lists,
  `FramePairer` joins result+JPEG+RAW by **sensor timestamp**,
  `CaptureMemoryLane` serializes large stills, `MediaStoreSaver` saves via
  `PendingMedia` (IS_PENDING → publish all-or-nothing), Night frames spool
  to disk (pass 7) or into native memory (legacy path), AEB phase-1 DNGs
  are written in-process with `DngCreator(characteristics, result)`.
  Pass 8 B/D captures follow the same pairing/spool discipline; A never
  queues RAW frames in the heap (native accumulator only).

### 1.3 Sensor values recorded for camera 0 (dump lines)

From `report_full_redacted.txt` camera-0 static block (lines 1754–2609):

| Quantity | Value | Dump evidence |
|---|---|---|
| `LENS_INFO_MINIMUM_FOCUS_DISTANCE` | **10.0** dioptres (= 0.10 m close limit) | line 1849–1850 |
| `LENS_INFO_FOCUS_DISTANCE_CALIBRATION` | **APPROXIMATE** | line 1853–1854 |
| `SENSOR_INFO_EXPOSURE_TIME_RANGE` | **22,800 … 6,176,000,000 ns** | line 2468–2469 |
| `SENSOR_INFO_MAX_FRAME_DURATION` | 6,176,153,600 ns | line 2470–2471 |
| `SENSOR_INFO_PHYSICAL_SIZE` | 7.8336 × 5.89824 mm | line 2472–2473 |
| `SENSOR_INFO_PIXEL_ARRAY_SIZE` | 4080 × 3072 | line 2474–2475 |
| `SENSOR_INFO_WHITE_LEVEL` | **1023** | line 2476–2477 |
| `SENSOR_BLACK_LEVEL_PATTERN` | **[64, 64, 64, 64]** | line 2524–2525 |
| `SENSOR_INFO_COLOR_FILTER_ARRANGEMENT` | **GBRG** | line 2466–2467 |
| `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` | [5.54] mm | line 1843–1844 |
| `LENS_INFO_AVAILABLE_APERTURES` | [1.8] | line 1839–1840 |
| `SENSOR_INFO_SENSITIVITY_RANGE` | 100 … 6400 | line 2464–2465 |
| RAW min frame duration (37, 4080×3072) | **33,288,948 ns** | lines 2378–2379 |
| Capabilities | RAW, MANUAL_SENSOR, MANUAL_POST_PROCESSING, BURST_CAPTURE, … | line 1868 |
| Request keys incl. `LENS_FOCUS_DISTANCE` (524291), `SENSOR_FRAME_DURATION` (917505) | present | lines 1879, 1881 |
| Result keys incl. `LENS_FOCUS_DISTANCE` (524291), `LENS_STATE` (524297), `SENSOR_NOISE_PROFILE` (917523), `SENSOR_DYNAMIC_BLACK_LEVEL` (917532) | present | lines 1903, 1905–1906 |

Camera 1 (for §4A gating): min focus distance **0.0**, calibration
APPROXIMATE, exposure 93,390 … 317,648,145 ns, physical 4.997×3.748 mm,
focal 3.77 mm, f/2.45, white 1023, black [64,64,64,64], CFA GBRG, RAW min
frame duration 33,322,225 ns, capabilities include RAW + MANUAL_SENSOR
(lines 2611–3438). So camera 1 *may* offer Long Exposure (RAW + manual
sensor both present in the dump) but can never offer Focus Bracketing
(min focus = 0, fixed focus).

**No value above is guessed at runtime:** pass 8 reads every one from
`CameraCharacteristics` at open time; a missing key yields `UNKNOWN`
(`null`/0) and the dependent feature is hidden/disabled (§4).

### 1.4 Black/white level, CFA, noise profile, hot pixels — existing code

- Static black/white: `DeviceProfile.kt` (`SENSOR_BLACK_LEVEL_PATTERN`
  offset (0,0) → `blackLevel`, `SENSOR_INFO_WHITE_LEVEL` →
  `whiteLevel`, fallbacks 64/1023). Per-frame dynamic levels +
  `CaptureMetadata.frameCalibration` already pack 4 channel blacks +
  white for the native merge; `SENSOR_DYNAMIC_BLACK_LEVEL/WHITE_LEVEL`
  are in camera 0's result keys.
- CFA: dump-verified **GBRG** on both public IDs (`cfaPattern` in
  `LensCapabilities`); native quad code (`raw_quality.hpp`
  `demosaicQuad`, GBRG phase) assumes it. Pass 8 A/C keep the same phase
  assumption and read the pattern string for DNG writing.
- Noise profile: `CaptureResult.SENSOR_NOISE_PROFILE` (4×(S,O) pairs) is
  flattened by `MediaStoreSaver.noiseProfileDoubles` +
  `CaptureMetadata.noiseProfiles` (NaN = native fallback);
  `m55::noiseVariance(dn, black, range, pair)` in `raw_quality.hpp`
  converts to DN² variance: `max(0.25, (S·x+O)·range²)`,
  `x = clamp((dn−black)/range, 0, 1)`. Pass 8 A reuses exactly this.
- Hot pixels: `m55::suppressHotPixels` (`raw_quality.hpp:509`) is a
  same-CFA (±2) 3×3 median replacement (bright outliers only:
  `> maxNeighbour+48 && > median+96`), exposed via
  `RawCorrections.hotPixels` JNI and used opt-in for ≥1 s Photo DNGs
  (`MediaStoreSaver.kt:88`). It copies the whole frame internally, so
  pass 8 A does **not** call it per accumulated frame (that copy would
  break the §5 memory proof); instead the accumulator applies the same
  thresholds with same-CFA axis neighbours read directly from the input
  plane (no copy), which is the reuse the prompt asks for adapted to the
  streaming constraint.

### 1.5 The RAW finish path and whether it accepts a 16-bit mosaic

- In-process finish (Photo/Night-live): `NightBurstProcessor.mergeAndFinish`
  writes a merged `uint16` mosaic into a caller-owned direct buffer plus a
  half-res RGBA preview; `MediaStoreSaver` then writes the DNG with
  `DngCreator(characteristics, result)` (needs a live
  `TotalCaptureResult`) and the JPEG from the RGBA bitmap (looks applied
  in place). The mosaic is clamped to `[0, whiteLevel]` natively.
- Deferred finish (pass-7 queue): the same mosaic is written by the
  pure-Kotlin `NightDngWriter` from manifest numerics (no live result).
- Answer to the prompt's question: **yes** — both finish paths accept an
  arbitrary 16-bit `width*height*2` mosaic buffer; nothing in
  `DngCreator`/`NightDngWriter`/the half-res renderer assumes the mosaic
  came from a burst merge. Pass 8 A therefore finishes by producing one
  rounded-mean (Silk) or peak-blended (Trails) mosaic and feeding the
  two existing writers (in-process `DngCreator` with the run's first
  result; looks on the JPEG bitmap only, under `HeavyWorkGate`).
- Peak RSS of the existing finish (host-synthetic, passes 5–7):
  Night ≤ 176 MB, AEB ≤ 189 MB, Portrait ≤ 69 MB. Pass 8 ceilings:
  every new mode ≤ **180 MB** native peak; existing ceilings unchanged.

### 1.6 Existing manual focus / alignment code (reused, not reinvented)

- Manual focus: `ManualControlsState.focusDistance` (dioptres, ∞..min)
  → `CameraRequests.apply` sets `CONTROL_AF_MODE_OFF` +
  `LENS_FOCUS_DISTANCE` when `hasAutoFocus`; MF dial (`ArcDial`) +
  focus loupe (`FocusLoupe.kt`, `SCALER_CROP_REGION` while active,
  restored synchronously before every still — `CameraController
  .restoreLoupe()` in `takeStill`). Pass 8 B reuses the dial, the loupe
  restore rule, and the request application; it adds only the
  settle-wait state machine.
- Alignment: Night's coarse-to-fine tile alignment (`night_merger.cpp`
  `alignFrameTiles`, half-res pyramids, sub-pixel quadratic fit) is for
  handheld burst tiles. Pass 8 C needs **global** translation+scale
  (focus breathing) between full JPEGs, estimated coarse-to-fine on
  quarter-res luma — a different estimator, written new in
  `focus_stack.hpp`, but with the same fixed-point resampling discipline
  (same-CFA concerns do not apply: inputs are demosaiced JPEGs).

### 1.7 JNI contract (verify.py)

`tools/verify.py` derives expected JNI symbols from Kotlin `external fun`
declarations in `:night-processor` only, with a fixed type map
(`Int/Long/Float/Boolean/Unit/ByteBuffer/Bitmap/FloatArray`). Pass 8
adds `IntArray → jintArray` to that map (one line) so native results can
return `(width, height, clampedCount)` without packing hacks. All new
JNI lives in package `com.m55.camera.night` (existing keep rule).

## 2. Conflicts prompt ↔ repo (repo wins facts; prompt wins scope)

1. **Caps differ per lens.** The prompt's Silk/Trails "offer camera 1
   only if RAW and manual sensor control are supported" — the dump says
   both hold on camera 1, so Long Exposure is offered on both lenses,
   runtime-gated on the actual characteristic values (not the dump).
2. **"Galileo" style preset semantics.** A 30 s *single-frame* exposure
   would produce exactly one frame, contradicting "stop saves if ≥4
   frames". Presets are therefore **total run durations**; per-frame
   exposure is derived (§5A.2) so a preset normally yields ≈8 frames.
3. **Deferred (post-kill) Long-Exposure DNG.** The accumulator is
   in-memory by design (memory independent of frame count); a kill
   mid-run loses the run — there are no RAW frames on disk to recover.
   This is the correct trade for a tripod mode (the user is present,
   screen on, 2 s timer) and is stated in the UI/report rather than
   disguised as durability. Bracket frames *are* spooled (pass-7
   protocol) because B's frames are small JPEGs and the user may leave.
4. **EXIF orientation for stacked output.** JPEGs are decoded upright by
   `BitmapFactory` (EXIF applied); the fused result is written
   unrotated with orientation NORMAL, same as the existing HAL-JPEG look
   path (`LookImages.kt`).
5. **No JDK/SDK locally** (§0) — prompt gate 3 says "Gradle 8.13 is
   installed directly"; true in CI, false here. Gates are reported as
   CI-run where they cannot run locally. Nothing is marked measured
   that was not.

## 3. API evidence table

No `android.jar` exists in this sandbox (§0), so `javap`/`api-versions.xml`
could not be run. Evidence = official reference pages **opened** in this
pass (CaptureResult, CameraCharacteristics, CaptureRequest on
developer.android.com), the device dump's available-key lists (§1.3), and
shipped repo usage compiled by CI against SDK 36. minSdk is 34, so
anything ≤34 needs no runtime guard; anything newer is guarded.

| Symbol | Since (claimed) | Evidence in this pass | Guard / fallback |
|---|---|---|---|
| `CaptureRequest.SENSOR_FRAME_DURATION` | 21 | CaptureRequest page opened; dump request key 917505 (cam 0); already used in `CameraRequests.kt:150`, `VideoProfiles.kt` | Set only in manual-sensor requests (A/B all set AE off) |
| `CaptureResult.LENS_STATE`, `LENS_STATE_STATIONARY/MOVING/IDLE` | 21 | CaptureResult page opened; dump result key 524297 "state"; **level UNVERIFIED** (page chunk unread) | Runtime: key listed in `availableResultKeys`? If absent → 3-stable-distance rule (§5B); if distance also absent → mode hidden |
| `CaptureResult.LENS_FOCUS_DISTANCE` | 21 | CaptureResult page opened; dump result key 524291; already used `CameraRequests.kt:71` | Same gating |
| `CaptureRequest.LENS_FOCUS_DISTANCE` | 21 | CaptureRequest page opened; dump request key 524291; already used `CameraRequests.kt:161` | Only when key in `availableRequestKeys` |
| `CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION` + `…_UNCALIBRATED/APPROXIMATE/CALIBRATED` | 21 (key) | CameraCharacteristics page opened; dump value APPROXIMATE (both IDs); constant **values** UNVERIFIED locally | Read as `Int?`; `null` → UNCALIBRATED behaviour (relative units only, never metres) |
| `CameraCharacteristics.SCALER_AVAILABLE_MIN_FRAME_DURATIONS` / `StreamConfigurationMap.getOutputMinFrameDuration(format,size)` | 21 | CameraCharacteristics page opened; dump flat arrays (§1.2); already used `VideoProfiles.kt:21` | `null`/0 → frame duration = exposure (HAL clamps); logged |
| `CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE`, `LENS_INFO_AVAILABLE_FOCAL_LENGTHS`, `LENS_INFO_AVAILABLE_APERTURES`, `LENS_INFO_MINIMUM_FOCUS_DISTANCE`, `SENSOR_INFO_EXPOSURE_TIME_RANGE` | 21 | CameraCharacteristics page opened; dump values §1.3; exposure range already read in `DeviceProfile.kt` | Missing focal/aperture/physical size → DoF suggestion hidden (relative steps only) |
| `CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES` (`MANUAL_SENSOR`, `RAW`), `…_REQUEST_KEYS`, `…_RESULT_KEYS` | 21 | CameraCharacteristics page opened; dump lists (§1.3); already used in `DeviceProfile.kt` (`availableCaptureRequestKeys`) | Gates A (per lens) and B (camera 0 only) |
| `PowerManager.THERMAL_STATUS_SEVERE` (value 3) | 29 | `ThermalGuard.kt` already compares `thermalStatus >= THERMAL_STATUS_SEVERE` via `PowerManager` constants from SDK 29+; minSdk 34 | Refuse A start at ≥SEVERE; stop-and-save mid-run (§5A.5) |
| `Sensor.TYPE_GYROSCOPE`, `SensorManager.registerListener` | 1 | `MainActivity` already registers `TYPE_ACCELEROMETER` with the same listener pattern | `null` sensor → movement warning disabled (noted in UI state, never invented) |
| `BitmapFactory.decodeFile` (one frame at a time) | 1 | Already used transitively via `ImageDecoder` in `PortraitCapture`/`LookImages` | Decode failure → that frame skipped; <2 decodable → stack aborted, bracket kept |

Anything else needed by the implementation that is not in this table
would be **UNVERIFIED** and is avoided by construction.

## 4. GO / NO-GO table

| Item | Verdict | Gate (runtime, §1.3 values in brackets) |
|---|---|---|
| A. Long Exposure Silk/Trails | **GO** | Lens has RAW size + `MANUAL_SENSOR` capability + manual keys [both IDs qualify per dump: cam0 RAW 4080×3072, cam1 RAW 4096×3072; exposure range, min frame duration read live]. If `rawSize == null` or manual sensor absent → mode hidden for that lens. |
| B. Focus Bracketing | **GO (camera 0 only)** | Enable iff camera 0 && manual-sensor && `LENS_FOCUS_DISTANCE` ∈ request keys && minFocus > 0 && `LENS_FOCUS_DISTANCE` result key eventually present [dump: 10.0 dioptres, APPROXIMATE, keys present]. `LENS_STATE` absent → 3-stable rule; distance absent at open → hidden. Camera 1: minFocus = 0 → hidden by construction. |
| C. Focus Stacking | **GO** (queued job after B) | Needs ≥3 bracket frames (B produces 3–10); registration residual gate (§5C.3) aborts to bracket-only. Runs under `HeavyWorkGate`; can never overlap Night/AEB/Portrait/Long-Exposure finish. |
| D. Sharpest picker | **GO** (after A–C host gates pass) | Burst of ≤8 JPEGs needs only the existing JPEG reader; scoring is native on reduced luma. No new stream. If host picker test fails → D dropped (§8). |

Out of scope (prompt): LiteRT, MediaPipe, new segmentation model,
DataStore, libyuv, Action Pan, handheld long exposure, handheld focus
stacking. Banned and absent: CameraX, `enableMFNR`/vendor keys,
JPEG_R/Ultra HDR, 60 fps, EIS claims, root, INTERNET permission, new
dependencies, binaries in Git, `./gradlew`.

## 5. Designs

### 5A. Long Exposure — Silk Water & Light Trails

#### 5A.1 Capture state machine

```
IDLE ──shutter(2 s timer default)──▶ RUNNING ──preset elapsed / 64 frames / 30 s──▶ FINISHING ──▶ IDLE
                                      │  ▲                                            ▲
                 thermal ≥SEVERE ─────┘  │ Stop (≥4 frames) ──────────────────────────┘
                 gyro movement ──▶ warn ──┘ Cancel ──▶ discard (native cancel, no save) ──▶ IDLE
                 camera lost / pause ──▶ discard? NO: stop-and-save if ≥4, else discard ──▶ IDLE
```

- Entry checks: `ready`, RAW+manual gates (§4), thermal < SEVERE
  (refuse at ≥SEVERE with error message). Capture lane: Long Exposure
  holds `CaptureMemoryLane` for the run (like a still), so no other
  still/burst can start; heavy *finish* work additionally takes
  `HeavyWorkGate` on the save thread — it can never overlap
  Night/AEB/Portrait processing (checklist item: "requested while Night
  is running: waits, no overlap" — the shutter is refused while
  `CaptureMemoryLane.busy`, and finish serializes on the gate).
- Requests: one repeating request built once per run —
  `CONTROL_AE_MODE_OFF`, fixed `SENSOR_SENSITIVITY`, fixed
  `SENSOR_EXPOSURE_TIME`, `SENSOR_FRAME_DURATION = max(exposure,
  rawMinFrameDuration)`, `CONTROL_AF_MODE_OFF` + fixed
  `LENS_FOCUS_DISTANCE` (current manual focus or last metered focus;
  front lens: AF off only), WB locked (`CONTROL_AWB_LOCK=true` after
  the first result, or manual Kelvin gains when the user set MANUAL —
  same application as `CameraRequests.apply` burst path), targets =
  preview surface + RAW surface only. JPEG reader gets no target during
  the run, so no JPEG frames are produced or queued.
- Per arriving RAW `Image`: verify size, slice plane, hand to native
  `addFrame` (copies + accumulates synchronously), `close()` (via
  `Image.use`). In-flight ≤ 3 (maxImages) by construction: the only
  producer is the repeating request and the consumer is synchronous.
- Results: `SENSOR_TIMESTAMP` per frame; gap log
  `gap[i] = ts[i+1] − ts[i] − exposure[i]` (exposure from the result's
  `SENSOR_EXPOSURE_TIME`). Largest gap shown in debug info (UI state
  `LongExposureState.largestGapNs`). Bright-scene warning text when
  exposure < rawMinFrameDuration (frame pacing dominates → stepped
  result likely).
- Gyroscope: `MainActivity` registers `TYPE_GYROSCOPE` when present;
  the view model forwards a movement flag (rolling mean angular rate
  > 0.35 rad/s sustained 300 ms — pure predicate in
  `LongExposurePolicy`, host-tested) to the controller, which surfaces
  "Phone moved — Stop to save what you have" and keeps Stop available.
  No alignment is attempted (tripod mode).
- Stop: stop repeating request, restore live preview request, finish
  (§5A.4) on the save thread. Cancel: stop, native-cancel, discard.
  Pause/lock-screen: `suspendCamera()` → stop-and-save-if-≥4 (the run
  cannot survive device close; frames accumulated so far are in native
  memory and finishable). **App-survives-lock-screen is NOT MEASURED**
  until the device checklist runs; the behaviour coded is
  stop-and-save, which is the safe subset.
- No haptics/sound during exposure: `CameraViewModel.shutter()` already
  suppresses both while `isCapturing`; the 2 s timer fires the normal
  start click only.

#### 5A.2 Exposure policy (pure, host-tested)

```
Silk:   ISO = isoRange.lower                                  (lowest practical)
        exp = clamp(presetNs / 8, expRange)                   (≈8 frames per preset)
Trails: ISO = user manual ISO if set, else isoRange.lower
        exp = clamp(max(baseExposureNs, presetNs / 8), expRange)
              (longest unclipped exposure we can justify from the last
               metered/manual reading; minimises inter-frame gaps)
requestFrameDuration = max(exp, rawMinFrameDuration)
```

Run end (checked on each accepted frame/result on the camera thread):
`elapsed ≥ presetNs || frames ≥ 64 || elapsed ≥ 30 s` (hard caps,
whichever first). `presetNs ∈ {4, 8, 15, 30} s`.

#### 5A.3 Native accumulator (`long_exposure.hpp`, JNI in `flagship_jni.cpp`)

Per sensel, black-subtracted on ingest (`max(0, raw − black[channel])`,
channel = CFA phase of (x,y)):

- `sum[u32]` — running sum (Silk mean; also Trails mean).
- `peak[u16]` — Trails only; per **2×2 CFA quad**, the quad whose
  black-subtracted quad-sum is largest; all 4 samples copied together
  (hue preserved).
- Hot-pixel suppression before peak selection: same-CFA axis neighbours
  (±2,±2 in the same plane row-pair) from the *input* frame; if
  `v > maxAxis+48 && v > meanAxis+96` then `v = meanAxis` (same
  thresholds as `suppressHotPixels`, streaming form, §1.4). Border
  sensels (no full axis neighbourhood) are taken as-is.
- Noise σ for Trails: from the session `SENSOR_NOISE_PROFILE` via
  `m55::noiseVariance` when valid; otherwise estimated from the first
  two frames: while `count ≤ 2` the accumulator also maintains
  per-channel `Σ(cur − prev)²` (prev = `sum` after frame 1), giving
  `var_channel ≈ Σdiff² / (2·N)` in DN² at the measured signal level.
  σ is evaluated per quad at finish time using the quad's mean signal.
- Trails blend per quad:
  `σq = sqrt(Σch var_ch(mean_ch) + Σch var_ch(mean_ch)/max(1,count))`
  (peak-frame variance + mean variance),
  `w = smoothstep(3σq, 6σq, peakSum − meanSum)`, `smoothstep(a,b,x)` =
  `t=clamp((x−a)/(b−a),0,1); w=t²(3−2t)`,
  `out_ch = round(mean_ch + w·(peak_ch − mean_ch))` per sensel.
  Pure maximum would raise static noise by E[max of N Gaussians] ≈
  σ·Φ⁻¹((N−0.375)/(N+0.25)) ≈ 2.34σ at N=64; the 3σ deadband keeps
  static areas at the mean (host gate: ≤0.25σ lift, §8).
- Silk finish: `out = clamp(round((sum + count/2)/count) + black[ch],
  0, white)` — one rounding, extra precision retained in `sum` until
  here (the "single-frame settings" finish: same black/white/WB/mono
  rendering as a Photo still).
- Finish order: (1) compute mosaic into caller buffer, (2) **free
  `sum` and `peak`**, (3) render half-res RGBA from the mosaic with
  `m55::demosaicQuad` + WB gains + sRGB gamma (same quad demosaic as
  Night preview; no ghost rejection because motion is the subject),
  (4) return frame count. NEON: scalar only in pass 8 (prompt: NEON
  optional; if present it must match scalar exactly — absence is the
  safe choice, stated, not silently slow-claimed).
- Cancellation: `cancel(handle)` frees everything; safe at any frame
  boundary (host test cancels at every frame 0..64).

**Overflow proof.** Max black-subtracted value ≤ white−black ≤
1023−0 = 1023 (10-bit; clamped inputs also ≤ 65535 in the synthetic
worst case). Silk/Trails share the `sum[u32]` path:
worst case per sensel = 64 frames × 1023 = 65,472 ≪ 2³²−1.
Host stress gate uses 64×65535 = 4,194,240 < 2³² (still no overflow;
the clamp to white happens only at finish). Quad sums ≤ 4×1023
(peak) and mean-sum comparisons use `float`/`double` — exact for
values < 2²⁴. `count` is `uint32`, capped at 64 by the run policy and
rejected natively above 64…4096 (defensive bound 4096: 4096×1023 =
4,190,208 ≪ 2³²).

#### 5A.4 Memory (4080×3072 = 12,530,560 sensels; 1 sensel = 2 B packed)

| Buffer | Bytes | MiB |
|---|---|---|
| `sum` u32/sensel | 50,122,240 | 47.80 |
| `peak` u16/sensel (Trails only) | 25,061,120 | 23.90 |
| one input frame (native scratch copy) | 25,061,120 | 23.90 |
| **accumulation peak (Silk)** | 75,183,360 | **71.70** |
| **accumulation peak (Trails)** | 100,244,480 | **95.60** |
| finish: mosaic (caller direct) already counted in Silk path? No — mosaic is a *new* caller buffer 23.90 MiB while sum+peak still live → Trails finish peak = 95.60 + 23.90 (mosaic) + 11.95 (half-RGBA 2040×1536×4) = **131.5 MiB** worst instant, then sum/peak freed before render allocates nothing new (render writes into caller RGBA). | | |

All ≤ 180 MB with headroom for the app baseline; accumulation peak is
independent of frame count (host RSS gate: 8 vs 64 frames within 2 MB,
and ≤110 MiB accumulation per the prompt's bug threshold — 95.6 MiB
plus allocator overhead is the budget the host test enforces).

#### 5A.5 Thermal policy

Reuse `ThermalGuardState`: refuse start at `thermalStatus ≥
THERMAL_STATUS_SEVERE` (or battery ≥43 °C per existing `statusLabel`
HOT rule — the stricter of the two). Mid-run: the existing 5 s thermal
tick calls `stopAndSave("Thermal guard · saving Long Exposure")` when
the threshold is crossed. No frame-count reduction (a tripod run's
cadence is the exposure itself).

### 5B. Focus Bracketing (camera 0 only)

Gate: §4. State: `FocusBracketSettings(count 3..10, nearDioptres,
farDioptres)`; defaults near = minFocusDistance, far = 0 (∞). Steps
evenly spaced in dioptres: `d[i] = far + i·(near−far)/(count−1)`,
captured **far → near** (0 = far, larger = closer per Camera2).

DoF suggestion (only when calibration is APPROXIMATE or CALIBRATED and
focal/aperture/physical size are all present):
pixel pitch `c = physicalWidthₘ / pixelArrayWidth` (metres);
`stepDioptres = 2·N·c / f²` with `f` focal length in metres, `N`
aperture f-number. (Derivation: total DoF at focus distance `D` ≈
`2·N·c·D²/f²`; dioptric spacing `Δ(1/D) ≈ 2·N·c/f²` is distance-
independent to first order — the standard stacking rule.)
With the dump values (f = 5.54 mm, N = 1.8, c = 7.8336 mm/4080 =
1.920 µm): step = 2·1.8·1.920e-6 / (5.54e-3)² ≈ **0.225 dioptres**.
10.0 dioptres of range ÷ 0.225 ≈ 44 steps ≫ 10 → the UI says plainly
"range needs ~44 frames at f/1.8; 10 max — bracket will miss sharp
coverage" (pure function `FocusBracketPolicy.suggestedStep`, tested).
UNCALIBRATED → relative positions only, **metres never displayed**;
even APPROXIMATE displays dioptres (the request unit), and metres are
shown only as `1/dioptres` when calibration ≠ UNCALIBRATED.

Settle machine (pure Kotlin `FocusBracketMachine`, fake-HAL host tests):
per step: issue repeating request with the step's distance →
ignore results whose request tag/sequence predates the step
(stale-result rejection) → settle when **2 consecutive** post-request
results report `LENS_STATE_STATIONARY` **and** reported
`LENS_FOCUS_DISTANCE` within `tol = max(0.02·range, 0.25·step)`
dioptres of target. Missing `LENS_STATE` → require 3 consecutive
results with distance within tol and mutually stable
(|Δ| ≤ tol/2). Missing distance in results → mode disabled at open
(§4 gate). Timeout 1500 ms per step → re-issue once → abort cleanly
keeping captured frames (status message, spool committed as-is).
Then: restore loupe crop (zoom reset to 1× for the still — the prompt's
"reset focus zoom crop before stills"), capture one full-size JPEG
(q100, manual exposure locked as current manual/metered snapshot,
AE/AWb locked, AF off at the step distance), verify the still's own
result distance within tol else recapture once. Log per step:
frames-to-settle + ms (exposed in debug info; starting values, tuned
on device later — checklist).

Spool: each accepted JPEG → `filesDir/brackets/<jobId>/frame<i>.jpg`
via the S40 commit pattern: write frames + `bracket.json` (temps,
fsync), atomic rename to the committed name, fsync dir — mirrors
`SpoolStore.writeManifest`. `CaptureMemoryLane` held for the whole
bracket. Restore: previous `ManualControlsState` (incl. focus + zoom +
loupe) saved at entry and restored on **every** exit path (complete,
abort, cancel, camera loss, pause) — host-tested in the machine's
exit table.

After capture: user chooses **Save bracket** (publish JPEGs to
MediaStore, pass-7 pending-row protocol), **Stack** (§5C queued job),
or **both**. Discarding deletes the spool dir.

### 5C. Focus Stacking (queued job, C++20 native)

Runs as a job on the save thread under `HeavyWorkGate` after B (never
concurrent with Night/AEB/Portrait/Long-Exposure finish). One frame at
a time: Kotlin decodes one JPEG (`BitmapFactory`, EXIF-upright) to
ARGB, copies rows into a reusable native RGBA direct buffer, recycles
the bitmap, *then* hands the buffer to native; native registers,
pyramid-fuses, and releases its per-frame buffers before the next
decode. UI text: **"Tripod and still subjects only."**

Registration (per non-reference frame, reference = middle frame):
keep reference quarter-res luma (1020×765 u8) in native memory.
Estimate `(k, tx, ty)` (isotropic scale about frame centre + translation,
`aligned(p) = sample(cur, c + k·(p−c) + t)`):
coarse level (≈255×191): exhaustive `k ∈ [0.96, 1.04]` step 0.004,
integer `(tx,ty) ∈ [−6,6]²` at that level, SAD on 2×-subsampled pixels;
refine at quarter res: `k ±0.004` step 0.001, `(tx,ty) ±2` then
sub-pixel parabolic on SAD. Fixed-point bilinear resampling
(16.16) into the aligned frame. Residual = mean |ref − aligned|
over the overlap at quarter res; **abort** (save bracket only) if
residual > 24 DN or > 3× the identity-transform residual when the
identity residual is already small (<6 DN) — i.e. registration made it
worse. Host gate: known shift+scale recovered, corner error ≤1 px
(full-res) on synthetic warps; bad registration (random warp beyond
search range) falls back.

Crop: intersection of all frames' full rectangles under their inverse
transforms ≈ shrink by max |t| + scale margin; computed from the
estimated transforms, clamped inside.

Fusion (luma): 6-level Laplacian pyramid in **int16** —
G₀ = luma (u8→i16), Gᵢ₊₁ = ⌊(1 2 1)⊗(1 2 1) downsample⌋ (the repo's
tent filter), Lᵢ = Gᵢ − up(Gᵢ₊₁) with the *same* bilinear upsample in
analysis and synthesis (exact reconstruction with one frame is a host
gate). Only the fused pyramid and the current pyramid live across a
frame. Per coefficient: 3×3 absolute energy of current vs fused;
fused energies computed from a **3-row snapshot ring** of the original
fused level so in-place row updates never bias later comparisons in
the same level. Winner takes the coefficient; coarsest level averages
both. Flat guard: if both energies < noiseEps (8 DN summed abs over
the 3×3 at level 0, scaled per level), keep the fused (reference-biased)
value. Chroma: Cb/Cr at half res, decision sampled from the fused
luma level-1 winner mask, winner's chroma box-smoothed (3×3) before
blending to avoid colour edges. Finish: collapse pyramid
(G₅ → full luma), combine with fused chroma, clamp to [0,255]
counting clamped pixels (debug output), crop, write caller's RGBA.

Reconstruction exactness: with one frame, Lᵢ/G₅ are built and collapsed
with identity winner selection — up/down pair must round-trip exactly
(tent down + bilinear up is *not* invertible in general!): the host
gate therefore uses the *same* upsampler in analysis (building Lᵢ from
Gᵢ₊₁) and synthesis: `Gᵢ = Lᵢ + up(Gᵢ₊₁)` telescopes exactly regardless
of the upsampler, because Lᵢ was defined with it. One-frame exactness
is thus algebraic, not approximate. ✓

Memory (4080×3060 JPEG luma; 1 px = 2 B int16):

| Buffer | MiB |
|---|---|
| fused luma pyramid (G/L levels sum ≈ 4/3 × 12,484,800 × 2 B) | 31.8 |
| current luma pyramid (transient) | 31.8 |
| fused chroma Cb+Cr half-res i16 (2 × 2040×1530 × 2 B) | 11.9 |
| current RGBA frame (caller buffer) + aligned scratch reuse | 47.7 |
| reference quarter luma + masks/ring | ~2 |
| **native peak** | **≈125** (≤180 ✓; prompt prototype 120 MiB with same shape) |

(Host test peak RSS ≤180 MB at 10 frames on synthetic 4080×3060 —
measured without sanitizers; the synthetic host frame is smaller
unless `--full` fixtures are used, §8 states exactly what was run.)

### 5D. Sharpest picker

Capture: burst of ≤8 full-size JPEGs (existing JPEG reader, q97) via
8 tagged requests paired by `FramePairer` (max 8 entries ✓), RAW off.
Frames spool to `filesDir/sharpest/<jobId>/` (pass-7 pending protocol
adapted: files + manifest, atomic commit) — never held as decoded
bitmaps. Scoring (native `sharpnessScore` on reduced luma, ≤1024 px
wide decoded one at a time): variance of the Laplacian,
`score = Var(∇²L) / (mean(L)+16)²`, computed over the whole frame and
over the tap-focus ROI (or centre 50% if no tap), combined
`0.4·full + 0.6·roi` (ROI = 0 when absent). Brightness normalization
makes the ranking exposure-invariant to first order (host gate:
blurred copies rank below the sharp original at 0.25×/1×/4× brightness).
Best frame preselected; **Quick Review** shows the burst's frames with
the best badged first; "Keep selected" publishes chosen frames to
MediaStore, "Delete rest" removes the others; untouched bursts are
auto-deleted after 7 days (checked on ViewModel start, IO thread);
total Sharpest spool capped at 500 MB (oldest-first eviction with the
newest kept). Named **Sharpest**; no smile/eye claims anywhere.

## 6. Equations & integer ranges (summary)

- Accumulator: `sum ≤ 64·1023 = 65,472` (u32 ✓); stress 64·65535 =
  4,194,240 ✓. Quad peak sum ≤ 4·1023 = 4,092 (u16 ✓).
- Trails: `w = smoothstep(3σq, 6σq, peakSum−meanSum) ∈ [0,1]`;
  output rounding `floor(x+0.5)`, clamp [0, white].
- Bracket tolerance: `tol = max(0.02·(near−far), 0.25·step)` dioptres.
- DoF step: `2·N·c/f²` ≈ 0.225 dioptres on cam 0 (§5B) — the honest
  "needs ~44 frames" message comes from this.
- Stacking energies: sums of ≤9 int16 abs values ≤ 9·32767 fits i32;
  pyramid coefficients: Lᵢ ∈ [−255·k, 255·k] bounded by construction
  (G values are averages of u8 luma ∈ [0,255], differences ∈
  [−255,255]) — int16 headroom 100×. Fixed-point resample: coords in
  16.16, products `k·(p−c)` with k∈[0.9,1.1] (guard-clamped search
  [0.96,1.04] plus refine) — i32 safe.
- Sharpest: Laplacian of u8 luma ∈ [−1020,1020]; variance in double;
  score returned as float, finite-checked.

## 7. Cancellation, thermal, failure modes

| Threat | Behaviour |
|---|---|
| A: cancel mid-run | Stop repeating, native cancel (frees sum/peak), preview restored, nothing saved |
| A: stop with <4 frames | Discard + message (prompt rule) |
| A: thermal ≥SEVERE mid-run | Stop-and-save (≥4) else discard; start refused ≥SEVERE |
| A: phone moved | Gyro warning + Stop offered; run continues until user/preset stops it |
| A: camera disconnect / pause | Stop-and-save-if-≥4 else discard; lane released, focus/exposure restored |
| B: lens never settles | 1500 ms → retry once → abort, captured frames kept & committed |
| B: stale results | Sequence/tag check — pre-request results never count toward settle |
| B: wrong still distance | Recapture once; second mismatch → frame dropped, bracket continues, logged |
| B: camera disconnect | Machine exit → previous focus/zoom/loupe restored; spool committed with frames so far |
| C: registration residual too large | Abort stack, bracket-only saved, message says why |
| C: corrupt/undecodable JPEG | Frame skipped; <2 decodable → abort stack, bracket kept |
| C: OOM in native alloc | `catch(...)` → handle freed, bracket kept (worker reports failure, never publishes partial) |
| D: scoring decode failure | Frame scored 0 (never preselected); burst still saves on user choice |
| D: spool >500 MB | Evict oldest bursts (their published copies unaffected) |
| Any: HeavyWorkGate contention | Finish/stack/score serialize on the gate; capture-side lane refuses new stills while a lane is held — no overlap with Night/AEB/Portrait processing |

## 8. Test plan (gate mapping — prompt §6)

- **Host C++ (`tests/flagship_test.cpp`, new)** `-Wall -Wextra -Werror`
  then `-fsanitize=address,undefined`: accumulator exact mean; no
  overflow at 64×65535; odd row strides; RSS(8)≈RSS(64) within 2 MB
  (measured via `/proc/self/status` VmHWM delta in-process, reported);
  cancel at every frame 0..64; Trails hue preservation (moving
  coloured dot), static-noise lift ≤0.25σ vs mean, hot-pixel
  suppression; stacking one-frame exact reconstruction, ≥50% RMSE
  reduction vs best single frame on synthetic aligned set, shift+scale
  recovery ≤1 px at corners, bad-registration fallback, RSS ≤180 MB
  (10-frame synthetic at reduced size + one full-size frame-count
  soak if host RAM allows — exact size stated in §9); picker ranking
  at 3 brightness levels. Existing `night_test`/`portrait_test`/
  `look_test` rerun unchanged (Night/AEB/Portrait no-regression).
- **JUnit (camera-engine)** `FocusBracketMachineTest` with a fake HAL
  (scripted results): slow lens, never settles, missing LENS_STATE,
  stale results, wrong still distance, disconnect; focus-state
  restoration on every exit. `LongExposurePolicyTest`: preset/frame
  math, gap computation, gyro predicate, thermal refusal.
  `SharpestPolicyTest`: 7-day/500 MB eviction decisions.
  `FocusBracketPolicyTest`: spacing, tolerance, DoF suggestion incl.
  the "~44 frames" case, UNCALIBRATED metres suppression.
- **CI**: `tools/verify.py`; host C++ (new + existing); `gradle
  :app:assembleDebug :camera-engine:testDebugUnitTest lintDebug`;
  `zipalign -c -P 16 -v 4`; ELF PT_LOAD ≥0x4000 + JNI export parity
  via verify.py APK check; `git diff` binary/dependency/permission
  audit (§9).
- **Device**: §10 checklist — **NOT MEASURED** in this pass.

## 9. Deviations & NOT MEASURED (declared up front)

- No local javap/Gradle (§0): API evidence is page+dump+CI-compile
  based; Kotlin gates are CI-run. **NOT MEASURED locally.**
- Independent-frame-count RSS is proven on host (x86-64, synthetic) —
  device RSS per mode is **NOT MEASURED**.
- Long-Exposure run does not survive process death (§2.3) — by design.
- Gyro thresholds, settle timeouts/tolerances are starting values to
  tune from device logs (checklist).
- Stacking quality on real JPEGs (registration on textured/blurred
  mixes, halos) is **NOT MEASURED**; host gates use synthetic scenes.
- DNG parity for the optional Long-Exposure DNG uses the same
  `DngCreator` path as Photo (live result) — Lightroom parity is
  **NOT MEASURED** here either.

## 10. SM-M556B device checklist (all blank = NOT MEASURED until run)

See `docs/m55-validation.md` §Pass-8 for the blank checklist (camera-0
values, Silk 4/8/15/30 s, Trails colour/black/gap, stop/cancel/lock,
gyro warning, 5×30 s thermal, settle timings L→R and R→L, brackets of
5 and 10, stack halos/colour, bad-registration fallback, Sharpest on
moving subject, `dumpsys meminfo` peaks, Night-overlap refusal,
regression pass over Night/AEB/Portrait/video).
