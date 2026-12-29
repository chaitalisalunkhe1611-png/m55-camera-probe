# M55 audit, implementation and validation

## Evidence and limits

The supported target is SM-M556B / Android 16, not arbitrary Android hardware. The supplied device report and later public-camera probes take precedence over the archived design specification. Capability research was recorded in `m55-capabilities.md` before feature implementation.

**Android verification passed** for code commit `c4fc8a2`: [GitHub Actions run 48950477541](https://github.com/chaitalisalunkhe1611-png/m55-camera-probe/actions/runs/48950477541). This includes debug APK compilation with the specified toolchain, Camera2 engine JUnit tests, all modules' debug lint, portable native regression tests, source-only/XML/permission checks, exact JNI signature checks, packaged JNI exports, arm64-only ELF checks (including Maven dependencies), 16 KB PT_LOAD alignment, and APK zip alignment. APK: the run's `app-debug-apk` artifact. The workflow name displayed by GitHub may retain its old Phase 2 title until the default branch is updated.

Local checks also passed Kotlin tree-sitter parsing, `git diff --check`, and AddressSanitizer + UndefinedBehaviorSanitizer host tests for the portrait kernel and the actual Night/analyzer JNI implementations with simulated buffer accessors. No binary test products were added to Git. No lint baseline or error suppression was added to bypass the build failure: the volume shutter was moved from the restricted AndroidX dispatch override to public Activity key callbacks.

**Not verified on a physical phone:** capture/preview HAL recovery, playback/audio synchronization, layout and frame pacing, segmentation hair/skin quality, native NEON execution, sustained thermals, end-to-end memory peaks, or the <400 ms portrait latency target. A synthetic full-resolution portable portrait kernel took about 97 ms on this sandbox without sanitizers; this excludes decoding, segmentation and JPEG encoding and is not a phone benchmark. The feature is not certified production-ready by CI alone. A process kill can still interrupt a pending MediaStore transaction; orderly failures roll back rows, but there is no startup orphan-reconciliation service.

## Stability work

| Area | Audit finding / risk addressed | Current mechanism |
|---|---|---|
| Camera opening | Semaphore waiting on the callback queue could deadlock; permit ownership could be lost | Queue-confined `CameraConnection`, generation tickets, no blocking semaphore; open/close watchdogs |
| Lens / surface / session races | Late callbacks could replace newer sessions or attach an old Surface | Owner-tagged Surface callbacks, fixed-size readiness checks, identity checks in device/session/capture callbacks |
| Session teardown | Rebuilding sessions before old outputs drained, incomplete disconnect recovery | Serialized retire/close, `onClosed` drain with timeout, bounded retry and preview watchdog; pause/loss closes the device |
| UI thread | Blocking close waits and joins | Camera HandlerThread and single save executor; no UI-thread join; completed captures may finish after Activity destruction |
| Stream guarantees | RAW/JPEG/preview plus analysis isn't guaranteed in every combination | Optional small YUV analysis, retry without it on session failure; recorder sessions own separate surfaces |
| ImageReader pressure | Held Images or callback exceptions could exhaust buffers | Camera-thread acquisition, `use` closure, bounded `maxImages=3`, latest-image analysis |
| Timestamp pairing | Arrival-order association and missing images could corrupt bursts or leave busy state | Generic bounded timestamp join, indexed tagged results, request-order completion, deadline expiry and failure cleanup |
| Night / AEB failures | Missing/failed frames, cancellation and stale callbacks could strand the shutter | Per-shot identity, abort/timeout/buffer-loss cleanup, stream retirement, native token invalidation |
| JNI memory | Invalid capacity/stride/count, overlapping outputs, invalid native handles or uncaught exceptions | Capacity and overflow checks, handle registry/mutex, exception barriers, checked frame slots, safe parallel worker joining |
| Full-size image heap | Large arrays and unchecked bitmap lifetimes | Direct RAW/JPEG buffers, native frame ownership, software native-pixel bitmaps, explicit recycling; no full-size JVM pixel arrays |
| Preview assist | Plane bounds, mask orientation and per-frame root recomposition | Validated stride/planes, small direct RGBA mask, draw-phase histogram/mask reads, separate telemetry flows |
| Saved files | DNG orientation and partially published rows | Rounded front/rear orientation, EXIF mapping for DNG, pending MediaStore group with rollback; original JPEG copied directly |
| Recorder | Immediate stop, preparation failure, revoked mic, asynchronous errors | One pending PFD/recorder per clip, cleanup on all orderly exits, publish only successful stops; muted recording needs no mic permission |
| Portrait | ML task timeout doesn't cancel bitmap reads | Scaled segmentation input, deferred cleanup while task still running; clean JPEG fallback for failed/no-subject processing |
| Permissions / input | Resume before grant, revoked mic, layout overflow | Explicit permission gates, optional mic opt-in, app-settings recovery, public volume key callbacks, scrollable controls and weighted finder |
| Heat | High-load bursts and UHD recording at high thermal status | Platform listener + battery polling, warning, smaller Night burst, UHD/all-video guards at escalating thresholds |

The thermal thresholds are conservative application policy, not Samsung-certified limits. The audio meter is an approximate digital peak value from `MediaRecorder.maxAmplitude`, not calibrated acoustic dB SPL or a separate audio capture stream.

## How the new modes are connected

- `CameraController` serializes state and surface changes. `CameraRequests` owns public metadata/manual controls. `SessionOutputs` owns ImageReaders and session outputs. `StillCapture` joins results/images before the save worker runs. No still readers share the active recording session.
- `VideoProfiles` intersects regular fixed AE FPS, preview and MediaRecorder stream timings, SDR 8-bit EncoderProfiles and hardware codec size/rate/bitrate capabilities. High-speed tuples are not regular-session evidence. Unproven 60 fps and EIS are not enabled.
- VIDEO/PRO VIDEO start a newly prepared `VideoRecorder`, retire the still/idle session, configure preview + recorder (optional analysis), then start recording only after repeating requests succeed. Stop releases the recording session, recorder surface and PFD and rebuilds preview. Pause excludes the gap from the timer. Changing mode/lens/quality while active is blocked.
- PRO VIDEO uses manual ISO/shutter/focus/WB in live record requests. Exposure is capped to the frame interval. 180° shortcuts derive from the selected FPS. Three bitrate multipliers are clamped to hardware limits. Front focus is fixed, not simulated.
- PORTRAIT requests JPEG without a RAW burst. The save executor decodes upright sRGB software pixels, supplies a longest-side-512 bitmap to bundled Maven Selfie Segmentation, copies its soft confidence matte into a native-order direct buffer, and runs JNI bokeh. The native filter uses quarter-resolution background discs, variable blur radius, feathering and guided compositing. Aperture affects the next capture, not a live bokeh preview. It is people segmentation, not general-object depth estimation. Missing/failed segmentation saves the clean JPEG instead.

## SM-M556B acceptance checklist

Install the CI APK on Android 16. Preserve logcat (`M55Camera` and `AndroidRuntime`) and check gallery results after every section. Use both public lenses unless noted. Do not declare a row passed without phone evidence.

1. **Permissions:** fresh install, deny Camera, grant via retry/settings, background/resume; deny mic and record a muted clip. Grant mic explicitly and record again. Revoke permissions from settings and return. Expect no surprise audio or auto-recording after a permission prompt.
2. **Lifecycle stress:** repeatedly switch lenses, rotate, lock/unlock, open Gallery, press Home and return, and enter/exit all modes. Repeat with another app temporarily holding the camera. Recreate the Activity and preview surface. Expect recovery or a usable retry message, no frozen busy state, old preview or ANR. Run at least 50 cycles.
3. **PHOTO:** JPEG-only and RAW+JPEG; both orientations and all quarter turns, including front camera. Compare DNG orientation in a reader that honors EXIF. Confirm exact JPEG/RAW sizes and no mirrored/rotated thumbnail mismatch. Pinch JPEG-only; RAW remains full field.
4. **NIGHT / AEB:** capture 6/8-frame Night and AEB; cancel during acquisition, leave the app mid-burst, switch after completion and try another capture. Test dark and bright scenes and maximum manual exposure. Check AEB request ordering, centre JPEG and three readable DNGs. No stuck shutter or empty published files. Inject capture failure in a debug session to exercise failure callbacks, not just successful bursts.
5. **VIDEO:** confirm only firmware-supported format/codec choices appear per lens; 1080p60 and EIS must remain unavailable with the supplied metadata. Record 1080p30 and 4K30 for each available codec, rear torch on/off, muted and mic-enabled. Pause for 10 seconds, resume, stop; timer and playback should exclude the pause. Immediately stop another clip; either a valid MP4 or no published file is acceptable, never a corrupt published clip. Backgrounding finalizes the clip. Inspect MP4 dimensions, rotation, duration, codec, AAC and actual FPS with a media inspector.
6. **PRO VIDEO:** ISO/exposure sliders while recording; 1/60 at 30 fps; rear focus sweep with PEAK, Kelvin sweep, HIST and zebra toggles, each bitrate tier. Confirm actual playback responds to controls and frame rate remains stable. Compare achieved bitrate as variable-rate encoders need not hit the nominal target. VU should respond to sound, show silence while paused, and be absent/muted without audio.
7. **PORTRAIT:** both lenses, f/1.4 vs f/8, original toggle, upright/landscape, one person/multiple people/hair/glasses/backlight and no-person scenes. Expect clean foreground and stronger blur at lower f-number, or a clean fallback. Inspect edge halos and subject misclassification. Measure the logged native duration across 30 warm runs; separately time complete shutter-to-save. Verify no memory growth after 30 portraits and a long Night/Portrait alternation.
8. **Thermal:** perform controlled UHD recording under observation. Verify platform thermal changes trigger warnings, UHD prevention and eventual stop policy. Do not heat the phone deliberately to unsafe levels. Test injected thermal states for boundary behavior before a sustained real recording.
9. **UI/performance:** use 1080×2400 / 450 dpi, default and enlarged font/display scales, gesture and three-button navigation. Scroll mode/tool rows, ensure every control is reachable and finder is uncropped. Use frame timing/recomposition tracing with PEAK/HIST/ZEBRA on; source architecture alone does not establish zero jank.
10. **Storage/failure:** near-full storage, failed MediaStore open/write/update, removed permission and recorder errors; verify rollback, no lingering pending rows from handled failures, no descriptor/ImageReader accumulation, and the next shot works. Abrupt process termination is a separate recovery limitation noted above.

## Regression coverage

- JUnit: out-of-order AEB/Night timestamps, JPEG-only completion, expiry, duplicate/foreign rejection, packed RAW row padding, capability selection, 30/60 frame interval gates, bitrate clamps, recording pause clock, peak meter, orientation/EXIF and thermal policy.
- Native host: portrait matte/stride/aperture/no-subject/full-size cases; Night handle cancellation/double cancellation, RAW capacity/stride/token checks and merge; histogram and assist-mask boundary cases.
- APK validation checks **all** packaged `.so` files, not just `libm55_night.so`. Maven-hosted native code is not assumed aligned merely because the app linker flags are correct.

## Pass-3 host metrics (2026-12-19, g++ 12.2 -O3 -Wall -Wextra -Werror)

All numbers below are **host-synthetic measurements** (x86-64, deterministic
scenes in `tests/night_test.cpp`), not phone results. They are regression
anchors: the assertions pin them so CI fails if a change regresses the
algorithms.

| Metric | Scene / method | Result | Pinned assertion |
| --- | --- | --- | --- |
| Sub-pixel alignment \|error\| (half-res px) | broadband pink-like texture, analytic shift (1.3, −0.7), hierarchical SAD + 5×5 SSD quadratic fit | mean 0.276, median 0.246, p90 0.476, max 2.000 | median < 0.35, mean < 0.45, p90 < 1.0 |
| Night merge PSNR | 4 frames, i.i.d. σ=10 DN noise | 44.55 dB single → 51.07 dB merged (+6.52 dB; √4 = 6 dB theory) | ≥ +3.0 dB |
| Night merge SSIM | same | 0.6512 → 0.8949 | strictly higher |
| Calibrated neutral tint | M55 D65 forward matrix × ICC XYZ-D50→sRGB, WB (1,1,1) | 0 DN channel spread | < 2 DN |
| Edge zipper (chroma ripple) | warm/cool synthetic edge, quad reconstruction | edge 0.2 vs side 0.2 DN | < 1.6× + 30 |
| AEB highlight rescue | 1.45× radiance clipped in ref (1023), 0.25× short | fused 1386 DN-minus-black (truth 1390) | (1250, 1700) |
| AEB flat-core MSE vs truth | 3-frame bracket, known radiance | 9.1 ref → 6.1 fused (−33%; residual is ~0.25 px texture misregistration) | < 0.75× ref |
| AEB deghost | 16×16 square moved +16 px in long frame only | mean \|fused − ref\| 0.0 DN | < 30 DN |

Design decisions validated by these tests (see `docs/research-pass-3.md`):
exposure-normalized alignment pyramids (SAD across differently-exposed frames
is biased), clip-aware deghost gating (the Tukey gate is disabled against a
clipped reference sample), tent [1 2 1] pyramids (box downsampling aliases
fine texture into coarse SAD minima), and D50-PCS colour composition (DNG
forward matrices map to XYZ D50, so rendering uses the ICC XYZ-D50 → linear
sRGB matrix; a naive D65 sRGB matrix tints neutrals by ~0.2).

Unverified on device (SM-M556B checklist above applies): absolute quality,
processing latency, thermal behaviour of 6–8 frame merges, AEB fusion wall
time, real-world shading-map correctness and DNG metadata round-trip.

## Pass-4 Quality Hardening — Engineering Report (2026-12-19)

**Branch**: `arena/7488194e-m55-camera-probe` (session branch; the requested name
`arena/pass-4-quality` is not used — the session branch is fixed). Base `main`
`516a651`. Commits, in order:

| Commit | Content |
|---|---|
| `385ba08` | research doc §2 + mired CCT interpolation + clip-aware highlight roll-off + AEB alignment clip fix + MediaStore flags |
| `66b4648` | RGB guided-filter portrait matting + cat's-eye falloff + matte quality battery |
| `7d47f59` | MHC demosaic primitive + demosaic/Wiener A/B benchmarks with measured verdicts |
| `7c5bac9` | gated UNPROCESSED audio selector + dBFS metering + controller audit |
| `6a09d09` | this report |
| `b2e3082` | CI fixups: illuminantT zero anchored to the daylight reference; audio policy honours blank property values |

**CI**: [run 50585035522](https://github.com/chaitalisalunkhe1611-png/m55-camera-probe/actions/runs/50585035522)
— `b2e3082`, all steps green (verify + native host tests, module JUnit +
lint, arm64/16 KB/JNI APK checks). The first two runs caught two regressions
that a no-JDK sandbox cannot see locally: the mired interpolant's zero point
broke the Pass-1 pin `d50WhiteReachesNeutralSrgbThroughTheStaticChain`
(fixed by calibrating `illuminantT` to the documented daylight reference —
the pin's exact-value asserts are untouched), and the audio selector treated
a blank property as supported (fixed to match `unprocessedSupported`).
Both fixes are in `b2e3082` with the tests that pin them.

### Research A/B verdicts — shipped vs rejected, with numbers

1. **Portrait matte refinement — SHIPPED.** RGB guided filter (He et al. 2013,
   3×3 covariance solve, quarter-res r=8, eps=1e-3) over ML Kit trimaps, against
   the Pass-3 bilateral baseline on the equal-luma bleed scene (12.5 MP):
   bleed-zone |I−bg| **17 984 vs 25 152** (0.715×, pin ≤0.85×); trimap-prior
   bleed 23 456 → 17 984 (0.768×, pin ≤0.8×); A/B edge profile at d=0..3:
   guided 83/74/66/58 vs bilateral 123/107/91/72 (guided snaps the edge; only
   d=5..6 tail is slightly fatter). Hair comb IoU **0.976** / MAE **16.91**
   (pins ≥0.9 / ≤24). Specular peak retained **255** (pin ≥235). Cat's-eye
   falloff corner ratio **0.937** at f/1.4 (pin 0.90–0.98), **1.000** at f/8
   (pin |k8/c8−1|<0.02), measured in the background corner — subject untouched.
   Host kernel 106.3 → 198.9 ms (this is host x86-64 timing, not phone timing).
2. **MHC full-res demosaic — PRIMITIVE LANDED, SHIP DEFERRED TO A HYBRID.**
   `demosaicMhc5x5` implements the exact Malvar/He/Cutler ICASSP 2004 kernels
   (α=1/2, β=5/8, γ=3/4; unity gain hand-verified). A/B vs the shipped half-res
   `demosaicQuad` (MHC at the exact site; quad against its 2×2 ground-truth
   average): slanted neutral edge **54.95 vs 63.24 dB** (quad wins; false
   colour 0.0037 vs 0.0002), fine near-Nyquist texture **40.45 vs 24.78 dB**
   (MHC +15.7), saturated red→blue edge **55.40 vs 44.86 dB** (MHC +10.5).
   Exact blocker for shipping pure MHC: the 8.3 dB neutral-edge regression vs
   the edge-directed quad. Verified ship path: edge-directed green (quad's)
   + MHC colour-difference reconstruction, driven by the strip-safe per-site
   primitive (5-row RAW window, mirrored CFA-phase borders, no full-res float
   plane). Pinned by `tests/night_test.cpp` (3 scenes).
3. **2D DFT pairwise Wiener merge — REJECTED AS MEASURED.** Hasinoff'16
   semantics (ref+alt pair, 32×32 tiles, per-bin noise-var fall-back at 4σ²)
   vs the Pass-3 spatial merge (Tukey ρ² gate, same noise model), σ=3/959:
   flat **51.85 vs 51.56 dB**, high-contrast edge **52.21 vs 51.57**, fine
   texture **52.14 vs 51.52**, moving ghost **51.56 vs 49.68**; runtime
   **0 vs ~20 ms** per tile. The spatial merge wins all four scenes; the ghost
   deficit is structural (motion spreads across all bins). The Pass-3 merge
   stays. Caveat recorded: the prototype uses a box-windowed DFT (leakage); a
   windowed FFT would close part of the 0.3–0.6 dB gap but not the ghost gap.
4. **Audio source — SHIPPED (capability-gated).** CDD 5.11: UNPROCESSED only
   when `AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED` is non-null,
   camcorder path otherwise; per-sample-true RMS is not achievable through
   MediaRecorder, so the meter is exact peak dBFS over the ~50 ms
   `maxAmplitude` window plus an 8-tick windowed RMS (documented limitation).

### Pass-3 audit verdicts

- **Hard-switch line was inverted** (original code multiplied the
  white-balanced result by `transform = WB⁻¹·CCM·WB`, undoing WB at the
  switch; the mired-continuous identity keeps it). Fixed as a defect, not
  restored; Option B (CCT-scaled matrix-element blend) is **not viable** —
  at CCT = 6578 K it cancels WB to identity and drops the sRGB primaries
  (test pins: 229/95/43 → 252/252/253 at D65).
- **AEB Block-F ghost root cause found and fixed**: extrapolated under-frame
  norms were compared against per-frame whites (26× scale error) → false
  motion masks → glitch bands at the zero-mean stripe. The clip clamp
  (`min(norm, refWhites)` with ≤8 % silhouette regression) removes the defect
  (Block-F smoke 112 → 0.0). Related (documented, not shipped): OOB mired
  estimates can drift millions of mired beyond the guard — fixed by clamping
  the estimate to the per-frame reference-white range.
- Controller race/lifecycle audit (PHOTO→NIGHT→AEB→PORTRAIT→VIDEO→PRO
  VIDEO→FRONT, both lenses): no races found. Every UI action re-checks state
  on the camera queue; stale callbacks are identity-checked (session targets,
  device, focus sequence counter, recorder instance); teardown is symmetric
  (retire→drain→onClosed→finishRecorder; recorderFailed drops unpublishable
  files). No helper extraction needed.

### Host metrics vs device results — strict separation

Everything above is **host x86-64, `-O3`, synthetic 12.5 MP scenes**. These are
NOT SM-M556B results. Unverified until the physical checklist runs: on-device
frame-rate/drop-rate for the MHC and guided paths, real 50 MP capture (the
NOTICE-honoring half-res display path), WB bracketed vs single-shot
micro-check, audio UNPROCESSED property value on SM-M556B.

### JUnit

36 tests across 6 classes: CaptureMetadataTest 9, ColorPipelineTest 10 (mired
interpolation pins included), FramePairerTest 6, MediaPolicyTest 6 (meter
elapsed/peak pins unchanged; rms column added and pinned), AudioPolicyTest 4,
CaptureMemoryLaneTest 1. All run in the module-level Gradle build; the no-JDK
sandbox means they execute in CI, not locally.

### Prioritized physical test checklist (SM-M556B, both lenses)

1. **Priority 1 — portrait matting**: human subject with backlit hair +
   glasses against a wall at equal luma; compare hair edges/glasses rims vs
   the build before this branch (halo/bleed), confirm no bleed at f/1.4;
   check the cat's-eye falloff is visible in background highlights only.
2. **Priority 1 — highlight roll-off**: mixed warm+cool highlights (tungsten
   lamp + sky); verify clipped highlights stay neutral-white with no pink/
   cyan fringe at the clip boundary.
3. **Priority 2 — AEB stability**: dusk street scene, 3-frame AEB; zero-mean
   silk stripe scene (the stress test); moving subject = no ghost bands.
4. **Priority 2 — demosaic A/B on device**: fine texture + saturated edges at
   12.5 MP; pixel-peep zipper/false-colour with the MHC hybrid plan in mind.
5. **Priority 3 — audio**: record Pro Video with CLEAN MIC; check logcat for
   the chosen source + whether the UNPROCESSED property exists on SM-M556B;
   verify the meter peaks track a loud sound and decay over ~1 s.
6. **Priority 3 — mode-transition soak**: PHOTO→NIGHT→AEB→PORTRAIT→VIDEO→PRO
   VIDEO→FRONT loop under thermal load; no frozen preview, no stuck shutter,
   no orphaned files.
7. **Priority 4 — long-exposure and thermal**: 30 s night exposure + 4K60
   heat soak; the thermal guard should stop recording before corruption.

---

## Pass-7 Flagship Feel — on-host evidence + device checklist (2026-12-29)

Implementation: durably queued Night/AEB (spool to disk → atomic manifest
commit → `mediaProcessing` foreground service worker), engraved arc dials
with detent haptics, focus loupe on the MF dial, level snap, shutter
click/sound ladder, look LUTs everywhere on device (native path + HAL-JPEG
path + Quick Review shader preview), before/after Quick Review, and the
recomposition-isolated UI. Design + API evidence: `docs/research-pass-7.md`.
Nothing below was measured on hardware; the sandbox has no JDK/Android SDK,
so Kotlin/JVM evidence comes from CI (`.github/workflows/build-apk.yml`).

### Host-verified numbers (x86-64 host, synthetic scenes — NOT device results)

- **Native look gate (`tests/look_test.cpp`, `-O3` and ASan/UBSan, exit 0)**:
  20k random inputs × 4 looks. Trilinear interpolation error vs the
  `LookLut.formula` reference (codes, p99.9): Natural 0.378, Vivid 1.508,
  FilmWarm 0.493, Mono 0.061 — gate budget ≤ 2.0 codes. In-place vs direct
  max delta: 1/3/2/1 codes. Identity LUT is bit-exact when dithering is off.
- **Portrait host gate (existing test, regression-checked)**: hair IoU 0.976,
  matte MAE 16.91; corner falloff f/1.4 = 0.937, f/8 = 1.000; the synthetic
  12.5 MP host kernel (206 ms) and all prior metrics are unchanged by
  Pass 7 (the portrait pipeline itself is untouched; only the post-render
  look application and before-frame retention changed).
- **`tools/verify.py`**: PASS — 10 matching JNI names/argument lists/return
  types (5 new look symbols), manifest permissions a superset of
  `{CAMERA, RECORD_AUDIO}` (VIBRATE + foreground-service permissions
  declared), arm64 APK ELF/PT_LOAD ≥ 0x4000 and export-parity gates run in CI.
- **Queue logic (JVM, CI-run)**: manifest JSON round-trip (NaN noise-profile
  slots ⇄ `null`), truncation/corruption/unknown-version rejection,
  `MAX_PENDING = 2` + 500 MB disk-margin gate, 3-attempt retry cap,
  recovery planner (SPOOLING/no-manifest → delete; corrupt → keep +
  FAILED; PROCESSING → delete recorded unfinished URIs then resume;
  AEB killed during phase 1 → DNG outputs marked results-lost, HDR resumed).
- **Touch mapping (JVM, CI-run)**: rear 90° behaviour pinned to the shipped
  metering math; all four sensor orientations; front-mirror axis; 16:9
  centre-crop; zoom crops; loupe-crop mapping; delta rotation.
- **Haptics/loupe logic (JVM, CI-run)**: detent midpoint crossings with
  24 ms rate limit (first position only seeds), level-snap ±0.5° entry with
  >1.5°/≥800 ms re-arm, 5-tier shutter chooser order, loupe ratio/crop
  clamping and 800 ms restore.
- **Spool/preview-cache (JVM, CI-run, temp dirs)**: partial-row padding and
  pixel-stride-4 planes pack correctly; truncated frame reads fail loudly;
  manifest commit is atomic (no `.tmp` left); before-cache eviction keeps
  the proven newest entries under the byte cap.

### Memory budget (from design §5; host-synthetic RSS ceilings, unchanged)

Spoling removes the latched native hold during capture: Night ≤ 176 MB,
AEB ≤ 189 MB, Portrait ≤ 69 MB host-synthetic ceilings now apply to the
worker phase only, and the capture lane releases before the merge starts.
Device RSS remains **NOT MEASURED** (checklist item 10).

### SM-M556B physical checklist (Pass 7) — all UNVERIFIED until run on hardware

1. **Kill mid-Night burst** (background the app / swipe away during a long
   Night capture): relaunch — SPOOLING dir deleted, queue chip returns to
   normal, no orphaned files in `Pictures/M55Camera`.
2. **Kill during AEB HDR merge**: relaunch — 3 DNGs + centre JPG present;
   HDR either completes or its output is marked results-lost in the queue
   dialog; never a partial/corrupt HDR file.
3. **Worker thermal pause**: heat the device (SEVERE thermal status) with a
   job queued; "Paused: device hot" shows, job resumes after cooldown.
4. **Foreground service**: start a Night job + drop the app to background for
   several minutes; the `m55_saving` notification posts, completes, and the
   service stops itself (`mediaProcessing` type on API 35+).
5. **Queue full**: queue two jobs, start a third capture — shutter must be
   refused with the queue-full message, no crash.
6. **Detents**: drag ISO/shutter/focus/WB arc dials slowly; ticks at every
   stop; fast fling still lands with inertia + snap + double-tap→Auto.
7. **Shutter feel**: still capture fires the click via the envelope tier
   (or composition where envelopes are unsupported); no clicks during
   Night exposure or video recording; SND off silences sound but keeps
   haptics; OS-enforced shutter sound cannot be silenced (SND chip hidden).
8. **Level snap**: tilting through level gives exactly one CONFIRM tick on
   entry; jiggling ±0.3° produces no repeated ticks.
9. **Focus loupe**: MF dial punches in on the rear lens, drag pans, restores
   after 800 ms idle; no loupe on the front lens; capture restores first.
10. **Device RSS**: Night 8×12.5 MP and AEB captures under `dumpsys meminfo`
    stay within the §5 ceilings (176/189 MB) with the worker running.
11. **Look consistency**: same scene in Natural — PHOTO (HAL-JPEG path),
    Night/AEB (native path), Portrait (rendered bitmap) and Quick Review
    preview all agree within ±2 codes; Vivid p99.9 ≤ 2 codes is the worst
    case (host-verified), confirm no visible mismatch on device.
12. **RuntimeShader probe**: Quick Review look preview uses the shader path
    (no "CPU preview" note); if the note appears, record whether the AGSL
    compiled — the fallback is correct but slower.
13. **Before/after slider**: portrait capture shows the before frame;
    drag compares; no slider on modes without a before frame.
14. **Recomposition probe**: DBG chip — `root` stays near-constant while
    dragging dials (`dial` grows), `preview` grows only on resize/rotate.
15. **.cube import**: import a 33³ sRGB `.cube` via the LOOK IMPORT chip;
    it applies to new captures and survives relaunch; a 1D LUT or NaN row
    is rejected with the error shown, app keeps running.

## Pass 8 — Flagship modes (Long Exposure / Focus Bracketing + Stacking / Sharpest)

Design: `docs/research-pass-8.md`. Device behaviour is **NOT MEASURED** until
run on the SM-M556B; everything below marked host-verified ran in the sandbox
host harness (synthetic fixtures, NOT device results).

### Host-verified (sandbox, this pass)

- **Long Exposure accumulator**: Silk mean exact incl. padded strides;
  uint32 sum overflow-exact at 64×65535 (= 4,194,240 ≤ 2³²); cancel at every
  frame count 0..64; trails blend preserves moving-dot hue and suppresses a
  hot sensel; static-scene trails bias 0.000 DN (limit 4.325).
- **Focus stacking**: 6-level int16 Laplacian pyramid reconstructs exactly;
  stacked RMSE 4.454 DN vs best single 14.140 DN; registration recovers
  k=1.0200, tx=0.00990, ty=−0.00792 at 0.06 px corner error; an unrelated
  frame is rejected (residual 47.90 > 24 DN cap) → bracket-only fallback.
- **Sharpest picker**: sharp frame outranks blurred at gains 0.35/0.7/1.4
  (brightness-normalised variance-of-Laplacian).
- **Full-size RSS gate** (`FLAGSHIP_FULL_RSS=1`, 4080×3072): LE accumulator
  held 71.7 MiB, RSS delta frame-count-independent (72.2 MiB @8f, 0.0 @64f);
  stacking 10 frames peak-RSS delta 153.2 MiB ≤ 180 MB. ASAN/UBSAN clean.
- **Pre-existing gates re-run**: portrait host test, `tools/verify.py`
  (19 JNI names/arg lists/return types) — pass.
- **Pure policy tests (JUnit, CI-run)**: `FlagshipModesTest` — LE frame
  exposure/duration/gap/caps, gyro sustain gate, dioptre steps + tolerance
  (max of 2% range / 25% step), DoF suggestion `2·N·c/f²` ≈ 0.225 dioptres
  (45 frames for 10 dioptres), settle machine (2× STATIONARY in tolerance,
  stale-seq rejection, 1500 ms timeout → one retry → abort keeping frames,
  wrong-distance recapture-once-then-drop, 3-stable fallback without
  `LENS_STATE`), Sharpest 7-day/500 MB eviction, FlagshipStores round-trip
  + uncommitted sweep.

### CI-only gates (no JDK/Android SDK/Gradle in the sandbox)

- `javap` + `api-versions.xml` evidence for every new Android symbol
  (CI job must confirm `SENSOR_FRAME_DURATION`, `LENS_FOCUS_DISTANCE`,
  `LENS_STATE`, `SENSOR_NOISE_PROFILE`, `getOutputMinFrameDuration`).
- Gradle build (JDK 17 / Gradle 8.13 installed directly), lint, unit tests,
  APK zipalign + 16 KB page-size check. **NOT MEASURED locally.**

### Memory ceilings (unchanged)

Night ≤176 MB, AEB ≤189 MB, Portrait ≤69 MB; LE accumulation ≈71.7 MiB
(Silk) / ≈95.6 MiB (Trails peak planes), stacking host peak 153.2 MiB —
all ≤180 MB per new mode. Device RSS: **NOT MEASURED**.

### SM-M556B physical checklist (Pass 8) — all UNVERIFIED until run on hardware

1. **Long Exposure Silk**: tripod, night street; 8 s preset. Confirm: 2 s
   timer default, ~8 frames accumulated, gap readout small, output JPG+DNG
   sharp; killing the app mid-run loses the accumulation (documented —
   in-memory only, no recovery claimed).
2. **Long Exposure Trails**: car lights at night, trails preset; staged
   stepping visible if frame duration < raw min (≈33.3 ms) — readout gap
   reflects it; a deliberate nudge lights the MOVED warning; STOP·SAVE at
   ≥4 frames saves, CANCEL discards.
3. **Thermal**: heat device to SEVERE (or battery ≥43 °C) — LE refuses to
   start; reaching the threshold mid-run stop-saves.
4. **Focus Bracket**: macro subject on tripod; 5 steps. Confirm per-step
   settle logs, stills at q100 spooled privately, prior focus+zoom restored
   on exit; block the lens mid-run → abort keeps captured frames.
5. **Focus Stack**: tap STACK in review/tools; status shows tripod-only
   warning; stacked JPG appears via the saving queue; rotate the camera
   between frames → registration failure saves bracket frames only.
6. **Sharpest**: burst a slightly moving subject ×8; best preselected in
   Quick Review; Keep best publishes one JPG and deletes the rest; leaving
   it unconfirmed shows it for 7 days then prunes.
7. **Mode hiding**: front lens (camera 1) must not offer Focus Bracketing
   (fixed focus, min distance 0) and must offer Long Exposure only because
   it advertises RAW + manual sensor; verify the runtime gates, never
   hard-coded IDs beyond 0/1.
8. **Device RSS**: `dumpsys meminfo` during LE trails and a 10-frame stack
   worker run stay ≤180 MB with no other heavy job concurrent.
