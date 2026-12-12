# Second-pass research and implementation plan

Research recorded before second-pass feature changes. Target remains public Camera2 IDs 0/1 only.

## Primary API evidence

- Android 16 AOSP [CaptureResult](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureResult.java), `SENSOR_NOISE_PROFILE`: per-CFA-channel pairs `(S,O)`, normalized sensor signal variance `S*x + O`. Convert variance to DN² with `(white-black)²`; combine independent reference/alternate variances for residual rejection. Use timestamp-paired results, not callback order. Missing/invalid metadata requires a documented conservative fallback, never a fabricated "exact" profile.
- Android 16 AOSP [CaptureRequest](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureRequest.java): stabilization PREVIEW_STABILIZATION applies to preview and recording, with crop/combination restrictions. Select it only from advertised modes; fallback to advertised ON; never force either on M55's OFF-only dump. FPS range must be fixed and advertised. Requested fixed FPS cannot guarantee sensor/encoder throughput under thermal throttling.
- Same source: contrast curves map normalized linear input to output, with common RGB curves preserving neutral balance. A flatter SDR curve changes rendering, **not sensor dynamic range, log capture, 10-bit or HDR**. Gate mode, curve request key and minimum curve point count. Standard leaves template tonemapping intact.
- [MediaRecorder](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/media/java/android/media/MediaRecorder.java): `stop()` may fail with no valid encoded samples; release and pending-row rollback must occur even on failure. No arbitrary minimum duration can prove validity.

## Processing choices

- Keep half-resolution Night output to bound working set. Add edge-directed green interpolation with color-difference red/blue reconstruction rather than claim a full-resolution MHC implementation. Apply luma-guided chroma filtering after rendering without spatially smoothing luma. This should reduce, not promise to eliminate, false chroma.
- Noise-aware merge uses each result's four channel coefficients in native-slot order, a signal-dependent residual scale and robust Tukey rejection. Missing profiles retain existing conservative sigma behavior.
- Keep circular chord-prefix blur and four-worker NEON accumulation. Improve matte guidance using RGB as well as luma and preserve small bright background highlights with bounded nonlinear highlight weighting. This remains approximate single-camera people bokeh, not optical depth recovery.
- Hot-pixel correction must compare **same CFA color** neighbors (two physical pixels apart), not a mixed-color 3×3 Bayer neighborhood. Make it opt-in for RAW+JPEG Photo exposures >=1s; never silently rewrite forensic originals or pretend it corrects the already ISP-rendered JPEG.
- True bracket HDR requires exposure-normalized alignment, deghosting and color-consistent reconstruction of actual frames. The existing Night four-level pyramid fuses *virtual luminance exposures*, not real brackets. Do not relabel that as AEB HDR. AEB HDR is deferred if that complete path cannot be validated; preserve three DNGs and centre JPEG.

## Ergonomics and safety

Persist only preferences, not transient recorder/session state, permission grants, torch, manual exposure or mic opt-in. Restore video resolution/codec only after runtime validation. Quick zoom pills share the existing JPEG/video zoom gate; RAW retains full field. Haptics honor system settings. Analysis remains optional and small; recording cannot overlap a busy save, and processing suppresses analysis to reduce pressure. Absolute zero native RAM overlap is not a useful guarantee: preview and encoder necessarily coexist; bound and serialize large processing instead.

## Algorithm references reviewed

- [Colour Science Malvar 2004 reference implementation](https://github.com/colour-science/colour-demosaicing/blob/develop/colour_demosaicing/bayer/demosaicing/malvar2004.py): full Bayer reconstruction uses phase-dependent 5×5 filters; simply averaging a Bayer quad is not MHC. The shipping change is explicitly **edge-directed green/color-difference half-size reconstruction**, not an MHC implementation. No code/dependency was imported.
- [OpenCV MergeMertens implementation](https://github.com/opencv/opencv/blob/4.x/modules/photo/src/merge.cpp): actual exposure fusion builds normalized contrast/saturation/well-exposedness weights and per-input pyramids. A two-virtual-exposure Night luminance pyramid alone is not bracket alignment/deghosting. OpenCV was not added to the APK.
