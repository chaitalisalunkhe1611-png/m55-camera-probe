# Pass-7 research & design — SM-M556B "Flagship Feel"

Status: design truth for pass 7, written **before** production code (same
discipline as `docs/research-pass-3/4/5/6.md`). Pass 6 already shipped
(plane row-8 demosaic, AEB exposure-drift compensation; TinyDNG and hybrid AE
recorded NO-GO there). This pass builds only on what passes 5/6 measured.

## 0. Sandbox honesty (read first)

This sandbox has **no JDK, no Android SDK, no Gradle** (`java`/`gradle`/
`sdkmanager` absent; `dl.google.com` and release-asset hosts are unreachable
from the shell). Therefore:

- `javap` / `api-versions.xml` evidence could **not** be produced locally.
  API evidence below is from the official Android Developers reference pages
  actually opened with the page-fetch tool, plus the locked CI toolchain
  (`.github/workflows/build-apk.yml`: JDK 17, Gradle 8.13 installed directly,
  android-36 compile) as the compile-level proof. Where a level could not be
  pinned from an opened page it is marked **UNVERIFIED** and the safest
  behaviour (guard + fallback) is chosen.
- Kotlin/Gradle gates run in CI on this branch's PRs, exactly as in passes
  4–6. Host C++ tests and `tools/verify.py` run locally.
- Nothing on-device is claimed. Every device behaviour is **NOT MEASURED**
  and listed in `docs/m55-validation.md` / the §7 checklist.

## 1. Repo findings (paths)

| Question | Finding |
|---|---|
| Pass 5/6 merged? | **Yes.** `main` = merge of PR #7 (`a9c8b6a`) containing `docs/research-pass-5.md`, `docs/research-pass-6.md`, row-8 demosaic (`night-processor/src/main/cpp/raw_quality.hpp`, `night_merger.cpp`), AEB drift compensation (`estimateResidualExposureGain`). No missing pass-5/6 work; proceeding. |
| Preview view type / size | `SurfaceView` via `AndroidView` (`app/.../ui/CameraScreen.kt` `CameraSurface`), fixed size set from `CameraEngineState.previewSize`. Size chosen in `camera-engine/.../DeviceProfile.kt` `LensCapabilities.choose4x3PreviewSize`: preferred `1440x1080` (`DeviceProfile.PREFERRED_PREVIEW_SIZE`), largest matching 4:3 ≤1920×1440. Video uses `videoPreviewSize` (1280×720 preferred). No TextureView anywhere. |
| Session / reader ownership | `camera-engine/.../SessionOutputs.kt` owns one `CameraCaptureSession` + `ImageReader`s (JPEG, RAW_SENSOR, optional YUV analysis), **maxImages = 3** each, callbacks on the camera `HandlerThread` (`CameraController`). `CameraController` is the single serialized owner; stale callbacks identity-checked. |
| Capture state machine | `StillCapture` (`StillCapture.kt`) builds requests, `FramePairer` joins result+images by **sensor timestamp**, then ownership moves to the single-thread `saves` executor → `MediaStoreSaver.save()` → `PendingMedia` batch (IS_PENDING → publish all-or-nothing). `CaptureMemoryLane` serializes large still processing process-wide. Night frames are copied **into native memory** during capture (`NightBurstProcessor.addFrame` → `nativeAddFrame`); AEB frames become in-RAM `RawFrame.Packed` direct buffers (`packRaw`). |
| Night/AEB data flow & peak RSS | Night: Image → native `BurstSession.frames` (up to 8×25 MB native) → merge (frames freed before render) → merged RAW direct buffer (25 MB) + half-res RGBA (12.5 MB) → DNG via `DngCreator(characteristics, result)` + JPEG bitmap. Peak ≈176 MB (pass-6 §3). AEB: 3× Packed RAW in RAM (75 MB) → 3 DNGs via `DngCreator` + centre JPEG + `AebFusion` half-res RGBA. Peak ≈189 MB. Portrait ≈69 MB. **Kill during processing loses the shot today** — that is the gap pass 7 closes. |
| Existing dial / level / tap-focus / EV / peaking / sound / settings | No dial: `ManualControlsBar.kt` sliders + preset chips (ISO/shutter log sliders, MF linear, EV slider, WB presets+Kelvin slider). Level: `HorizonLevelOverlay` (`HudComponents.kt`) from accelerometer `rollDegrees` (`MainActivity` → `CameraViewModel`). Tap-focus: `CameraScreen` tap → `CameraController.tapToFocus` → `CameraRequests.meterAt` — mapping is a 90°-only special case, ignores zoom crop, single shared region. EV: drawer slider only, hidden-ish messaging when manual. Peaking/zebra/histogram: `PreviewAnalyzer` native mask on analysis YUV stream, drawn in `AssistLayer`. Sound: **none** (no `MediaActionSound`). Haptics: one `performHapticFeedback(CONFIRM)` on shutter (`MainActivity`). Settings: `CameraPreferences` (format/LTM/hot-pix/AEB/video) + HUD prefs in `CameraViewModel`. |
| JNI package / keep rules | JNI lives in package `com.m55.camera.night` (`NightBurstProcessor`, `AebFusion`, `PortraitProcessor`, `RawCorrections`, `PreviewAnalyzer`); `app/proguard-rules.pro` keeps `com.m55.camera.night.**` native methods. `tools/verify.py` derives expected JNI symbols from Kotlin `external fun` declarations — new JNI must extend both sides and use only types in its map (`Int/Long/Float/Boolean/Unit/ByteBuffer/Bitmap/FloatArray`). |

### Conflicts prompt ↔ repo (repo wins facts; prompt wins scope)

1. **exifinterface is not new.** `camera-engine/build.gradle.kts` already has
   `implementation("androidx.exifinterface:exifinterface:1.4.2")` (used for
   orientation constants). No dependency change needed. POM (opened):
   packaging `aar`, licence *The Apache Software License, Version 2.0*.
   AAR **contents listing: NOT MEASURED** in this sandbox (binary download
   blocked); safety net is unchanged from passes 1–6 — CI resolves it and
   `tools/verify.py` checks every packaged `.so` is arm64 + 16 KB aligned.
   If it ever shipped a `.so`, the APK gate would fail; it has not in six
   passes. Platform `android.media.ExifInterface` remains the fallback and
   is **not** needed.
2. **"Gradle 8.13 is installed directly"** — true in CI, false in this
   sandbox (§0). Gates are run via CI; local claims limited accordingly.
3. **AE metering regions do not exist on this HAL.**
   `report_full_redacted.txt`: camera 0 `android.control.maxRegions = [1 0 1]`
   (AF=1, AE=0, AWB=1), camera 1 `[1 0 0]`. So tap-to-focus can set an AF
   region on the rear only; AE region application stays capability-gated
   (`maxAeRegions > 0`) and will be a no-op on SM-M556B until firmware
   changes. EV compensation itself is unaffected (request key, not region).
4. **Deferred Night DNG cannot use `DngCreator`.** `DngCreator` requires a
   live `TotalCaptureResult`; a recovered job has none (the prompt itself
   states CaptureResult is not serialisable). Pass 7 therefore writes the
   deferred Night DNG with a small purpose-built TIFF/DNG writer fed only by
   manifest numerics (`NightDngWriter`). This is a real deviation risk:
   tag parity with `DngCreator` output is **NOT MEASURED** (no device, no
   Lightroom here); the on-device checklist must open the DNG in
   Lightroom/Snapseed before this is trusted. AEB DNGs keep `DngCreator`
   (written in-process, see §3A).
5. **Pro drawer currently resizes the preview.** `CameraScreen` is a
   `Column`: opening `ManualControlsPanel`'s drawer shrinks the weighted
   viewfinder `Box`, resizing the `SurfaceView` and reconfiguring the
   session. Pass 7 moves the drawer to an **overlay** inside the viewfinder
   box so the surface is never resized (scope item C demands exactly this).
6. **Zoom mechanism is `CONTROL_ZOOM_RATIO` only** (`CameraRequests.apply`).
   Focus-loupe *panning* is impossible with zoom ratio (centred crop only),
   so the loupe uses `SCALER_CROP_REGION` **while active and never both**
   (prompt allows either mechanism; pan requirement forces crop). Inactive
   loupe = previous behaviour byte-for-byte.
7. **`Design Specification.md`** is the archived pre-probe document (its own
   header says so); `docs/m55-capabilities.md` + dump facts supersede it.
   No action.

## 2. API evidence table

Evidence source: official Android Developers reference pages opened during
this pass (URLs in the right column). "Guard" = runtime check before use;
compileSdk 36 / minSdk 34 throughout, so anything ≤34 needs no guard.

| Symbol | Since | Guard / fallback | Evidence |
|---|---|---|---|
| `View.performHapticFeedback(int)` + `HapticFeedbackConstants.SEGMENT_TICK` (26), `SEGMENT_FREQUENT_TICK` (27) | 34 | minSdk 34 ⇒ native. Respects system setting by platform design. | developer.android.com/reference/android/view/HapticFeedbackConstants (opened; per-constant "Added in API level 34") |
| `VibrationEffect.Composition`, `startComposition()`, `addPrimitive(PRIMITIVE_CLICK, scale)`, `compose()` | 30 (Composition class) | `Vibrator.arePrimitivesSupported(PRIMITIVE_CLICK)` → `boolean[]`; empty/false ⇒ next tier. | developer.android.com/reference/android/os/VibrationEffect.Composition (opened; example verbatim) |
| `Vibrator.arePrimitivesSupported(int...)` returns `boolean[]`; `getPrimitiveDurations(int...)` returns `int[]` | 30 | Length-check before indexing. | developer.android.com/reference/android/os/Vibrator (opened, method list) |
| `Vibrator.areEnvelopeEffectsSupported()`, `getEnvelopeEffectInfo()` | 36 | **API 36 + supported check**; null info ⇒ next tier. | developer.android.com/reference/android/os/Vibrator (opened; "Added in API level 36") |
| `VibratorEnvelopeEffectInfo.getMaxSize()`, `getMinControlPointDurationMillis()`, `getMaxControlPointDurationMillis()`, `getMaxDurationMillis()` | 36 | Clamp our 2-point click (peak→0) inside min/max/total; non-positive ⇒ next tier. | developer.android.com/reference/android/os/vibrator/VibratorEnvelopeEffectInfo (opened via search result [1]) |
| `VibrationEffect.BasicEnvelopeBuilder()`, `addControlPoint(intensity, sharpness, durationMs)`, `build()` | 36 | API 36 gate; must end at intensity 0 (framework throws otherwise — we always append the 0 point). | developer.android.com/reference/android/os/VibrationEffect.BasicEnvelopeBuilder (opened; "Added in API level 36", example verbatim) |
| `VibrationEffect.createPredefined(EFFECT_CLICK)` | 26 | Final fallback tier; try/catch around vibrate. | developer.android.com/reference/android/os/VibrationEffect (opened) |
| `MediaActionSound.SHUTTER_CLICK`, `load()`, `play()`, static `mustPlayShutterSound()` | 16 (class) | If `mustPlayShutterSound()` → always play, toggle disabled. Call on background-capable path (binder; docs recommend background thread — we load once at init on IO, play from UI thread is documented async). | developer.android.com/reference/android/media/MediaActionSound (opened) |
| `android.permission.VIBRATE` | 1 | Add to manifest if missing (it was missing). Normal permission, no runtime prompt. | Manifests inspected |
| `Service.onTimeout(int)` (shortService) | **34** | Override; stop promptly. | developer.android.com/reference/android/app/Service (opened via search [1]: "Added in API level 34") |
| `Service.onTimeout(int, int)` (mediaProcessing etc.) | **35** | Override annotated `@RequiresApi(35)`; default platform impl forwards to 1-arg on older dispatch — overriding both is safe because signatures differ. | developer.android.com/reference/android/app/Service (opened [1]) |
| `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` + permission `FOREGROUND_SERVICE_MEDIA_PROCESSING` | 35 | API 35+ branch only; **6 h/24 h** budget, `onTimeout` grace then ANR if not stopped (docs). | developer.android.com/develop/background-work/services/fgs/service-types (opened, "Media processing") |
| `ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE` (no type permission; still needs `FOREGROUND_SERVICE`) | 34 | API 34 branch; **~3 min** budget; re-calling `startForeground` while visible extends. | same page (opened, "Short service") |
| FGS start restrictions (`ForegroundServiceStartNotAllowedException` when;background) | 31 | Catch `Exception` broadly at start site (specific type + SecurityException); keep processing in-process. | same page + shortService section text (opened) |
| `RuntimeShader(String)`, `setInputShader(name, Shader)`, `setFloatUniform(...)` | 33 | minSdk 34 ⇒ native; creation/probe failure ⇒ CPU preview fallback. | developer.android.com/reference/android/graphics/RuntimeShader (opened [1]: "Added in API level 33") |
| `RuntimeShader.setInputBuffer(name, BitmapShader)` — "samples directly from the bitmap's buffer… no transformation such as colorspace conversion or alpha premultiplication… including filtering and tiling" | 33 | This is the LUT-data path (prevents colour-management conversion of LUT texels). | same page (opened [1], quoted) |
| `Bitmap.Config.RGBA_F16` + `Bitmap.createBitmap(w,h,config,hasAlpha,colorSpace)` | 26 ("createBitmap" 5-arg variant exists since 26 — **UNVERIFIED** exact level for the ColorSpace overload) | Safest: plain `createBitmap(w,h,RGBA_F16)` then `copyPixelsFromBuffer` with hand-converted half bits; document. If the 5-arg overload signature mismatches, CI compile fails and we fall back — avoided by not using it. | Risk-avoidance choice; no unverified symbol used |
| `android.view.SurfaceHolder` / `SurfaceView` (existing) | 1 | Unchanged. | existing code |
| `CaptureRequest.CONTROL_ZOOM_RATIO`, `Scaler` crop region key `CaptureRequest.SCALER_CROP_REGION`, `CONTROL_MAX_REGIONS_AF/AE`, `CONTROL_AE_EXPOSURE_COMPENSATION(+_RANGE/_STEP characteristics)` | ≤29 (all pre-existing keys; zoom ratio 30) | Existing code already uses zoom ratio + regions gated on max>0. Loupe crop added behind loupe-active flag. Levels **UNVERIFIED** individually but all ≤ minSdk 34 by prior passes compiling/shipping against them (passes 1–6 CI). | existing code + dump lines above |
| `androidx.exifinterface.media.ExifInterface` (1.4.2): `ExifInterface(File)`, `getAttribute/setAttribute`, `saveAttributes()` (no-arg, seekable file) | n/a (library) | Temp-file path because no-arg `saveAttributes()` requires a seekable file/FD — stream constructors are read-oriented (documented behaviour; search evidence [1] in research notes). | POM opened (Apache-2.0, aar); existing dependency |
| `NotificationCompat` (androidx.core, transitive via core-ktx already present) | n/a | notify() with denied POST_NOTIFICATIONS is a silent no-op by platform design; work continues. | existing deps |

Forbidden and **not** used anywhere: `VibrationEffect.Builder`,
`WaveformEnvelopeBuilder`, `RuntimeColorFilter`, `RuntimeXfermode`,
OpenGL ES, `PixelCopy`, WorkManager, `mmap` for frame reads.

## 3. GO / NO-GO table

| Item | Decision | Gate / reason |
|---|---|---|
| A. Durable queue (spool→commit→merge→publish) for Night + AEB HDR | **GO** | Host-tested state machine + manifest codec + kill/truncation tests (§6). Night deferred DNG via `NightDngWriter` (deviation §1.4 — **NOT MEASURED** on device). |
| A. AEB 3 DNGs in-process; defer HDR companion | **GO** | Results alive in phase 1; HDR from spooled frames + manifest. Kill during phase 1 ⇒ HDR-only recovery (documented §1/§4). |
| A. Foreground service (mediaProcessing API35+ / shortService API34) | **GO** | Types/permissions/timeouts verified above; start-failure caught; timeout stops promptly, job stays COMMITTED. On API 34 the 3-minute shortService budget means long merges rely on in-process continuation + recovery — safest behaviour per docs. |
| A. One heavy job at a time (`HeavyWorkGate` semaphore shared with Portrait + full-res look) | **GO** | Existing `CaptureMemoryLane` pattern extended, not replaced. |
| B. HapticEngine + fake; detent / shutter tiers / level snap | **GO** | Pure decision logic host-tested; Android impl thin. Envelope tier API 36 + support checks; composition tier via `arePrimitivesSupported`; predefined last. |
| B. Shutter sound with mandatory-sound override | **GO** | `mustPlayShutterSound()` forces play. |
| C. Arc dial (Shutter/ISO/WB/MF), overlay drawer, zero root recomposition target | **GO** (structure) | Dial value state read only in draw + frame-throttled sender; `manualControls` collection pushed below screen root so root/preview-host don't recompose on drag. Recomposition **probe counters** included; on-device frame pacing **NOT MEASURED**. |
| C. Tap focus/meter + EV slider beside reticle | **GO** with dump caveat | Mapping pure + unit-tested (all sensor orientations × front mirror × zoom/crop). Region application gated `max>0` ⇒ rear AF only on this firmware (§1.3). EV hide when AE off — already the request semantics. |
| D. Built-in looks → runtime 33³ LUT, tetrahedral native apply, ordered dither | **GO** | Formulas implemented twice (Kotlin generator, C++ interpolator) from the pass formulas; host tests pin identity/grey-ramp/gamut/error bounds. Scalar C++ only — NEON is optional per prompt and **not** claimed. |
| D. HAL JPEG look (decode→apply→encode q97, EXIF preserved, fallback to original bytes) | **GO** | Original look never touches bytes (bit-exact passthrough, existing path). |
| D. `.cube` import via system picker | **GO** | Parser pure + host-tested (valid/malformed/huge/comma-locale). Domain remap to unit cube at import. |
| D. RuntimeShader LUT preview in Quick Review + CPU fallback ≤1024 px | **GO** with probe | `setInputBuffer` prevents LUT colour conversion; creation+probe-draw failure ⇒ native CPU apply on downscaled copy. Shader **NOT MEASURED** on device. |
| E. Focus loupe (rear only, crop-region pan, 800 ms restore, always restore before capture) | **GO** | Pure crop/state logic host-tested; label "Focus zoom" (never "100%"). |
| F. Quick Review sheet, EXIF badges, before/after, share/delete | **GO** | Decode ≤2048 px off-main, ≤2 bitmaps cached, stale-decode cancellation via coroutine structure. Night "before" = single-frame render in worker (documented approximation); Portrait before = downscaled original captured pre-blur. Cache cap 100 MB LRU by mtime. |
| WorkManager / battery-opt exemption / INTERNET | **NO-GO** (banned) | Not used. |

## 4. Queue state machine

```
(capture) --spool frames--> SPOOLING (dir exists, no manifest.json)
SPOOLING --manifest.tmp fsync + rename--> COMMITTED        [job exists only now]
COMMITTED --worker claims (attempts++)--> PROCESSING
PROCESSING --all outputs complete--> PUBLISHED --> dir deleted
PROCESSING --failure/interrupt, attempts<3--> COMMITTED (auto-retry)
PROCESSING --failure, attempts>=3--> FAILED (kept; UI Retry/Delete)
FAILED --user Retry--> COMMITTED (attempts reset)
any committed --user Delete--> dir deleted (confirmed in UI only)
```

Recovery on app start (`DurableJobQueue.recover()`):
- Dir without `manifest.json` ⇒ uncommitted ⇒ delete.
- Manifest with state SPOOLING (should not persist) ⇒ treat as uncommitted, delete.
- PROCESSING at startup ⇒ interrupted: outputs recorded in manifest but not
  marked complete have their pending MediaStore URIs **deleted** and are redone;
  attempts already counted ⇒ retry-cap logic applies (≥3 ⇒ FAILED, kept).
- COMMITTED ⇒ resume. FAILED ⇒ stay, surface in UI.
- Bad/corrupt manifest ⇒ FAILED with reason kept (never silently deleted);
  frames are **not** deleted — user Retry/Delete decides. (Truncated/corrupt
  manifests are a required test; "keep and offer" is the safe behaviour.)
- Frame file length ≠ manifest expectation ⇒ that job fails the attempt
  (retryable until cap), never publishes partial output as complete.

Publish protocol per output: create IS_PENDING row → record
`{name, mime, uri, complete=false}` in manifest (atomic rewrite) → write →
flip IS_PENDING=0 → record `complete=true`. AEB phase-1 DNGs follow the same
record-before-write rule inside their batch.

AEB phase split (results alive only in-process):
1. Spool 3 RAW (+ centre JPEG kept in memory, ≤32 MB existing bound).
2. Pair ready ⇒ build manifest from the 3 `TotalCaptureResult`s + characteristics
   ⇒ COMMITTED ("Captured").
3. In-process: read spooled frames back into direct buffers, write 3 DNGs +
   centre JPEG (look applied to JPEG), publish batch, update manifest outputs.
   `CaptureMemoryLane` released only after this (next shutter unblocks).
4. Worker: fuse HDR from spooled frames + manifest ⇒ publish (look applied).
   Kill in step 3 window ⇒ recovery publishes HDR only and marks DNG outputs
   `skipped: results lost (killed during capture)` — honest partial, never fake.

Night: steps 1–2 identical (no in-process output beyond commit); worker does
before-preview (single-frame, best-effort) → full merge → manual DNG → JPEG.

Thermal: worker checks `ThermalGuard` before claiming each job and between
jobs; at `THERMAL_STATUS_SEVERE`+ it pauses (state stays COMMITTED, UI says
why) and re-checks every 5 s. Existing guard thresholds unchanged.

Disk gate before capture: `StatFs` available ≥ burstBytes + 500 MB, else
Night/AEB refused with message; ordinary photos unaffected. Full queue
(≥2 pending) likewise refuses Night/AEB only.

## 5. Memory budget (12.5 MP, unchanged ceilings)

| Phase | Buffers | Peak |
|---|---|---|
| Night spool (capture) | disk only; ImageReader-owned image transient | **lower** than today (no 8×25 MB native hold during capture) |
| Night worker merge | native frames 8×25 MB (existing session) released pre-render; merged RAW 25 MB + RGBA 12.5 MB; reusable read buffer 25 MB (worker-owned, freed after job) | ≈176 MB ceiling **unchanged** (read buffer replaces the file-mapped/extra copies; counted, not hidden) |
| AEB phase 1 | 3×25 MB read-back buffers + DngCreator streaming | inside existing 189 MB |
| AEB worker fuse | 3 reusable buffers (75 MB) + half-res RGBA 12.5 MB | ≈189 MB unchanged |
| Look apply | in-place row strips on existing RGBA/bitmap; LUT ≤ 65³×3×2 B ≈ 1.65 MB packed (33³ ≈ 0.21 MB) | no new full-res planes |
| Portrait + look | existing bitmap + in-place look | ≈69 MB unchanged |

No `mmap` (frame reads are positioned `FileChannel.read` = pread into reusable
direct buffers). No full-resolution float planes anywhere.

## 6. UI state ownership (pass 7)

- `CameraController` (camera thread): session/capture/loupe/queue-begin state.
  Loupe flag lives in engine state; capture path clears it synchronously
  before building still requests (unit-tested pure transition).
- `DurableJobQueue` (application-scoped coroutine, IO dispatcher): jobs,
  worker, thermal pause, retry counting. Exposes `StateFlow<QueueUiState>`
  (pending count, per-job summaries, paused reason). Started from
  `CameraViewModel` init + onResume; lives at app-process scope via a
  singleton `get(context.applicationContext)`.
- `CameraViewModel`: forwards queue state, haptics, sound pref, look choice.
  Shutter haptic for Night/AEB awaits the click *before* posting shutter to
  the controller; suppressed while capturing/recording (checked on the
  controller-serialized snapshot in the view-model).
- Compose: screen root collects `engineState` only. `manualControls` is
  collected inside `ManualControlsPanel`/`Tools` subtrees; dial drag state is
  `remember`ed inside the dial, read only in its `Canvas` draw block, and sent
  upstream throttled to ≤1/frame (latest-wins). `RecompositionProbe` counters
  (root + preview host) increment via `SideEffect`; a DBG chip displays them.
  Level overlay keeps its existing draw-phase read pattern; snap haptic is
  driven by the pure `LevelSnapGate` tested on host.

## 7. Threat list

| Threat | Behaviour |
|---|---|
| Kill / swipe-away / force-stop mid-spool | No manifest ⇒ dir deleted on next start; nothing published. |
| Kill mid-merge / mid-publish | Manifest PROCESSING + recorded unfinished URIs ⇒ URIs deleted, output redone; attempts capped at 2 retries then FAILED-kept. |
| Low storage mid-spool | Spool write fails ⇒ capture aborted with error, uncommitted dir removed (capture never committed; user told). Pre-capture 500 MB gate prevents most cases. |
| Low storage mid-publish | Output write fails ⇒ attempt fails, pending row rolled back/deleted on recovery, retry cap applies. |
| Thermal SEVERE+ | Worker pauses between jobs with visible reason; capture-side guard unchanged. |
| Permission denial (camera) | Existing denied screen; queue recovery still runs (no camera needed) — jobs complete without camera permission. |
| Notifications denied | FGS notification silently absent; service + in-process work unaffected. |
| Camera disconnect mid-burst | Existing `detachRequests`/`abortCapture` path; spool dir uncommitted ⇒ removed, error shown. |
| FGS start refused (background limits) | Caught; in-process worker + next-start recovery cover durability. |
| FGS timeout (3 min shortService API34 / 6 h mediaProcessing) | Stop promptly in `onTimeout`; worker does not claim new jobs until service restarted/next foreground; current native merge is not cancellable mid-call (documented) but publish protocol keeps state consistent. |
| Corrupt/truncated manifest or frame | FAILED-kept with reason (manifest) / attempt failure (frame); never silent delete of a committed capture. |

## 8. Test plan (gate mapping)

- **Host C++ (`tests/look_test.cpp`, new, `-Wall -Wextra -Werror`, then ASan/UBSan):**
  identity LUT exact (incl. dither-off path bit-exact), grey ramp monotone,
  output ∈[0,1], no NaN, tetrahedral-vs-direct 99.9th-percentile ≤2.0 codes,
  grey-ramp step ≤2 codes pre-dither, Original passthrough byte-identical,
  alpha untouched, stride handling.
- **JUnit (camera-engine, host):** manifest codec round-trip + corruption;
  queue transitions incl. kill-at-each-state, truncated frame, duplicate
  recovery (URI delete+redo), full queue, low-disk gate, retry cap;
  `.cube` parser (valid, 1D reject, NaN, wrong rows, >16 MB, comma-decimal);
  LUT formulas (identity for Original-equivalent params, gamut, monotone grey);
  detent crossing counts + rate limit; level hysteresis (enter ±0.5°, re-arm
  >1.5° + 800 ms); shutter tier order table; touch mapping (both lenses ×
  sensor orientations 0/90/180/270 × zoom 1/2/4 × aspect crops, front mirror);
  loupe crop rect + restore-before-capture transition; before-cache LRU cap.
- **CI (GitHub):** `tools/verify.py`, native host tests, `gradle :app:assembleDebug
  :camera-engine:testDebugUnitTest lintDebug`, `zipalign -c -P 16 -v 4`, ELF
  PT_LOAD ≥0x4000 via verify.py APK check, no binaries, no INTERNET permission.
- **Device (NOT MEASURED):** checklist in `docs/m55-validation.md` §Pass-7.

Unverified items carried honestly: Night manual-DNG Lightroom parity,
RuntimeShader on-device behaviour, envelope-haptic device support/durations,
FGS timeout behaviour on One UI, dial frame pacing, loupe usefulness.
