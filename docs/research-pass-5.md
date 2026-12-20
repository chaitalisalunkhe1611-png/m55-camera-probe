# Pass 5 engineering report (host x86-64 unless noted)

## Scope and constraints

Public Camera2 IDs remain `0` (rear) and `1` (front), with the established 12.5 MP sensor bounds (`4080×3072` rear / `4096×3072` front) and 4K30 as the highest video mode. No device run was performed in this sandbox; no host result below is an SM-M556B measurement.

## Documentation and audio gate

- `docs/m55-validation.md` now says **on-device 12.5 MP capture** and **4K30 heat soak**.
- The historical hidden-ID/ID 37 / 50 MP probe branch in `Design Specification.md` is explicitly marked **dropped per constraints**; profile facts remain in `camera_profile_M55.md`.
- `AudioSourcePolicy.unprocessedSupported` now accepts only a case-insensitive literal `true`; `null`, empty, whitespace, and `false` do not select UNPROCESSED. Unit cases cover null, empty, false, true, and TRUE. The property probe remains unverified on the phone.

## Demosaic experiment — defer

Added a test-only half-resolution hybrid candidate: Hamilton–Adams green at R/B sites plus MHC 5×5 color-difference reconstruction. It reads the RAW source in-place with a four-Bayer-row halo and writes a maximum 64-row float RGB strip. Exact added strip output scratch: `3 × 2040 × 64 × sizeof(float) = 1,566,720 bytes` (1.494 MiB); the 4-row input halo is not copied. The candidate is **not connected to Night/AEB**.

Host x86-64 `-O3`, synthetic 64×64, PSNR against half-resolution truth:

| Scene | edge-directed quad PSNR | MHC 5×5 PSNR | HA-green + MHC chroma hybrid PSNR | Hybrid neutral false-chroma |
|---|---:|---:|---:|---:|
| Neutral slanted edge | 63.24 dB | 56.66 dB | 58.14 dB | 0.0018 (quad 0.0002) |
| Fine texture | 24.78 dB | 32.78 dB | 32.78 dB | 0.0000 |
| Saturated color edge | 44.86 dB | 30.46 dB | 34.26 dB | 0.0000 |
| ISO-6400-like noisy flat | 34.73 dB | 39.01 dB | 39.03 dB | 0.0000 |

**Verdict: defer.** Hybrid gains versus MHC on the neutral slanted edge (+1.48 dB), but is 5.10 dB below shipped quad and has 9× its neutral false-chroma metric; it fails the required neutral-edge regression and clean zipper/halo gate. Texture/noisy-flat gains do not compensate. Keep existing Night/AEB renderer unchanged pending a reconstruction that meets the neutral edge and color-edge checks. Scenes are synthetic, small, and not phone image quality evidence.

## LTM audit

No LTM tuning was justified by this audit. Synthetic 128×128 host output for the 4-level renderer:

- Bright-sign ring mean 124.53 vs far-field 127.07 DN (2.54 DN difference); ring extrema 123–126 DN. Regression bounds: mean delta ≤8 DN and ring range ≤32 DN.
- ISO-3200..6400-like noisy shadow field (σ=5 RAW DN) yielded 2.84 DN output-delta σ in 8-bit RGB-luma comparison to the clean render; bounded below 32 DN. This is a deterministic synthetic regression, not a sensor ISO calibration.
- `filmicTone(0)=0` and 4,000 samples over `[0,4]` are asserted monotonic and clamped to `[0,1]`.

## Portrait guided-filter speed / memory

The box filter now uses raw horizontal and vertical sliding sums with a single clipped-area normalization; a per-column integer count vector is removed. AArch64 has NEON vector add/subtract and normalization fast paths; host keeps scalar fallbacks. Dead `p` and `tmp` planes are released/reused for coefficient generation.

| Host synthetic 12.5 MP kernel | Before | After |
|---|---:|---:|
| Three-run median | 206.7 ms | 192.8 ms |
| Change | — | 13.9 ms faster (6.7%) |
| Guided-filter full-plane scratch estimate at 1020×765 quarter-resolution | 27 float planes / 84,272,400 B | 25 float planes / 78,030,000 B |
| Reduction | — | 2 planes / 6,242,400 B less (5.95 MiB) |

Existing Pass-4 portrait pins remained green: equal-luma edge bleed 17,984 vs 25,152 bilateral baseline; hair IoU 0.976, MAE 16.91; specular peak 255; f/1.4 corner/centre 0.937 and f/8 1.000. Host timings are not device latency, and the NEON path is not exercised by x86-64 tests.

## M55Perf telemetry

A pure Kotlin formatter emits one `M55Perf` logcat line after successful Night, AEB, Portrait, and Video/Pro Video saves. Fields include mode, lens ID, dimensions, frame count (video is an elapsed-time/FPS estimate), count of result frames with noise profiles, thermal status, exposure/ISO/EV100 when present, selected audio source, native merge+demosaic bridge elapsed time, native portrait elapsed time, used Java heap, and total process PSS. The merge+demosaic value is intentionally a combined bridge timer because the native renderer exposes no separate stage callback; unavailable values print `na`. Logging is local and adds no permission or network access.

### Clean SM-M556B checklist (not yet run)

- Install the green CI APK on Android 16; run rear ID `0` and front ID `1` only. Verify reported capture sizes do not exceed the profile bounds and video does not exceed 4K30.
- Capture Night, AEB and Portrait; record Video and Pro Video once muted and once with explicit microphone permission. Preserve `adb logcat -s M55Camera` and verify one single-line `M55Perf` event per successful capture.
- Check fields: correct mode/lens/resolution; Night/AEB frame count and `noiseProfiles=N`; thermal status; observed exposure/ISO/EV where present; `audio=none`, `CAMCORDER`, or `UNPROCESSED` matching the actual user setting/property; elapsed fields and heap/PSS values. Video frame count is an estimate, not encoded-frame inspection.
- Repeat lifecycle/thermal loop, review gallery outputs, confirm no permission prompts, uploads, frozen preview, stuck shutter or orphaned media. Do not mark any device row passed without the saved log and output inspection.
