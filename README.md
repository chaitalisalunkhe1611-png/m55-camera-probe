# M55 Camera

A Camera2 + Kotlin/Compose + C++20/NEON camera for **Samsung Galaxy M55 5G SM-M556B, Android 16**. Only public ID `0` (rear AF) and `1` (front fixed focus) are used. The app does not need root, storage permission or network access to take a portrait. The device dump is evidence, not an invitation to probe private cameras. See [capability decisions](docs/m55-capabilities.md) and the [engineering audit and device checks](docs/m55-validation.md).

| Mode | Shutter output |
|---|---|
| PHOTO | 4080×3060 JPEG, optionally paired with a 4080×3072 rear or 4096×3072 front DNG |
| NIGHT | 6 or 8 native RAW frames (4 when warm), tile-aligned, merged to a full-size DNG and a full-resolution (4080×3060 / 4080×3060 front) LTM/filmic JPEG with clamped edge-aware sharpening |
| AEB | Three DNGs targeting −2/0/+2 EV, plus a centre JPEG and a full-resolution fused HDR JPEG. Actual EV is limited by the available shutter and ISO range. |
| PORTRAIT | Person segmentation and simulated ƒ/1.4–ƒ/8 disc blur on the saved JPEG; optional untouched original. The preview is **not** blurred. |
| VIDEO | Regular Camera2 recorder session, MP4, H.264 or H.265 where verified. The mic starts muted; tap **MUTED** to request/enable audio. |
| PRO VIDEO | Video with live manual exposure, 180° quick shutter, Kelvin WB, rear manual focus, bitrate tiers and audio peak meter |

Second-pass quality and pro controls: see [research](docs/flagship-research.md) and [engineering report + device checklist](docs/flagship-validation.md). Night now uses per-frame sensor noise metadata when available, edge-directed color reconstruction and chroma filtering; Portrait retains softer matte edges and brighter circular highlights. Pro Video offers a gated **FLAT SDR** look (not log/HDR). Settings persist across restarts; processed modes have quick zoom pills. **HOT PIX** is opt-in for Photo DNGs at ≥1 s and leaves the ISP JPEG unchanged. AEB can also save a fused **HDR** companion JPEG (deghosted, chroma-denoised; toggleable) — the three DNGs remain the editing source of truth. Night/AEB/Long Exposure JPEGs now render at full 12.5 MP resolution (half-res local-tonemapping gain map + full-res demosaic + bounded unsharp; see [pass 9](docs/research-pass-9.md)), and single-frame Photo/Portrait stills request high-quality lateral-aberration correction where the HAL advertises it.

Front selfies use the front lens's own colour matrices. **MIRROR** (on by default) flips saved front JPEGs to match the preview — RAW DNGs are never flipped. The front **SCRN** pill (OFF/AUTO/ON) drives screen flash for dim selfies; the rear **FLASH** pill (OFF/AUTO/ON, Photo/Portrait) drives AE flash with a bounded precapture. Face tracking frames the primary face in the viewfinder (this firmware advertises no AE metering regions, so exposure regions stay manual). JPEG-only Photo/Portrait stills use zero-shutter-lag where the HAL advertises it.

Photos go to `Pictures/M55Camera/`; clips go to `Movies/M55Camera/`. Tap the last thumbnail to open it. Scroll the tool rows for **HIST**, **PEAK**, **ZEBRA**, grid, level, and still presets. Analysis can be disabled automatically if the HAL rejects the extra stream. Pinch in JPEG-only Photo, Portrait or video; RAW modes intentionally retain the full field of view. Use the shutter or either volume key. Still timers cycle off/3/10 s; tap again to cancel. Stop video with the square, or use the separate pause/resume button. Leaving the foreground ends a recording.

**Capabilities are not forced.** The supplied dump allows regular 30 fps, not 60, on both public cameras and exposes no EIS ON. The app validates supported choices per lens, including the hardware encoder. Only the rear offers torch. No CameraX, vendor noise reduction key, depth camera, alternate camera ID or HDR JPEG path.

## Build

[Build M55 Camera APK](.github/workflows/build-apk.yml) runs on `ubuntu-latest` with JDK 17, Gradle 8.13 (installed directly, no wrapper JAR), AGP 8.13.0, Kotlin 2.1.21, Compose BOM 2025.12.00, SDK/target 36, min 34, NDK 27.0.12077973 and CMake 3.22.1. The only packaged ABI is `arm64-v8a`. The ML Kit selfie model comes from Google Maven, not a checked-in model or AAR. All launcher resources are XML.

```sh
python3 tools/verify.py
gradle :app:assembleDebug :camera-engine:testDebugUnitTest lintDebug
python3 tools/verify.py app/build/outputs/apk/debug/app-debug.apk
```

The workflow also runs native host regression tests (Night/Flagship/Look/Portrait, with ASan+UBSan), validates the packaged ELF segments and `zipalign -c -P 16`, builds the R8-minified **release** APK with the same checks, and uploads both artifacts on success. Do not add the generated APK, models, native libraries, SDK or Gradle caches to Git.
