# Pass-6 research & audit — SM-M556B speed / drift-robustness pass

Status: design truth for pass 6, written before production code (same discipline
as `docs/research-pass-3/4/5.md`). Pass 5 already shipped: hybrid HA-green +
centred colour-difference quad demosaic, the AEB 8×8 coherent deghost gate,
AEB chroma-denoise parity, and gated lateral-aberration correction for
single-frame stills. This pass builds only on what pass 5 measured and
deferred; nothing from pass 5 is redone.

Primary sources (all free / permissive; no code imported except where a
prototype is explicitly described as measured-and-rejected):

- [And16-features] Android Developers, *Features and APIs — Android 16*,
  Hybrid auto-exposure section
  ([developer.android.com/about/versions/16/features](https://developer.android.com/about/versions/16/features)):
  `CONTROL_AE_AVAILABLE_PRIORITY_MODES` characteristic,
  `CaptureRequest.CONTROL_AE_PRIORITY_MODE`,
  `CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY` (ISO priority) /
  shutter-time counterpart, `CONTROL_AE_MODE_ON` must be set alongside.
- [AOSP-CapReq] AOSP `android16-release` `CaptureRequest.java`
  ([github.com/aosp-mirror/platform_frameworks_base](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureRequest.java)):
  `CONTROL_AE_PRIORITY_MODE` key (`android.control.aePriorityMode`, lines
  2747–2767 in the fetched file: OFF / SENSOR_SENSITIVITY_PRIORITY /
  SENSOR_EXPOSURE_TIME_PRIORITY; only effective with
  `CONTROL_MODE=AUTO` and an `ON*` AE mode except
  `ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY`).
- [AOSP-CamMeta] AOSP `android16-release` `CameraMetadata.java` (fetched via
  the GitHub contents API, lines 3432–3471): exact enumeration values —
  `CONTROL_AE_PRIORITY_MODE_OFF = 0`,
  `CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY = 1`,
  `CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY = 2`.
- [AOSP-Chars] AOSP `android16-release` `CameraCharacteristics.java`
  (lines 1439–1453): `CONTROL_AE_AVAILABLE_PRIORITY_MODES` key
  (`android.control.aeAvailablePriorityModes`).
- [Highway] Google Highway, *Performance-portable, length-agnostic SIMD with
  runtime dispatch* ([github.com/google/highway](https://github.com/google/highway),
  Apache-2.0): portable `hwy::` intrinsics, runtime dispatch across
  SSE4/AVX2/AVX-512/NEON/SVE/SVE2 targets, CMake or Bazel build, seven core
  `.cc` files at tag `1.2.0`.
- [TinyDNG] syoyo/tinydng ([github.com/syoyo/tinydng](https://github.com/syoyo/tinydng),
  MIT): DNG/TIFF loader+writer. **Version reality check (measured at pinned
  commit `a11d4f6d93ea1275b4ed83b34ecba62d779a5b73`, 2026-12-10):** the
  supported v3 API is *not* a single self-contained header —
  `tinydng.h` (36,050 B, 806 lines) is declarations only; the implementation
  is 10 core `.c` files plus `tiny_dng_ljpeg92_v2.{c,h}`, vendored
  `miniz.{c,h}` and `stb_image.h`, for 17 files / 1,271,022 B total. The old
  single-header v1/v2 writers are deprecated under `attic/`.
- Device ground truth: `report_full_redacted.txt` (SM-M556B, Android 16 /
  SDK 36, One UI 8), cited by line number below.

---

## 1. Hardware/metadata checks against `report_full_redacted.txt`

| Fact | Evidence (camera 0 / camera 1 blocks) | Consequence |
|---|---|---|
| `android.control.aeAvailablePriorityModes (1003e) = [0]` on **both** public cameras | camera `0` (`legacy/0`, static block from line 1754): lines **2601–2602** `[0 ]`; camera `1` (`legacy/1`, from line 2611): lines **3434–3435** `[0 ]` | Only enumeration value **0** (`CONTROL_AE_PRIORITY_MODE_OFF`, [AOSP-CamMeta]) is advertised. ISO-priority (1) and shutter-priority (2) are **not** offered by this HAL. Hybrid AE is NO-GO on SM-M556B (§2.3). |
| No other public `aePriorityMode` characteristic on either lens | full-block grep: the only `aeAvailablePriorityModes` lines in the 1754–3438 public-camera range are 2601 / 3434 above | There is no second, hidden capability bit to gate on; `[0]` is the complete answer. |
| Vendor-only ISO/exposure-priority keys exist in the vendor section | lines **8618–8623**: `org.codeaurora.qcamera3.iso_exp_priority.{use_iso_exp_priority, use_iso_value, select_priority, iso_available_modes, exposure_time_range, use_gain_value}` | Vendor keys with no semantics documented in the dump. Repository rules ban vendor capture keys (cf. the banned `enableMFNR`); using undocumented vendor AE keys to fake hybrid AE is explicitly rejected (§2.3). |
| Public cameras are 0 (rear AF) and 1 (front fixed focus) only | service dump lines 1712–1715 (`Device 0 maps to "0"`, `Device 1 maps to "1"`); static blocks at 1754 / 2611 | Unchanged invariant: never probe hidden IDs 20/24/37/38/50/51. |

## 2. Candidate upgrades — measured prototypes first, then decisions

All prototype numbers below are host (x86-64, g++ 12.2, `-O3`, this sandbox)
synthetic-scene measurements with known ground truth, same harness style as
passes 3–5. They are **not** phone timings. Phone-only claims (NEON speed on
SD7450, Lightroom opening a compressed DNG) are labelled as such and never
presented as measured.

### 2.1 Demosaic acceleration — GO (clean plane intrinsics), NO-GO (Google Highway FetchContent)

Pass 5 (§2.1) shipped the hybrid quad: Hamilton–Adams directional green at
8 R/B sites per quad + centred colour differences. Reproduced on this host
(`tests/night_test.cpp` pass-5 bench, 1024×768, same frame pattern):

| Implementation | Host time / 1024×768 frame |
|---|---|
| Pass-4 quad (test-local replica) | 3.3 ms |
| Pass-5 `demosaicQuad` (shipped scalar) | **30.3 ms** (×9.3 on this 2-core Xeon; pass-5 reported ~22–29 ms vs 3.1–5.5 ms on its host — same order, host-dependent) |

Why it is slow: 8 `greenHA` evaluations per quad, each with 9 taps, two
absolute-value indicators, squared reciprocal weights and a division; taps
are re-loaded through the `sample()` lambda ~80 times per quad although only
40 distinct window samples exist
(`x−3..x+4 × y−3..y+4` union, enumerated exactly).

Prototypes measured for pass 6 (all bit-exact vs shipped `demosaicQuad`,
max abs diff 0.0 on the bench frame; PSNR therefore identical by construction):

| Variant | Host ms | Speedup vs V0 | Notes |
|---|---|---|---|
| V0 shipped per-quad scalar | 14.9–22.7 (proto harness) / 30.3 (night_test frame) | 1.0× | baseline |
| V1 per-quad cached 8×8 window | 10.7 | ~1.4× | fewer loads, same flops/divisions — not enough |
| Plane-row scalar (8 quads, parity planes, plain loops) | 9.4–10.7 | ~1.8× | g++ `-O3` auto-vectorises the plane loads and the final combine loop but **not** the 8 green loops (division + select, `-fopt-info-vec`); clang on ARM may do better, unmeasured here |
| **Plane-row explicit 128-bit (SSE2 prototype, 8 quads)** | **5.02** | **~3.4–4.5×** | bit-exact; see design below |

Design forced by the measurements — **parity-plane row form**: process 8
consecutive quads (16 Bayer pixels) at once. The window rows (`y−3..y+4`)
are loaded once into even-column (`E`) and odd-column (`O`) planes; every
tap of every `greenHA` site for quad *i* is then a unit-stride access
`E[r][i+c]` / `O[r][i+c]` with a constant lane offset *c*. That turns the
per-quad stride-2 gather problem into contiguous 128-bit loads, which is
exactly what NEON (`float32x4_t`) and the host-test SSE2 (`__m128`) paths
need. The arithmetic inside each lane is the pass-5 formula verbatim
(same operand order: `.5f*(l+rr) + .5f*(c-.5f*(l2+r2))`, squared weights,
`(gH*wh+gV*wv)/(wh+wv)`, `dh+dv<1` select), so interior output is
bit-identical to pass 5 — PSNR drift 0.00 dB on all four pass-5 scenes by
construction, verified by an explicit max-diff assert in the new test block.

Shipping shape (decided):

- `m55::demosaicQuadRow8Scalar` — portable plane implementation (any arch).
- NEON implementation of the same plane loops under
  `#if defined(__ARM_NEON) || defined(__aarch64__)` with `<arm_neon.h>`
  (baseline aarch64 NEON; no SVE, no extra `-march` flags, no CMake change
  beyond the already-required 16 KB link flags).
- SSE2 implementation under `#elif defined(__SSE2__)` so the CI host test
  (`g++ -O3`, x86-64 baseline) exercises the same 128-bit lane math that
  NEON executes on the phone. The SSE2 path is compiled out on ARM64.
- `m55::demosaicQuadRow8` dispatcher; the three render loops in
  `night_merger.cpp` (LTM level-0, LTM colour reconstruction, global
  filmic) call it for interior 8-quad chunks and fall back to the shipped
  per-quad `demosaicQuad` for borders/tails. Shipped scalar `demosaicQuad`
  is **unchanged** (border mirror path, all existing PSNR tests untouched).
- Interior preconditions for row-8 (from the tap union): quad row `y`
  even, `y>=4` equivalently window rows `y-3..y+4` in bounds
  (`y+4 < h`), chunk start `x>=4` (loads from `x-3`), and
  `x+18 < w` (last even-plane load). Anything else takes the scalar path.

Expected NEON win: the NEON lane math is op-for-op the measured SSE2
prototype (9 plane loads + ~20 vector float ops per site per 4 quads,
scalar plane-window loads amortised over 8 quads), plus aarch64 NEON
baseline includes FMA-free `vdivq_f32`. No ARM toolchain or QEMU exists in
this sandbox, so the NEON number is **not** claimed as measured; CI
(`arm64-v8a` NDK r27 build) is the first real NEON compile, and on-device
timing is in the §5 checklist. The host ≥2× gate is met by the SSE2
counterpart of the identical algorithm (5.02 ms vs 17.4–30.3 ms depending
on harness frame, 3.4×+).

**Google Highway via CMake `FetchContent` — NO-GO.** Measured/structural
evidence, not preference:

- Tag `1.2.0` clones to 9.5 MB; the *library alone* (7 core `.cc` files:
  `abort, aligned_allocator, nanobenchmark, per_target, print, targets,
  timer`) takes 7.5 s to compile at `-O3` on this 2-core host before any
  user code. Runtime dispatch additionally recompiles the user TU once
  per target (≈5–6 targets on x86-64, NEON/SVE/SVE2… on ARM) — that
  target spread buys AVX-512/SVE headroom this fixed-128-bit phone code
  cannot use.
- `FetchContent` needs network at CMake configure time. The CI APK job
  already downloads the SDK/NDK, so this is not a new CI failure class for
  the APK step — but the workflow's **host-test step runs first** and
  compiles `tests/night_test.cpp` with a direct
  `g++ -I… -I$JAVA_HOME/include` command (no CMake, no fetched tree).
  A Highway-dependent `raw_quality.hpp` would either break that step or
  silently fall back via `__has_include`, in which case the host ≥2× gate
  could never be attributed to Highway without restructuring CI to a
  host-CMake build. This sandbox has no `cmake` at all, so the
  FetchContent path could not even be prototyped end-to-end here; CI
  would be the first build.
- Static-dispatch Highway (single baseline target) removes the
  multi-target cost but then offers exactly the 128-bit vectors NEON/SSE2
  already give us, plus a dependency. The plane design needs only
  load/add/mul/div/compare/select — the clean-intrinsics version is
  ~120 lines, zero dependencies, zero CMake/network risk, 16 KB
  alignment untouched.

Verdict: Highway NO-GO for pass 6 (revisit only if a future SVE2/AVX-512
host were a shipping target — it is not; the shipping target is fixed
arm64-v8a). Clean NEON + SSE2-host + scalar-plane GO.

### 2.2 AEB global exposure-drift compensation — GO

Pass 5 (§2.2) added the 8×8 coherent `z`-gate: per sub-block,
`z = Σdiff / √(Σvar)`, alternate weight × Tukey(z)². Measured there:
14 DN / 29 DN moving-square ghosts 8.91/4.33 → **0.02/0.00 DN**, static
MSE 9.2 → 0.8. Reproduced byte-identical on this host. The same gate,
however, cannot distinguish *coherent motion* from *coherent gain error*:
a +3 % residual exposure error (reported `ns×ISO` vs the shutter/ISO the
HAL actually applied — ordinary AE jitter on handheld brackets) gives a
per-sample diff of ≈0.03·signal (≈5.8 DN at the 0.20-radiance test
background, ≈17 DN at mid-grey 0.6), coherent over every 8×8 block, so
`z` ≈ 6–18 ≫ 4.685 and the gate zeroes the alternate everywhere. Pass 5
measured the 3 %-drift scene at fused-vs-ref 4.7 → **0.0 DN** — correct
rejection of a *genuinely* different frame, but for a 3 % gain-only
difference that is exactly the AEB failure mode pass 6 must fix: the
bracket collapses to the single reference frame and HDR recovery is lost.

Estimator design (prototyped in Python on the pass-5 scene geometry,
then implemented in C++):

1. After tile alignment (which uses the nominal scale — a ≤15 % residual
   gain does not move SAD argminima at ±2 EV neighbour distance), sample
   the aligned alternate on a stride-4 grid.
2. A sample is valid only in clean midtones for **both** frames:
   `uRef = (ref−black)/refRange ∈ [0.08, 0.70]` and
   `uAlt = (alt−black)/altRange ∈ [0.02, 0.88]` (own-frame units, so the
   long frame naturally only contributes darker ref regions and clipped
   samples never enter). Per-frame global gain is channel-independent,
   so channels are pooled.
3. Stage 1: median of `r = vAltNominal / vRef` over valid samples
   (`nth_element`, no sort). The median is motion-proof while moving
   content covers <50 % of valid samples.
4. Stage 2: inliers `|r − median| ≤ clamp(4·MAD, 0.03, 0.15)`;
   gain = `ΣvAlt / ΣvRef` over inliers (ratio of sums: zero-mean noise
   cancels in both sums, unlike a mean of per-sample ratios whose
   denominator noise biases it). Reject the estimate (gain := 1.0) if
   valid samples < 1000 or inlier fraction < 0.25.
5. Clamp the applied residual gain to **[0.85, 1.15]** (±15 % vs the
   nominal EV step; a true AE/shutter jitter beyond that is treated as
   a different frame, not drift).

Python prototype on the pass-5 scene (256×192, σ=3 DN, moving squares
present), true residual gain in parentheses:

| Scene | Short-frame estimate (×1.03 / ×0.97) | Long-frame estimate |
|---|---|---|
| +3 % both alternates, Δ=29 DN | 1.023 (stage-1 median 1.022) | 1.032 |
| +3 % both alternates, Δ=14 DN | 1.021 | 1.033 |
| no drift, Δ=29 DN | 0.993 | 1.002 |
| −3 % both alternates, Δ=14 DN | 0.960 | 0.972 |

The short frame's ~0.7 % low bias is a generation artifact of the test
harness (`int()` truncation of the σ=3 DN noise-free signal at ~48 DN
alt-signal biases the *simulated* frame itself by ≈0.7 %); the estimator
is still within 0.8 % of truth there, which leaves a ≤1.3 DN coherent
residual at mid-grey — `z ≈ 0.4`, gate ≈ 0.99, fusion retained. The long
frame (the shadow-lifting frame AEB exists for) is estimated to 0.2 %.

Application: corrected scale `scale' = scale × gain` replaces the nominal
scale **only inside `fuseBracket`'s deghost comparison, variance terms
and fusion sum** (block-gate pre-pass and per-sample gate/weight/value).
Alignment pyramids, input frames and saved DNGs are never touched; the
fused DNG is written from `fusedRaw` exactly as before. Cost: two
stride-4 sampling passes per alternate (≈0.78 M samples/frame at full
res, ≈3 MB transient ratio storage worst-case, freed before fusion) —
inside the AEB RSS envelope (§3).

Acceptance gate (new test block): on the pass-5 scene rebuilt with both
alternates' true exposures ×1.03 (nominal reported exposures unchanged),
static-region fused MSE must beat the reference frame's MSE (fusion
retained — pass-5 behaviour was MSE = reference, i.e. no gain), while
the Δ=14 DN and Δ=29 DN moving-square residuals stay ≤0.10 DN (pass-5
measured 0.02/0.00 with no drift).

### 2.3 Android 16 hybrid AE (shutter / ISO priority) — NO-GO (evidence)

API ([AOSP-CapReq], [AOSP-CamMeta], [And16-features]): with
`CONTROL_AE_MODE_ON`, set `CONTROL_AE_PRIORITY_MODE` to
`CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY` (=2, fix
`SENSOR_EXPOSURE_TIME`, AE drives ISO) or
`…_SENSOR_SENSITIVITY_PRIORITY` (=1, fix `SENSOR_SENSITIVITY`, AE drives
shutter); `CONTROL_AE_AVAILABLE_PRIORITY_MODES` lists what the HAL
supports. Every symbol above verified verbatim against
`android16-release` sources.

Device evidence (§1): both public cameras advertise
`aeAvailablePriorityModes = [0]` — `CONTROL_AE_PRIORITY_MODE_OFF` only
(lines 2601–2602 and 3434–3435). Values 1 and 2 are absent on camera 0
and camera 1. Per [AOSP-CapReq] the key is only effective for advertised
modes; requesting 1/2 on this HAL is at best ignored and at worst
rejected. The vendor `org.codeaurora.qcamera3.iso_exp_priority.*` keys
(lines 8618–8623) are undocumented in the dump and barred by repo rules;
a polling loop that mimics priority on top of `CONTROL_AE_MODE_ON`
(fixed one parameter, AE on the other, by re-submitting requests) would
be exactly the "fake" fallback the pass brief forbids — it fights the
HAL3.3 legacy AE state machine (this HAL reports hardware level 3) with
unbounded convergence behaviour and no device to verify against.

**NO-GO: no Kotlin changes for hybrid AE in pass 6.** Revisit only if a
future firmware advertises 1/2 in `aeAvailablePriorityModes` on IDs 0/1;
at that point the pass-5 aberration gate shape (capability resolved once
in `LensCapabilities`, pure decision function in `CaptureMetadata`,
JUnit decision table) is the documented implementation pattern.

### 2.4 TinyDNG lossless-JPEG DNG compression — NO-GO (deferred, codec measured working)

Prototype (pinned `a11d4f6…`, this host, full 4080×3072 u16 Bayer-like
frame, smooth gradient + Gaussian noise; gcc `-std=c11 -O2 -Wall
-Wextra -Werror -DTINYDNG_DISABLE_THREADS`):

| Compression | Bytes (raw = 25,067,520) | % of raw | Encode | Decode + memcmp |
|---|---|---|---|---|
| None (TinyDNG TIFF/DNG) | 25,067,666 | 100.0 % | 13.8 ms | bit-exact |
| LZW | 16,786,736 (σ=4) / 17,985,498 (σ=16) | 67.0 / 71.7 % | ~297 / 262 ms | bit-exact |
| **Lossless JPEG (comp=7)** | **7,369,136 (σ=4) / 10,291,316 (σ=16)** | **29.4 / 41.1 %** | **~124 / 122 ms** | **bit-exact (both)** |

So the codec clears the brief's numeric gates on synthetic frames:
≥25 % size reduction (59–71 % measured), bit-exact `uint16_t` round-trip,
encode ~0.12 s host. Process peak RSS in the prototype was 75.5 MB
including the 25.1 MB source, the compressed blob and a full decoded
copy held simultaneously by the harness; encode-only transient beyond
the caller's existing RAW buffer is the compressed blob (7–10 MB) plus
encoder strip workspace — not by itself an RSS blocker (§3).

It is nevertheless **NO-GO for shipping in pass 6**, on integration
evidence measured above (§2.4 sources), not codec quality:

1. **The "single header" premise is false at current upstream.** Shipping
   means either vendoring 17 files / 1.27 MB (including the PSD/PSB
   writer, `stb_image.h` JPEG decoder and `miniz` ZIP decoder — none of
   which a DNG *writer* needs, all of which become unreviewed attack and
   maintenance surface in a camera app) or `FetchContent` at configure
   time (network dependency + C-language CMake + the same host-test
   restructuring problem as Highway, §2.1). All 17 files do pass
   `tools/verify.py`'s text checks (UTF-8, no NUL — measured), so
   `verify.py` is not the blocker; repo bloat and reviewability are.
2. **Whole-blob memory API vs streaming saver.** `tinydng_write_memory`
   materialises the entire compressed DNG; the streaming writer requires
   a *seekable* sink (file/memory). `MediaStoreSaver` streams
   `DngCreator` output straight into a `content://` `OutputStream`
   (not seekable) with zero full-payload copies. A TinyDNG path must
   buffer the whole 7–15 MB blob (plus encoder workspace) or stage a
   temp file — feasible, but a new failure mode (OOM mid-save, temp-file
   cleanup) in the one path that must never lose a photo.
3. **DNG metadata parity cannot be validated here — decisive.**
   `DngCreator` derives the full tag set from characteristics+result
   (CFA pattern, black/white levels, colour/forward/calibration
   matrices, as-shot neutral, illuminants, active/masked areas,
   default/best-quality scale, profile name, unique camera model,
   orientation via `setOrientation`). `tinydng_raw_info` covers many
   fields but `tinydng_write_image` has no orientation or camera-model
   fields at all, so a naive port silently drops tags Lightroom/Snapseed
   use. Decoding the result *with TinyDNG itself* (the only host check
   available — this sandbox has no Android framework, no device, no
   Lightroom) is circular for exactly the metadata that matters. The
   brief's "opt-in, default unchanged" mitigates but does not remove
   this: an opt-in that writes subtly wrong DNGs is a broken feature,
   and pass discipline (passes 3–5) has never shipped radio/metadata
   behaviour that could not be verified at least to `dump`-level parity.
4. Android/NDK compile of the vendored C (miniz/stb unaligned-load
   fast paths are explicitly excluded from the alignment sanitizer
   upstream; aarch64 clang behaviour unmeasured here) would be a
   first-compile-in-CI risk across 17 files for an opt-in mode.

**NO-GO (deferred):** default `DngCreator` uncompressed DNG unchanged.
Revisit in a pass that includes on-device validation: dump-compare
`DngCreator` vs TinyDNG tags for the same capture, open both in
Lightroom + Snapseed, and measure save latency/RSS on SM-M556B. The
codec numbers above say that future pass is worth doing.

## 3. RSS accounting (12.5 MP, per docs/research-pass-4.md §1.4 method)

| Phase | Change in pass 6 | Peak |
|---|---|---|
| Night render | plane row-8: stack planes 8 rows × 11 × 2 × 4 B = 704 B/thread stripe; no new heap buffers. The LTM path already demosaics twice per pixel; row-8 changes cost, not allocations | ≈175.8 MB (unchanged) |
| AEB fusion | drift estimator: ratio storage ≤ ~3.1 MB transient (stride-4, freed before fusion worker starts) + per-tile tap tables (~12 k tiles × 16 B) | ≈189 MB (unchanged envelope; estimator runs while the 3 frames + pyramids are live, +≤3.3 MB ≈ 1.7 %) |
| Portrait | untouched | ≈69 MB (unchanged) |

No full-res float plane anywhere; the only full-res buffers remain the
existing u16 RAW frames. TinyDNG (NO-GO) would have added a 7–15 MB
whole-blob allocation in the save path — recorded for the future pass.

## 4. Verification honesty

This sandbox has **no JDK/Android SDK/CMake**: Kotlin is verified by CI
(`.github/workflows/build-apk.yml` compiles with the locked toolchain
and runs `:camera-engine:testDebugUnitTest`). Host C++ tests are compiled
locally with g++ 12.2 and a minimal stub `jni.h` in /tmp (the sandbox
lacks the JDK header; CI uses the real one — the stub only declares the
five JNI entry points `night_merger.cpp` touches, with their real
signatures). The NEON demosaic path cannot be compiled on this x86-64
host (no ARM compiler/QEMU); its SSE2 counterpart executes the identical
lane arithmetic and is host-tested bit-exact, and the NDK arm64 build in
CI is the first real NEON compile — stated plainly rather than claimed.
Exact commands and pass/fail are reported in the delivery summary;
nothing is claimed that was not run.

## 5. Go / no-go summary

| Item | Decision | Gate |
|---|---|---|
| Plane row-8 demosaic (NEON on ARM, SSE2 host twin, scalar plane fallback) | GO — replaces per-quad calls in the 3 render loops for interior chunks; shipped scalar `demosaicQuad` unchanged for borders | night_test pass-6 block: row output bit-exact vs scalar on bench frame; PSNR drift 0.00 dB on all 4 pass-5 scenes; host row time ≥2× faster than per-quad scalar (measured 3.4×) |
| Google Highway FetchContent | NO-GO | 7.5 s core-lib compile measured + multi-target TU cost; breaks/hides behind direct-g++ host-test step; static dispatch ≡ intrinsics we already have |
| AEB global exposure-drift compensation (median-ratio → inlier ratio-of-sums, ±15 % clamp) | GO — inside `fuseBracket` only; DNGs untouched | night_test pass-6 block: 3 % drift scene static MSE beats reference (fusion retained) **and** Δ14/Δ29 DN ghost residuals ≤0.10 DN |
| Android 16 hybrid AE (shutter/ISO priority) | NO-GO (evidence) | `aeAvailablePriorityModes=[0]` at lines 2601–2602 / 3434–3435; values 1/2 absent on IDs 0 and 1; vendor keys 8618–8623 rejected |
| TinyDNG LJPEG DNG (opt-in) | NO-GO (deferred; codec measured) | Round-trip bit-exact, 29–41 % of raw size, ~0.12 s encode — but 17 files/1.27 MB vendoring, whole-blob vs streaming saver, and unvalidatable DNG metadata parity without a device |
