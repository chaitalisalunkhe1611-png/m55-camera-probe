# Research pass 3 — primary sources and go/no-go decisions

Research recorded before pass-3 production changes. Target remains public Camera2 IDs 0/1 on
SM-M556B (Android 16 / SDK 36). This pass upgrades the Night/RAW pipeline (sub-pixel alignment,
per-frame dynamic black level, calibrated color, render-time lens shading), implements real AEB
bracket fusion, and adds quantitative host metrics. Everything below distinguishes what the
sources state from what CI can prove.

## 1. HDR+ / Night Sight alignment and merge

- Hasinoff et al., *Burst Photography for High Dynamic Range and Low-Light Imaging on Mobile
  Cameras* (SIGGRAPH Asia 2016) — hierarchical coarse-to-fine tile alignment on downsampled
  grayscale with L1/L2 tile distances, then per-tile **pairwise 2D DFT temporal Wiener merge**;
  16×16 tiles (32×32 in dark scenes), robustness weights from noise estimates. Hosted summary of
  the algorithm plus the official supplement's sub-pixel method: [IPOL 2021/336](https://www.ipol.im/pub/art/2021/336/article_lr.pdf)
  (*An Analysis and Implementation of the HDR+ Burst Denoising Method*).
- **Sub-pixel refinement (exact method):** fit a bivariate quadratic
  `D²(u,v) ≈ ½ [u v] A [u v]ᵀ + bᵀ[u v] + c` to the 3×3 window of the distance surface around the
  integer minimum, take `µ = −A⁻¹b`, and accept only when `||µ|| ≤ 1` (flat/noisy surfaces make
  the fit unreliable). Same source warns: sub-pixel vectors on downsampled Bayer-to-gray can point
  at *different CFA channels* and cause color shifts — the merge must therefore interpolate only
  within same-color Bayer neighbors (distance 2), never across colors.
- **Decision (GO):** implement the quadratic fit at every pyramid level (accepted `µ` folded into
  the propagated shift), and make the merge sample alternates with same-CFA bilinear taps at even
  full-res offsets. All four interpolation taps keep the output pixel's CFA color, so Bayer phase
  stays exact while the shift becomes continuous. Interpolation variance factor `(1−t)²+t²` is
  folded into the noise gate.
- **Decision (DEFER, with reasons):** the pairwise 2D DFT Wiener merge of Hasinoff et al. Its
  measured benefit is robustness to *residual* misalignment per spatial frequency. Sub-pixel
  alignment plus the existing signal-dependent Tukey/inverse-variance merge (pass 2) addresses the
  same failure mode at far lower artifact risk; a hand-rolled FFT merge cannot be visually tuned
  without a physical SM-M556B and would arrive unverified. The existing robust merge is labelled
  honestly (variance-weighted fusion), not "Wiener". A future pass can add per-tile DFT blending
  once on-device tuning is possible; 32×32 Bayer tiles at full res would be the unit.

## 2. Calibrated DNG-style color pipeline

- Android 16 AOSP [CaptureRequest.java (`android16-release`)](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureRequest.java),
  `COLOR_CORRECTION_MODE`/`GAINS`/`TRANSFORM` blocks: the ISP color path is **(1)** 4-channel WB
  gains `[R, G_even, G_odd, B]` applied in the Bayer domain, **(2)** a 3×3 matrix
  `M = [I0…I8]` applied after demosaic mapping white-balanced sensor RGB to **linear sRGB**
  (`r' = I0r + I1g + I2b`, rows 2/3 likewise). In FAST/HIGH_QUALITY modes the result still
  reports "roughly correct" gains+transform — switching to TRANSFORM_MATRIX with them reproduces
  the same white point. Element values in `[−1.5, 3.0]` are guaranteed un-clipped.
- `report_full_redacted.txt` (camera 0 static block, lines 2484–2524) exposes the full static
  calibration set: `referenceIlluminant1 = D65`, `referenceIlluminant2 = 17` (Standard A),
  `calibrationTransform1/2`, `colorTransform1/2`, **`forwardMatrix1/2`**, plus per-frame
  `dynamicBlackLevel`/`dynamicWhiteLevel` and `neutralColorPoint` in results.
- DNG forward matrices map **white-balanced** sensor RGB → CIE XYZ; the standard XYZ→linear-sRGB
  matrix (IEC 61966-2-1, D65) then completes the render chain — the same math `DngCreator`
  consumers apply, so Night JPEG colorimetry can match the saved DNG.
- **Decision (GO):** the Night/AEB renderer gets a real calibrated chain: per-shot
  `COLOR_CORRECTION_GAINS` + `COLOR_CORRECTION_TRANSFORM` when valid (finite, entries within
  `[−4, 8]`), else static `SENSOR_FORWARD_MATRIX1/2` (heuristic: F1/D65 when the shot's blue gain
  ≥ red gain, F2/Standard-A otherwise) composed with XYZ→sRGB, else identity fallback with a log
  line. Filmic/LTM then operates on true linear sRGB. No claim of full ICC/gamut mapping; values
  are clipped to display range by the existing tone curve.

## 3. Demosaicing

- Malvar, He & Cutler (ICASSP 2004) [link](https://www.microsoft.com/en-us/research/publication/high-quality-linear-interpolation-for-demosaicing-of-bayer-patterned-color-images/):
  phase-dependent 5×5 linear filters, +5.5 dB over bilinear, no nonlinear artifacts. RCD
  (Sanz Rodríguez, [RCD-Demosaicing](https://github.com/LuisSR/RCD-Demosaicing)) reduces
  overshoot via ratio-corrected green; recent comparative measurements
  ([arXiv 2611.20854](https://arxiv.org/pdf/2611.20854)) show fast-tier MHC within ~1–2 dB PSNR
  of edge-aware methods and leading on ΔE among linear methods.
- **Decision (KEEP current half-res edge-directed path for pass 3, with a concrete upgrade
  plan):** Night output stays half-res to bound the working set (documented limitation). The
  current edge-directed green + color-difference reconstruction already matches the
  colour-difference tier (~29 dB class on synthetic benchmarks). A full-res MHC reconstruction
  needs either a 4080×3072×3 float RGB plane (~147 MB at float32, unacceptable next to the
  200 MB burst) or a tiled implementation; a **tiled MHC (5×5, tile + 2-px apron) in uint16/int32
  intermediate space** is the go-forward design for the next pass and can be evaluated with the
  new PSNR/zippering harness added here. Do not relabel the half-res path as MHC.

## 4. True AEB bracket fusion and deghosting

- Mertens, Kautz & Van Reeth (Pacific Graphics 2007) exposure fusion: contrast × saturation ×
  well-exposedness weights with multi-scale blending — avoids HDR reconstruction and secondary
  tone-map halos. Deghosting literature (Gallo et al. deviation from exposure ratio;
  Pece & Kautz [BMD](https://jankautz.com/publications/BMD_CVMP10.pdf) median-threshold bitmaps;
  patch-correlation fusion [ScienceDirect](https://www.sciencedirect.com/science/article/abs/pii/S0020025516319053))
  consistently uses the **middle exposure as reference** and rejects pixels whose
  exposure-normalized deviation exceeds a threshold, falling back to the reference.
- **Decision (GO, as a labelled fusion — not a radiance-recovering HDR):** implement real bracket
  fusion of the three captured RAW frames: exposure normalization by measured
  `SENSOR_EXPOSURE_TIME × SENSOR_SENSITIVITY`, alignment to the 0 EV frame with the existing
  sub-pixel tile aligner, noise-aware Tukey deghosting against the reference (noise profile
  scaled by exposure), and well-exposedness-weighted fusion in linear space (short frame rescues
  highlights, long frame lifts shadows), tone-mapped by the existing LTM/filmic. Output is a
  genuinely fused multi-exposure JPEG (`…_HDR.jpg`); the three DNGs and the centre ISP JPEG are
  **always** kept. This is exposure fusion of real brackets — not a 3-frame Debevec radiance map,
  no float EXR, no claim of recovered absolute radiance.
- Invalid/failed frames degrade to the unchanged current behaviour (3 DNG + centre JPEG).

## 5. Per-frame sensor metadata

- `SENSOR_NOISE_PROFILE` (pass 2) plus **`SENSOR_DYNAMIC_BLACK_LEVEL`** (4 per-CFA floats) and
  `SENSOR_DYNAMIC_WHITE_LEVEL` are in camera 0's per-frame result keys
  (`report_full_redacted.txt` lines 1882/1906). The M55 static `blackLevelPattern` is uniform
  `[64,64,64,64]`, but dynamic values can drift with temperature; cross-frame offsets bias a
  weighted merge.
- **Decision (GO):** `nativeAddFrame` accepts the timestamp-paired 4-channel dynamic black level
  and white level; the merge shifts each alternate into the reference's black space
  (`alt − blackAlt + blackRef`, per CFA channel) before weighting and uses per-frame black in the
  noise normalization. Timestamp pairing already exists in `FramePairer`; reuse it.

## 6. Lens shading

- `availableLensShadingMapModes = [OFF, ON]` (line 2542) and `STATISTICS_LENS_SHADING_MAP_MODE`
  is an allowed request key (line 1883) on camera 0; `lensShadingApplied = TRUE` means processed
  outputs are corrected, while `RAW_SENSOR` stays uncorrected and `DngCreator` embeds the
  per-request map as DNG opcodes.
- **Decision (GO, render-only):** request `STATISTICS_LENS_SHADING_MAP_MODE = ON` for Night/AEB
  stills and apply the timestamp-paired map's channel gains at **JPEG render time** (bilinear
  interpolation of the low-res gain grid). The merged RAW/DNG buffer stays uncorrected so
  DngCreator's opcode list cannot double-correct. Missing/invalid maps silently skip correction.

## 7. Video/audio (pass-3 scope)

- **Decision (NO CHANGE this pass):** `UNPROCESSED` vs `CAMCORDER` mic selection and waveform HUD
  improvements are deferred; pass-2 gates (dBFS peak metering, muted-by-default, no second mic
  client) remain. No new video claims.

## Honesty ledger for this pass

- Sub-pixel alignment + same-CFA interpolation: exact algorithm above; host-measurable error.
- Calibrated color: Camera2-documented math; ΔE measured against the same matrix chain on host.
- AEB `_HDR.jpg`: multi-exposure fusion of real brackets with documented weights; **not**
  Debevec/HDR10/log/10-bit, and the 3 DNGs remain the editing source of truth.
- All metrics in the report are synthetic host numbers (x86-64, g++); NEON paths and HAL
  behaviour remain unverified until run on the SM-M556B.
