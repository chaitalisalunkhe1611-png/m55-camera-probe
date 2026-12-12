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
