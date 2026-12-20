# Pass-4 research & audit — SM-M556B night/portrait/video quality pass

Status: design truth for pass 4, written before production code (same discipline as
`docs/research-pass-3.md`). All camera/metadata facts are verified against the
`android16-release` AOSP sources and `report_full_redacted.txt`; all Kotlin/C++
API signatures used in pass 4 are checked against AOSP before landing (the
sandbox has no JDK — CI is the only Kotlin compiler).

Primary sources:

- [MHC04] H. S. Malvar, L.-W. He, R. Cutler, *High-quality linear interpolation
  for demosaicing of Bayer-patterned color images*, IEEE ICASSP 2004,
  [doi:10.1109/ICASSP.2004.1326587](https://doi.org/10.1109/ICASSP.2004.1326587).
- [He13] K. He, J. Sun, X. Tang, *Guided Image Filtering*, IEEE TPAMI 35(6):
  1397–1409, 2013 (ECCV 2010); color guidance §4 and the O(N) box-filter
  algorithm ([PDF](http://mmlab.ie.cuhk.edu.hk/pdf/pami12Guided%20Image%20Filtering.pdf)).
- [He15] K. He, J. Sun, *Fast Guided Filter*, arXiv:1505.00996 (subsample by s,
  upsample the (a,b) coefficient maps).
- [Hasinoff16] S. W. Hasinoff et al., *Burst photography for high dynamic range
  and low-light imaging on mobile cameras*, ACM TOG 35(6), art. 192, 2016
  ([dl.acm.org](https://dl.acm.org/doi/10.1145/2980179.2980254)): hybrid 2D/3D
  Wiener merge on 256² tiles, per-frequency robustness, fall back to the
  reference where the difference cannot be ascribed to noise (eqs. 6–7).
- [CDD-unproc] Android CDD §5.11 unprocessed audio
  ([source](https://android.googlesource.com/platform/compatibility/cdd/+/ad3d038/5_multimedia/5_11_unprocessed-audio.md))
  + [MediaRecorder overview](https://developer.android.com/media/platform/mediarecorder):
  UNPROCESSED is opt-in via `AudioManager.getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)`
  (null = unsupported); the documented fallback that avoids AGC/NS is
  `VOICE_RECOGNITION`; `RECORD_AUDIO` is the only permission required.
- [Cam2-meta] AOSP camera metadata spec for `android.statistics.lensShadingMap`
  (HAL3.3 update): the reported map is the **remaining** correction on top of
  whatever is baked into the RAW (`android.sensor.info.lensShadingApplied`);
  if shading is fully baked the map is all 1.0.

---

## 1. Pass-3 edge-case audits

### 1.1 Lens shading double-application — VERDICT: correct (applied exactly once)

Facts: `report_full_redacted.txt` (camera 0 static block) reports
`android.sensor.info.lensShadingApplied = [TRUE]` and
`android.lens.info.shadingMapSize = [17 13]`; `availableLensShadingMapModes [0 1]`.
Per [Cam2-meta], when `lensShadingApplied=TRUE` the RAW data already carries
partial-or-full shading correction and the reported map contains exactly the
*remaining* gain that still has to be applied to reach a shade-free image.
The M55 map entries are ≥ 1.0 (Camera2 `LensShadingMap.MINIMUM_GAIN_FACTOR`).

Pass-3 data flow:

1. `RAW_SENSOR` frames are copied byte-exact into the merge (packRaw strips
   row padding only) and byte-exact into `DngCreator` — **no shading gain is
   ever multiplied into the DNG output**.
2. Our JPEG/preview is rendered from RAW and multiplies the map **once**
   (`applyQuadShading`, gains ≥ 1 = remaining correction). Baked × remaining =
   full correction exactly once.
3. We never render JPEG from HAL-JPEG data, so the HAL's own shading pass can
   never combine with ours.

Caveat documented: if a future device reported `lensShadingApplied=FALSE`, the
same map then describes the *full* correction and applying it once is still
correct. Double application is only possible if the map were applied to
already-corrected *output* pixels — which this pipeline never does.

### 1.2 Dual-illuminant colour — REWORK: hard F1/F2 switch → mired interpolation

Device facts: `referenceIlluminant1 = [D65]` (6504 K), `referenceIlluminant2 =
[17]` (EXIF Std-A, 2856 K) with `forwardMatrix1/2` rational[9]/128. Pass 3
picked F1 vs F2 with a hard `blueGain >= redGain` test — a visible hue jump is
possible near the switch, and the direction is inverted relative to Camera2
`COLOR_CORRECTION_GAINS` multiplier semantics (a tungsten shot is corrected
with low-red / high-blue gains, which the old test labelled "daylight").
Pass 4 replaces the switch entirely; the JUnit pin was rewritten for the
corrected direction and both endpoints must reproduce the static matrices
exactly.

Replacement (applied in `ColorPipeline.kt`, the C++ side keeps consuming a
final 3×3 matrix):

1. Per-shot `COLOR_CORRECTION_TRANSFORM` stays first choice (unchanged).
2. Otherwise estimate the scene illuminant from the WB gains: the sensor-space
   illuminant is ∝ (1/red, 1/green, 1/blue); map through **F1** (documented
   circularity approximation) to XYZ, take xy, then McCamy (1992)
   `n=(x−0.3320)/(0.1858−y)`, `CCT = 449n³+3525n²+6823.3n+5520.33`.
3. Interpolate in **mired** space (1e6/K — the DNG reference-illuminant
   convention): `t = clamp((m − 153.75)/(350.14 − 153.75), 0, 1)`,
   `F = (1−t)·F_D65 + t·F_A`, then compose with the ICC XYZ-D50→sRGB matrix.
4. Guarded fallbacks: exactly one static matrix valid → use it (no blend);
   both invalid → per-shot or empty (unchanged pass-3 semantics).
5. Neutral verification (host test): F blends keep `(1,1,1) → |Δ| ≤ 0.02`
   neutral through the D50 chain at both endpoints and the midpoint.

WB clamp stays exact (0.5..4 per channel, green pair averaged, non-finite →
neutral defaults) — no behaviour change there.

### 1.3 Highlight clip chroma (magenta/green casts) — FIX: clip-aware chroma roll-off

Failure mode: one Bayer channel reaches `SENSOR_DYNAMIC_WHITE_LEVEL` while the
others still carry signal (a red flower at 1.2× white: R site pinned at white,
G/B live). Demosaic + WB + CCM then paint the blown region magenta/green.
Pass-3 renders this raw.

Design (both Night renderers and the AEB fused render):

- `quadClipFlags`: per quad, flag each channel whose **RAW site** is
  ≥ white − max(2, 0.2% of range) (hard clip, immune to demosaic overshoot).
- `highlightChromaRollOff(r,g,b,strengths)` in **white-balanced** linear
  space (after WB, before the colour matrix): for each flagged channel
  replace its value with the mean of the unflagged channels; if all three
  are flagged set all to (1,1,1) — exactly the neutral clip level in this
  space, so a fully blown region renders neutral white.
  This is **chroma roll-off, not radiance reconstruction** (honest label): the
  blown region renders neutral instead of coloured; its brightness comes from
  the surviving channels.
- AEB-specific rule: a channel is only flagged when **every** frame's sample
  for that pixel was clipped (`fuseBracket` writes a `clipPlane` while it
  already tests well-exposedness) — a highlight rescued by the 0.25× frame
  keeps its true colour; the pass-3 AEB highlight assert (fused ∈ 1250..1700)
  is untouched because the synthetic scenes are channel-neutral.
- Soft knee: roll-off strength ramps from 0 at (clip − 6% range) to 1 at clip,
  so the transition has no hard seam; real (unclipped) saturated colours below
  the knee are never desaturated.

### 1.4 Peak native RSS (12.5 MP, 8 GB device, exact byte accounting)

Constants: 4080×3072; frame u16 = 25,055,236 B (23.90 MiB); half-res preview
2040×1536; float plane at preview = 12,582,912 B (12.0 MiB).

| Phase | Live allocations | Bytes |
|---|---|---|
| Night capture (8 frames) | 8 × frame + ref/alt pyramids (6,266,880+1,566,720+391,680 B u16 each) + shift grid 8×128×96×2 B | 200,441,888 + 16,448,560 + 196,608 ≈ **217.1 MB** |
| Night render (after `frames.clear()`) | mergedRaw 25,055,236 + LTM: 3 planes × n0 (eShort0/eLong0/wShort0) + gS/gL/gW × 4 levels (12,484,800 px) + 3 up-temps at level-k + fused 195,840 + chromaDenoise u8 copy + out RGBA | 25.06 + 37.75 + 49.94 + up to 37.75 + 0.19 + 12.58 + 12.58 ≈ **175.8 MB** peak |
| AEB fusion | 3 frames 75.17 + 2 norm pyramids 16.45 + fusedRaw 25.06 + clipPlane (new, u8) 3.13 + LTM as above | ≈ **176 MB** (frames stay live during fusion; no `frames.clear()` equivalent — the 3 JPEG-size buffers dominate) |
| Portrait | RGBA in-place 49,939,200 + small/blurred 2×3,121,200 + prefix 16×1,021×765 = 12,457,440 + mask float ~0.8 MB | ≈ **69 MB** |

Verdict: bounded and safe on an 8 GB device even with the JVM at 256 MB (all
heavy buffers are direct/native). The new AEB clipPlane adds 3.13 MB (0.2%);
a future full-res RGBA render (50.11 MB) is affordable *only* strip-based — see §2.1.

---

## 2. Pass-4 upgrade research

### 2.1 Tiled full-resolution demosaic — GO: MHC in strips, ship behind quality A/B

- **MHC [MHC04]**: 5×5 gradient-corrected linear filters (trained MSE-optimal
  constants; the closed-form set G at R/B = [−1, 2, 4, 2, −1] cross /8 etc. is
  the standard shippable form, used by MATLAB `demosaic`). Single pass, no
  iteration → strip-friendly and NEON-able. RCD (Ratio Corrected Demosaicing,
  Paliy et al. 2008) is iterative (3+ passes over the neighbourhood) with
  better false-colour but ≈3× cost and a ring-buffer refactor; deferred.
- **Memory**: 5-row RAW window (40,320 B) → MHC per pixel → shade/WB/CCM/
  roll-off → LUT → RGBA row. **No full-res float plane is ever allocated**;
  the only full-res buffer is the u8 RGBA output (50,110,464 B = 47.8 MiB).
  LTM at full res would need ~10 full-res float planes (≈ 500 MB) → **blocked**;
  the full-res path reuses the half-res LTM **gain map** bilinearly upsampled
  per strip (12.6 MB), global filmic when LTM is off.
- **Decision (measured, `tests/night_test.cpp` Pass-4 block)**: the exact
  MHC kernels are landed as `demosaicMhc5x5` (per-site, strip-safe, no
  full-res float plane). A/B vs the shipped half-res `demosaicQuad`
  (MHC at the exact site, quad against its 2×2 ground-truth average):
  slanted neutral edge **MHC 54.95 vs quad 63.24 dB** (quad wins, and its
  false colour 0.0002 vs 0.0037); fine near-Nyquist texture **40.45 vs
  24.78 dB** (MHC +15.7); saturated red→blue edge **55.40 vs 44.86 dB**
  (MHC +10.5). Verdict: MHC wins 2/3 scenes decisively but regresses the
  pure neutral edge against the edge-directed quad. **Shipping deferred to
  the verified hybrid option** (edge-directed green à la `demosaicQuad` +
  MHC colour-difference reconstruction) in a strip driver — the blocker is
  the 8.3 dB neutral-edge regression of pure MHC, not memory or runtime.
  The primitive is pinned by tests and safe to build on.

### 2.2 Frequency-domain pairwise Wiener merge — PROTOTYPE, adopt only on measured wins

[Hasinoff16] merges 256² aligned tiles in the frequency domain with a hybrid
2D/3D Wiener filter: per frequency bin, alternate frames are admitted where
their difference from the reference is attributable to noise, and the reference
is used otherwise (their eqs. 6–7; our pass-3 Tukey gate is the spatial-domain
analogue of that fall-back rule). Prototype: per-tile 2D DFT (32×32 host
benchmark tiles), per-bin Wiener weights from the calibrated noise model,
pairwise ref+alt, with the reference fall-back on spectral disagreement.
A/B on: flat noise, high-contrast edge, fine texture, moving ghost — metrics
PSNR/SSIM vs ground truth, ghost residual, edge energy, host runtime. Adopt
into production **only** if it beats the pass-3 spatial merge (which shares its
noise model and gating) without memory or runtime blow-up; otherwise the
numbers live here and the spatial merge stays.

**Measured verdict (naive 2D DFT, 32×32 tiles, σ = 3/959, ref+alt pair):**

| Scene | pass-3 spatial | DFT-Wiener pairwise | runtime |
|---|---|---|---|
| flat noise | **51.85 dB** | 51.56 dB | 0.0 vs 19.7 ms |
| high-contrast edge | **52.21 dB** | 51.57 dB | 0.0 vs 19.7 ms |
| fine texture | **52.14 dB** | 51.52 dB | 0.0 vs 20.1 ms |
| moving ghost | **51.56 dB** | 49.68 dB | 0.0 vs 19.6 ms |

The spatial merge **wins every scene**; the ghost case is structural (a
moving object spreads across all frequency bins, so the per-bin noise
fall-back cannot localize motion the way the per-sample Tukey gate does).
Adopted: **keep the pass-3 spatial merge**; the DFT-Wiener prototype is
rejected as measured. (Honest caveat: the prototype uses a box-windowed
32×32 DFT with spectral leakage; a windowed FFT would close part of the
0.3-0.6 dB flat/texture gap but not the ghost deficit.)

### 2.3 Portrait alpha matting — GO: RGB guided filter on the trimap

Current matte post-processing is a joint bilateral (`feather()`), which weights
luma and per-channel distances heuristically; equal-luma colour boundaries can
bleed. [He13]'s guided filter with **RGB guidance** solves exactly this: the
local linear model q = a·I + b with 3×3 covariance solve preserves edges that
exist in *any* colour channel regardless of luma; the O(N) box-filter
algorithm is strip/parallel friendly; [He15] subsampling matches our existing
quarter-res working domain (fast guided filter = our scale-4 domain, r'=r/4).

Design: replace `feather()` with `guidedFilterRgb(matte, rgbGuide, r≈8
full-res ≈ 2 quarter-res, eps≈1e-3)` computed on the quarter-res
small/matte domain (float sliding-window box means, `parallel.hpp`, NEON for
the horizontal sums on aarch64 with scalar fallback), keep the disc-bokeh and
composite stages. Specular bokeh: keep the existing highlight-preserving
radiance weight; add a **subtle cat's-eye vignette** on the disc chords
(multiplicative falloff toward frame corners, ≤ 8% at the extreme corner,
mathematically a single `1 − k·ρ²` term — optional, only if artifact-free in
tests). Tests: hair-thin edge IoU/MAE vs ground-truth matte, equal-luma
colour-bleed metric (must improve over the bilateral baseline), highlight
brightness retention, NaN/no-subject, stride padding, timing microbenchmark.

### 2.4 Pro Video / Audio — GO: gated source selector + meter accuracy

- Gating (CDD [CDD-unproc] + MediaRecorder docs): `AudioManager
  .getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)` returns a non-null
  value iff the device exposes unprocessed capture to third-party apps; apps
  should verify before using `UNPROCESSED`, with `VOICE_RECOGNITION` the
  documented processing-free-ish fallback. `RECORD_AUDIO` is the only
  permission needed for UNPROCESSED itself.
- Implementation: pure-Kotlin `AudioSourcePolicy` (property value → chosen
  `MediaRecorder.AudioSource`: UNPROCESSED / CAMCORDER / VOICE_RECOGNITION) +
  a Pro Video settings toggle where supported; JUnit over the decision table.
  Exact M55 support is a **runtime property check** (the camera dump does not
  cover audio) — documented as unverified until device testing.
- Metering: `MediaRecorder.maxAmplitude` is a peak detector over a ~50 ms
  window (not RMS). Tighten: expose `AudioLevels.peakDbfs(amp)` =
  20·log10(amp/32767) clamped to [−60, 0] and a rolling `rmsDbfs` over the
  amplitude history with a documented window; JUnit pins the math (exact
  values at 32767, 1, 0). No MediaRecorder architecture change (two
  simultaneous mic clients are device-dependent — a documented limitation).

### 2.5 Architecture audit scope (CameraController)

Code-review audit of the 905-line `CameraController.kt` across the full
PHOTO → NIGHT → AEB → PORTRAIT → VIDEO → PRO VIDEO → FRONT transition matrix:
state machine reachability, `post {}` guard consistency (`!state.busy`),
listener/surface release symmetry, `FramePairer.check()` throw → cleanup
paths, and stale `requests`/`outputs` reuse after lens switches. Extract
helpers only where it strictly lowers risk; every finding is recorded in the
final report with file/line.

---

## 3. Go / no-go summary

| Item | Decision | Gate |
|---|---|---|
| Shading double-apply audit | No change needed (correct) | documented §1.1 |
| Mired interpolation F1/F2 | GO — replace hard switch | JUnit: endpoints exact, midpoint neutral ≤ 0.02 |
| Highlight chroma roll-off | GO — clip-aware, roll-off labelled honestly | night_test: zero magenta/green cast; AEB asserts unchanged |
| fuseBracket hardening | GO — drift/zero-variance/extreme scenes | night_test: finite outputs, no NaN |
| Tiled MHC full-res | GO prototype, ship only on A/B win + RSS budget | night_test A/B metrics + §1.4 table |
| DFT Wiener merge | PROTOTYPE, adopt only on measured win | night_test A/B, numbers recorded here |
| RGB guided filter portrait | GO — replaces feather() | portrait_test IoU/bleed/retention/timing |
| Cat's-eye vignette | GO if artifact-free (≤ 8% corner) | portrait_test brightness falloff check |
| Audio source selector | GO — property-gated, JUnit table | compile + JUnit; device property unverified |
| dBFS meter tightening | GO — pure math module | JUnit exact values |
| CameraController refactor | Audit-first, extract only low-risk helpers | CI + report findings |
