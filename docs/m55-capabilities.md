# M55 implementation decisions (Android 16)

The user's on-device tests override the historical probe plan in `Design Specification.md` and the open questions in `camera_profile_M55.md`. Shipping code uses **only** public Camera2 IDs `0` and `1`. No extension, vendor session parameter, alternate ID, reprocessing or HDR JPEG path.

## Evidence before implementation

`report_full_redacted.txt` contains the static blocks for 0 (lines 1754–2609) and 1 (2611–3438). The following are **candidate** capabilities, not proof of a functioning simultaneous stream combination or encoder:

| Feature | Evidence and decision |
|---|---|
| 4K30 and 1080p30 | Both have PRIVATE 3840×2160 and 1920×1080, 33,333,333 ns minimum (2138, 2202, 2985, 3049), and [30,30] AE (1770, 2627). Validate a recorder, preview and optional 16:9 YUV stream per lens. Use `CamcorderProfile.getAll` regular SDR `EncoderProfiles` and the hardware encoder capabilities; the dump does **not** promise HEVC. Limit bitrate to the selected encoder's range. |
| 1080p60 / 4K60 | **No** regular 60 fps AE range or 16.67 ms stream here. Only include 1080p60 if *all* regular-session checks pass at runtime. 120/240 constrained high-speed tuples (1794, 2651) do not imply 60 fps support with normal requests or manual controls. Don't advertise 4K60. |
| Stabilization / torch | `availableVideoStabilizationModes = [0]` (1784, 2641). No ON unless the public key actually advertises ON. No assumptions about OIS. Only 0 has a flash; use request TORCH, not a competing `CameraManager` owner. |
| Pro Video | Manual sensor on both; clamp shutter to frame interval, 180° is half of that interval. 0 has AF; 1 is fixed (1777, 2634). Use low-resolution 640×360 YUV when the session accepts it; drop analysis rather than break capture on a rejected stream set. Measure recorder peak amplitude in dBFS, not calibrated sound pressure; no second microphone client. |
| Portrait | Same 4080×3060 JPEG stream (1966, 2813), native bitmap decode with EXIF applied, **person** matte using Maven `com.google.mlkit:segmentation-selfie:16.0.0-beta6` in single-image mode. No external download at capture, no assumption of depth or subject segmentation for arbitrary objects. Keep all native libraries arm64-only and check APK ELF alignment, including transitive dependencies. |
| Pinch, clipping stripes, timer, keys | Both list 1–10× zoom and the request key (1823/1875, 2670/2722); zoom only processed outputs, not full-sensor RAW workflows. Reuse the optional analysis Y plane for clipping warnings. 3/10 s countdown and volume shutter need no stream changes. |
| RAW ZSL ring | **Defer**. 3–4 additional 25 MB buffers, continuous RAW bandwidth, stale AE/matching and session pressure undermine Night/recording reliability. No fake 'instant' mode or vendor switch. |

## API references checked

* Android 16 [`CameraDevice` output combinations](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CameraDevice.java), [`StreamConfigurationMap`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/params/StreamConfigurationMap.java), [`CaptureRequest`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/hardware/camera2/CaptureRequest.java) (including post-zoom metering coordinates).
* Android 16 [`CamcorderProfile`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/media/java/android/media/CamcorderProfile.java), [`EncoderProfiles`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/media/java/android/media/EncoderProfiles.java), [`MediaRecorder`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/media/java/android/media/MediaRecorder.java), [`ImageDecoder`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/graphics/java/android/graphics/ImageDecoder.java).
* Google's [ML Kit sample dependency](https://github.com/googlesamples/mlkit/blob/master/android/vision-quickstart/app/build.gradle) and [selfie segmentation processor and mask layout](https://github.com/googlesamples/mlkit/tree/master/android/vision-quickstart/app/src/main/java/com/google/mlkit/vision/demo/kotlin/segmenter). Only the selfie artifact is needed, not the sample's camera stack.
