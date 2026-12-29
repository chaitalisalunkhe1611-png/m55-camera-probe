# Pass-5 research & audit — SM-M556B quality pass (hybrid demosaic, AEB deghost, aberration gating)

Status: design truth for pass 5, written before production code (same discipline as
`docs/research-pass-3.md` / `docs/research-pass-4.md`). Pass 4 already shipped: mired
F1/F2 blending, clip-aware chroma roll-off, RGB guided-filter matte, audio-source
gating + dBFS metering, and the MHC-vs-quad demosaic A/B. This pass builds only on
what pass 4 measured and deferred; nothing from pass 4 is redone.

Primary sources (all free / permissive; no code imported):

- [MHC04] H. S. Malvar, L.-W. He, R. Cutler, *High-quality linear interpolation for
  demosaicing of Bayer-patterned color images*, IEEE ICASSP 2004
  ([Stanford PDF](https://web.stanford.edu/class/ee367/reading/Demosaicing_ICASSP04.pdf)):
  5×5 gradient-corrected linear filters (α=1/2, β=5/8, γ=3/4), +5.5 dB over bilinear;
  gradient-based predecessors (Laroche–Prescott, Hamilton–Adams) are cited there for
  the directional-green + colour-difference structure this pass adopts.
- [IPOL-MHC] *Image demosaicking* review, IPOL 2011
  ([PDF](https://www.ipol.im/pub/art/2011/g_mhcd/article.pdf)): MHC sharper than
  bilinear but not as sharp as Hamilton–Adams on hard edges; colour-difference
  reconstruction exploits slow spatial variation of R−G / B−G.
- [Mertens07] Mertens, Kautz, Van Reeth, *Exposure Fusion*, Pacific Graphics 2007
  ([PDF](https://web.stanford.edu/class/cs231m/project-1/exposure-fusion.pdf)):
  contrast × saturation × well-exposedness weights, Laplacian-pyramid blending.
- [Hasinoff16] Hasinoff et al., *Burst photography for HDR and low-light imaging on
  mobile cameras*, ACM TOG 35(6) 2016: fall back to the reference wherever an
  alternate disagrees by more than noise (their §5, eqs. 6–7 semantics).
- [GAT] Generalized Anscombe Transform for Poisson–Gaussian noise
  ([deepinv docs](https://deepinv.org/auto_examples/physics/demo_anscombe.html);
  Makitalo & Foi, *Optimal inversion of the generalized Anscombe transformation*,
  IEEE TIP): `z = 2√(γy + 3γ²/8 + σ²)` stabilizes variance to ≈γ² so a Gaussian
  denoiser can run in the transformed domain.
- [Cam2-aberr] AOSP `android16-release` CaptureRequest/CaptureMetadata:
  `COLOR_CORRECTION_ABERRATION_MODE` with OFF=0 / FAST=1 / HIGH_QUALITY=2;
  HIGH_QUALITY "may reduce capture rate", FAST "will not slow down capture rate
  relative to sensor raw output"
  ([CaptureRequest.java](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureRequest.java)).
- [Cam2-dist] AOSP `LENS_DISTORTION` (5-float [k1,k2,k3,p1,p2], focal-length
  normalized) and `DISTORTION_CORRECTION_MODE` keys; correction is an ISP/resampling
  operation driven by those coefficients.

---

## 1. Hardware/metadata checks against `report_full_redacted.txt`

| Fact | Evidence (camera 0 / camera 1 blocks) | Consequence |
|---|---|---|
| `android.lens.distortion` = `[0 0 0 0 0]` on **both** lenses | lines 2558 / 3401 | Any distortion warp driven by these coefficients is the identity map. NO-GO (§2.5). |
| `android.lens.intrinsicCalibration` rear `[2885.42, 2885.42, 2040, 1536, 0]`, front `[3090.16, 3090.16, 0, 0, 0]` | lines 2564 / 3407 | Front principal point is `(0,0)` — not a usable optical centre. Independent confirmation that the static geometry metadata on this firmware is placeholder-grade outside the rear focal pair. |
| `android.distortionCorrection.availableModes` is **absent** from both static blocks (no such key line in 1754–3438) | full-block grep | The HAL does not advertise an ISP distortion-correction mode to request either. |
| `android.colorCorrection.availableAberrationModes = [0 1 2]` on both lenses | lines 1764 / 2621 | OFF/FAST/HIGH_QUALITY aberration (lateral-CA) correction is advertised on both public cameras. GO for single-frame stills only (§2.4). |
| `android.sensor.info.supportedHardwareLevel = [3]` both lenses | lines 2548 / 3391 | Legacy-class HAL: aberration default is device-chosen; explicitly requesting FAST/HIGH_QUALITY on stills is the only controllable lever. Burst/preview rates must not be risked (§2.4). |
| `android.lens.poseTranslation` rear `[-0.0106,-0.0021,0]`, front `[0,0,0]` | lines ~2561 / ~3404 | No usable stereo baseline between IDs 0/1 for depth; portrait stays single-camera matte+blur (unchanged). |

## 2. Candidate upgrades — measured prototypes first, then decisions

All prototype numbers below are host (x86-64, g++) synthetic-scene measurements with
known ground truth, same harness style as pass 3/4. They are **not** phone timings.

### 2.1 Hybrid demosaic — GO (half-res quad), NO-GO (shipping full-res output this pass)

Pass 4 (§2.1) left the verified hybrid as the successor to pure MHC: edge-directed
green à la `demosaicQuad` + MHC colour-difference reconstruction, because pure MHC
regressed the neutral slanted edge by 8.3 dB (54.95 vs the quad's 63.24 dB, even-site
sampling, `tests/night_test.cpp` pass-4 block — reproduced byte-identical on this
machine: MHC 54.95 / quad 63.24 slanted, 40.45 / 24.78 texture, 55.40 / 44.86
saturated).

Prototypes measured for pass 5 (64×64 CFA scenes, half-res quad output scored
against the 2×2-block ground-truth average the shipped renderer represents;
the shipped-code A/B in `tests/night_test.cpp` reproduces v0/v5 for the
slanted/texture/saturated/smooth scenes at 63.24→66.89 / 24.78→31.94 /
44.86→49.97 / 49.58→57.69 dB):

| Variant | Slanted edge | Fine texture | Saturated edge | Smooth colour | Gray stripes 4 px / 2 px (clean) |
|---|---|---|---|---|---|
| v0 production quad (pass 4) | 63.24 | 24.78 | 44.86 | 49.58 | 73.68 / 78.02 |
| v2 HA green + 4-site green block avg, own-site diffs | 63.77 | 31.74 | 49.40 | 46.68 | 70.32 / 71.68 |
| **v5 v2 + correctly-centred bilinear colour-diffs** | **66.89** | **31.94** | **49.97** | **57.69** | 70.36 / 71.65 |

Notes on the design that the measurements forced:

- **Hamilton–Adams directional green** replaces the plain directional bilinear in
  the existing quad green estimator: `gH = (G_L+G_R)/2 + (C − (C_{L2}+C_{R2})/2)/2`
  (and the vertical twin), soft-blended by the same DH/DV indicators the quad
  already computes, with squared confidence weights `(dv²+1, dh²+1)` (measured
  ≥ linear weights on every scene; clean slanted edge 66.89 dB (vs 64.62 with linear weights, 63.24 pass-4 quadr)).
- **Block green = average of the two native G sites and the two HA estimates** at
  the R/B sites. The block-average ground truth contains green at all four sites;
  the production quad's native-only average is what capped texture at 24.78 dB.
- **Colour-diffs must be interpolated to the block centre with correct bilinear
  weights** on the spacing-2 R/B lattices: own site 9/16, the two edge neighbours
  3/16 each, the far corner 1/16. Equal ¼ weights are off-centre by half a sample
  and measured *worse* than own-site diffs on the smooth-colour scene
  (46.65 vs 46.68 dB, and ~11 dB vs the correctly weighted 57.69) — the single
  most important detail in this upgrade.
- Extra MHC native-Laplacian correction terms (γ=¾, β=⅝) on top of HA green were
  measured **harmful** (full-res prototype: slanted 53.52 vs 61.56 dB for pure
  HA+colour-difference) — HA already carries the second-order correction; adding
  MHC's double-counts it. Not adopted.
- Clean Nyquist stripes regress (78.02 → 71.65 dB at 2 px period) but from an
  absolute floor of 71.7 dB (≈¼ DN RMS — u16 quantization territory), and at the
  realistic post-merge noise level (σ=3 DN) the hybrid *wins* stripes too
  (53.84 vs 49.47 dB). Accepted: the shipped renderers only ever see merged RAW.
- Full-res HA+colour-difference (all-site sampling) measured 61.56 dB slanted /
  25.68 texture / 56.84 saturated, vs all-site MHC 52.54 / 25.50 / 22.78 — the
  hybrid full-res primitive is sound, but **shipping full-res JPEG output this
  pass is NO-GO**: the Kotlin side would hold a 50.11 MB direct RGBA buffer plus
  a 50.11 MB ARGB `Bitmap` (plus a second rotated copy when orientation ≠ 0)
  while the 25.06 MB merged RAW is still live — a ~175–225 MB transient on top
  of preview surfaces, outside the §1.4 budget discipline, with no device to
  verify the 12 MP JPEG-encode path. Gate for a future pass: on-device RSS
  ≤ 220 MB peak including the rotated-bitmap copy, verified on SM-M556B.
  The half-res hybrid needs **zero** new allocations (same 5×6 RAW window the
  quad already reads; RSS table §1.4 unchanged).

**Decision: GO** — replace `demosaicQuad` internals with v5 (HA green with squared
soft weights + 4-site block green + centred bilinear colour-diffs). Signature,
callers (Night LTM/filmic, AEB render) and buffers unchanged. Acceptance gates
(host test): slanted ≥ 63.24 dB (pass-4 quad baseline), texture ≥ +5 dB over the
replicated pass-4 quad, saturated ≥ baseline, false-colour on the neutral scene
≤ 0.001, constant-frame neutrality exact, no regression on the pass-3 zipper and
pass-4 highlight asserts (existing blocks).

Measured after implementation (production code, replicated pass-4 quad in the
test): slanted 63.24 → **66.89 dB**, texture 24.78 → **31.94 dB** (+7.16),
saturated 44.86 → **49.97 dB** (+5.11), smooth colour 49.58 → **57.69 dB**
(+8.10), neutral false-colour 0.0002 → **0.0001**. Host runtime per
1024×768 single-thread pass: 3.1–5.5 ms (pass 4) → ~22–29 ms (pass 5) across
runs — roughly 5× the old quad's demosaic cost, before the renderers' 4-thread
`parallel()` split; the renderers call demosaic once (filmic) or twice (LTM)
per output pixel, so budget ~0.5 s extra on-device Night processing. Accepted
for +7 dB texture; the interior fast path (unchecked taps when the full
8×9 window is in-bounds) is math-identical and included.

### 2.2 AEB fusion — GO (coherent patch deghost gate + chroma-denoise parity)

Audit of shipped `fuseBracket` (`night_merger.cpp`): exposure normalization by
measured units, alignment on exposure-normalized frames clipped to the reference
white (prevents clipped-block mismatches), per-sample noise-aware Tukey gate
(skipped when the reference sample is invalid), Mertens-style
well-exposedness × inverse-variance weights, multi-frame clip plane for the
renderers. What is missing:

1. **No spatial-coherence term in the deghost gate.** A moving region whose offset
   is coherent but smaller than the per-sample Tukey cutoff (≈29 DN at the test
   noise level) leaks: measured baseline ghost residual **8.91 DN** for a 14 DN
   moving square and 4.33 DN at 29 DN (256×192 synthetic, σ=3 DN/frame), where the
   existing pass-3 test only probes a 0.8-radiance square (residual 0.0 DN).
2. **No chroma denoise on the AEB output.** The Night JNI calls `chromaDenoise`
   after rendering; the AEB JNI does not — the fused companion JPEG keeps the
   long frame's amplified shadow chroma noise that Night mode suppresses.

Fixes (both bounded, both testable against the numbers above):

1. **8×8 patch-coherent gate:** inside each 32×32 fusion tile, accumulate
   Σdiff and Σ(varRef+varAlt) over each 8×8 sub-block per alternate frame
   (the alternate is sampled once extra — fusion-inner-loop cost only).
   Block z = mean(diff) / √(mean(var)/N); multiply the alternate's weight by
   Tukey(z)² with the same 4.685 cutoff, only where the reference is valid
   (same condition as the per-sample gate, so highlight rescue is untouched).
   Noise-only disagreement averages to z≈0 (no false rejection, static-scene
   fusion gain preserved); coherent motion at 14 DN gives z≈18 → rejected.
   This is the spatial-domain analogue of Hasinoff's per-frequency
   fall-back-to-reference and of Pece–Kautz bitmap deghosting.
2. **Chroma parity:** call the existing `chromaDenoise` in the AEB JNI after
   `fuseBracket`, exactly as the Night JNI does. Cost: one half-res RGBA copy
   (12.58 MB transient). AEB peak RSS 176 → ≈189 MB, inside budget (§3).

Acceptance gates: moderate-ghost residual ≤ 2 DN at both probe deltas (baseline
8.91 / 4.33); existing asserts unchanged (highlight core 1250–1700 DN, flat-core
MSE < 0.75× reference, deghost square < 30 DN, drift/extreme scenes finite);
AEB JNI chroma variance < 0.5× the undenoised core render on a chroma-noise scene.

Measured after implementation (host, `tests/night_test.cpp` pass-5 blocks):
ghost residual **0.02 DN** at 14 DN delta and **0.00 DN** at 29 DN (baseline
8.91 / 4.33); static-region MSE 9.2 → 0.8 (fusion gain intact); the pre-existing
flat-core assert improved 6.1 → 4.7 MSE and the 3%-drift scene went 4.7 → 0.0 DN
(the gate correctly rejects the drifted alternate); AEB chroma spread through
the JNI wrapper 0.53 → 0.24 (0.45×) at full sensor size. Acceptable extra cost:
one extra alternate sampling pass inside `fuseBracket` (host AEB scenes ran
in the same wall time as pass 4 within noise).

### 2.3 Night luma denoising (VST) and edge-aware sharpening — NO-GO this pass

- **VST luma denoise:** the Generalized Anscombe prototype (heteroscedastic
  σ²=0.08y+9 luma, 5×5 bilateral in the stabilized domain) measured 43.06 dB vs
  41.15 dB plain bilateral vs 36.09 dB noisy — real but measured in the
  *single-frame* regime. The shipped pipeline denoises by burst averaging first
  (residual σ ≈ σ/√N, signal-dependent weights already applied), and the
  renderers have no calibrated residual-noise model in display space (LTM ratio
  gain up to 4.5× varies per pixel). Shipping a fixed-parameter display-domain
  VST would be tuning blind. Deferred until an on-device ISO ladder can supply
  the residual model; the RAW-domain per-CFA GAT (using the existing
  `SENSOR_NOISE_PROFILE` a_c/b_c) is the documented future shape.
- **Edge-aware unsharp:** LTM already boosts the fine Laplacian band (×1.08).
  A plain unsharp prototype on a blurred step measured 30.17 dB vs the sharp
  step reference against 29.73 dB unsharpened — a negligible 0.4 dB proxy gain
  before halo/noise costs, on the path (filmic) that is explicitly the
  low-processing fallback. NO-GO until device samples exist to tune against.

### 2.4 Lateral chromatic aberration — GO (single-frame stills only)

`availableAberrationModes=[0,1,2]` on both lenses (§1). AOSP: HIGH_QUALITY may
reduce capture rate; FAST must not. The ISP aberration correction only affects
ISP-rendered outputs (JPEG/preview); `RAW_SENSOR` frames and our own RAW renders
are untouched either way, so this cannot harm Night/AEB DNGs. Design:

- Pure gate in `CaptureMetadata`: `aberrationMode(availableModes, keyAvailable,
  singleFrameStill)` → 2 if HIGH_QUALITY advertised, else 1 (FAST) if advertised,
  else null; null whenever not a single-frame still or the request key is absent.
- `LensCapabilities.stillAberrationMode` resolves the lens-level answer once;
  `CameraRequests.apply` sets `COLOR_CORRECTION_ABERRATION_MODE` only when
  `still && burst == null` (PHOTO/PORTRAIT single captures). Bursts (Night/AEB,
  frame-rate sensitive) and all preview/video requests never carry it.

Acceptance: JUnit decision table (mode/key/still matrix); compile in CI is the
only Kotlin verification available in this sandbox (no JDK — see §4).

### 2.5 Lens distortion correction — NO-GO (evidence)

Coefficients are identically zero on both cameras and no
`distortionCorrection.availableModes` key is advertised (§1); the front
principal point is `(0,0)`. A corrective warp would either be identity (wasted
resampling blur) or driven by invented coefficients (forbidden). Rejected
explicitly; revisit only if a future firmware reports non-zero coefficients.

### 2.6 Audio source tiering — NO-GO (keep shipped policy)

Pass 4 shipped property-gated UNPROCESSED vs CAMCORDER. Adding a
VOICE_RECOGNITION middle tier honours the "clean mic" toggle intent on devices
without the UNPROCESSED property, but VOICE_RECOGNITION is documented for speech
recognition (mono, processing tuned for voice), and a failed `prepare()` there
would fail the whole recording with no retry path in `VideoRecorder`. Without a
device to verify prepare success rates, the tier is unverifiable risk for
cosmetic gain. Keep pass-4 policy; recorded here as an explicit rejection.

### 2.6b Portrait guided-filter retune — NO-GO (scale caveat), regression pins added

A (radius, eps) sweep of `guidedMatte` on the existing portrait-test scenes
(96×64 domain) is monotonic: r=16/eps=1e-4 beats the shipped r=8/eps=1e-3 on
equal-luma bleed (10816 vs 17984) *and* hair IoU/MAE (0.998/12.93 vs
0.976/16.91). But the production domain is quarter-res of 4080×3060
(1020×765) — ~10× wider — and the trimap ramp width does not scale with the
test scene, so the sweep optimum does not transfer by construction. Shipping
it would be blind tuning. The shipped settings are instead pinned numerically
in `tests/portrait_test.cpp` (bleed ≤ 18500, IoU ≥ 0.97, MAE ≤ 17.5) so any
future device-tuned retune must beat recorded numbers explicitly.

### 2.7 CameraController audit — no change

Re-audited the mode-transition matrix against AOSP session semantics
(`CameraCaptureSession.close()` is idempotent/asynchronous; in-flight work
completes; surfaces must not be reused until `onClosed`): the shipped
`retireSession`/`draining` drain with 2.5 s timeout, identity-checked callbacks
(`target === outputs`, `session === target.session`), `post {}`+`released`
guards, and busy-gated UI actions already implement these rules. `changeMode`
retires the session only on still↔video family changes and refreshes the
repeating request otherwise. No surgical fix identified; `CameraController.kt`
is intentionally untouched this pass (the aberration change lands in
`CameraRequests`/`DeviceProfile`, covered by the same audit).

## 3. RSS accounting (12.5 MP, per docs/research-pass-4.md §1.4 method)

| Phase | Change in pass 5 | Peak |
|---|---|---|
| Night render | hybrid quad: no new buffers | ≈175.8 MB (unchanged) |
| AEB fusion | + patch-gate aggregates (16 sub-blocks × 2 frames × 2 floats — stack) + chroma copy 12.58 MB | ≈176 → **≈189 MB** |
| Portrait | untouched | ≈69 MB (unchanged) |

All within the ~180–220 MB budget. No full-res float plane anywhere; the only
full-res buffers remain the existing u16 RAW frames.

## 4. Verification honesty

This sandbox has **no JDK/Android SDK**: Kotlin is verified by CI
(`.github/workflows/build-apk.yml` compiles with the locked toolchain and runs
`:camera-engine:testDebugUnitTest`). Host C++ tests are compiled locally with
g++ 12.2 and a minimal stub `jni.h` in /tmp (the sandbox lacks the JDK header;
CI uses the real one — the stub only declares the five JNI entry points
`night_merger.cpp` touches, with their real signatures). Exact commands and
pass/fail are reported in the delivery summary; nothing is claimed that was
not run.

## 5. Go / no-go summary

| Item | Decision | Gate |
|---|---|---|
| Hybrid quad demosaic (HA green + centred CD) | GO — replaces `demosaicQuad` internals | night_test pass-5 block: slanted ≥63.24 dB, texture +5 dB vs replicated pass-4 quad, saturated ≥ baseline |
| Full-res JPEG output shipping | NO-GO (pass 5) | needs on-device RSS ≤220 MB incl. rotated bitmap |
| MHC Laplacian correction on top of HA | NO-GO (measured harmful) | prototype regression recorded §2.1 |
| AEB 8×8 coherent deghost gate | GO | ghost residual ≤2 DN at 14/29 DN deltas; all pass-3/4 AEB asserts unchanged |
| AEB chroma-denoise parity | GO | JNI chroma variance <0.5× core render; RSS +12.58 MB |
| VST luma denoise | NO-GO (deferred) | needs device residual-noise model |
| Edge-aware unsharp | NO-GO | 0.4 dB proxy gain; LTM band already ships |
| Aberration HIGH_QUALITY (single stills) | GO — gated, bursts/preview untouched | JUnit decision table; CI compile |
| Distortion correction | NO-GO (evidence) | zero coefficients, no advertised mode |
| VOICE_RECOGNITION audio tier | NO-GO | unverifiable prepare risk |
| CameraController refactor | NO-GO (audit clean) | §2.7 |
| Portrait guided retune | NO-GO (scale caveat) | sweep wins only on 10×-smaller domain; behaviour pinned in portrait_test |
