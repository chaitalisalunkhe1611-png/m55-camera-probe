# Camera profile: Samsung Galaxy M55 5G (SM-M556B)
Source: `adb shell dumpsys media.camera` and getprop from the phone itself. Values below are read from that dump, not guessed.

## Device
- SoC: Qualcomm SM7450 (Snapdragon 7 Gen 1), board "taro", Adreno GPU, arm64-v8a
- Android 16 (SDK 36), build BP4A.251205.006.M556BXXS5DZK2, patch 2026-11-05
- RAM about 7 GB, screen 1080x2400 at 450 dpi, Vulkan 1.x
- Samsung camera stack present: com.sec.android.app.camera, com.samsung.android.scan3d, com.android.cameraextensions
- Camera HAL: provider 2.7, device 3.7 (Qualcomm)

## Camera IDs
Public to apps (getCameraIdList): ONLY "0" and "1".
Other devices visible in the service dump are **not public**. Later on-device probes confirmed that hidden IDs cannot be opened by this app. The non-public rows below are dump context only.

| ID | Role | Active array | Aperture | Focal (mm) | Sensor mm | ISO | Exposure | Focus |
|----|------|--------------|----------|-----------|-----------|-----|----------|-------|
| 0 | Main (binned 12.5MP) | 4080x3072 | f/1.8 | 5.54 | 7.83x5.90 | 100-6400 | 22.8us - 6.18s | AF, min focus 10 cm |
| 24 | Logical: main (0) + ultrawide (20) | 4080x3072 | f/1.8 | 5.54 | - | 100-6400 | 26.7us - 0.33s | AF, zoom 1-8x |
| 20 | Ultrawide | 3264x2448 (8MP) | f/2.2 | 1.747 | 3.66x2.74 | 100-3200 | 26.7us - 0.33s | fixed focus |
| 37 | Main in full 50MP mode | 8160x6144 | f/1.8 | 5.54 | 8.16x6.14 | 100-6400 | 26us - 0.25s | AF |
| 1 | Front (binned) | 4096x3072 | f/2.45 | 3.77 | 5.00x3.75 | 100-6400 | 93us - 0.32s | fixed focus |
| 38 | Front in full 50MP mode | 8192x6144 | f/2.45 | 3.77 | 5.24x3.93 | 100-6400 | 161us - 20.3s | fixed focus |
| 50 | Front, secure image only (likely face unlock) | 4096x3072 | f/2.45 | 3.77 | 5.00x3.75 | 100-6400 | - | - |
| 51 | Macro (2MP) | 1600x1200 | f/2.4 | 1.796 | 2.80x2.10 | 100-1600 | 26.7us - 0.67s | fixed focus |

Logical camera 24 groups physical cameras 0 and 20.

## Capabilities
- supportedHardwareLevel = 3 on every ID
- Public IDs 0 and 1 list: RAW, MANUAL_SENSOR, MANUAL_POST_PROCESSING, BURST_CAPTURE, YUV_REPROCESSING, PRIVATE_REPROCESSING, READ_SENSOR_SETTINGS, CONSTRAINED_HIGH_SPEED_VIDEO
- Android feature flags: manual_sensor, manual_post_processing, raw, level.full, concurrent camera
- ID 37 and 38 list ULTRA_HIGH_RESOLUTION_SENSOR (50MP via the "maximum resolution" stream set)
- Raw: RAW_SENSOR 10-bit (white level 1023), black level 64 (main, front) or 65 (ultrawide, macro), Bayer GBRG (main, front) or BGGR (ultrawide, macro)
- Autofocus modes on ID 0 and 24: OFF, AUTO, MACRO, CONTINUOUS_VIDEO, CONTINUOUS_PICTURE
- Exposure compensation: -12 to +12 steps of 1/6 EV
- AE target FPS ranges on ID 0: 10-10, 15-15, 24-24, 10-30, 30-30
- Ultra HDR (JPEG_R) output is listed but disabled by the system property; not usable.
- High-speed video: 1920x1080 and 1280x720 at 120 fps (ID 0)

## Maximum output sizes
- ID 0 (public main): JPEG/YUV 4080x3060 (12.5MP), RAW 4080x3072. No 50MP stream here.
- ID 37 (hidden main 50MP): JPEG/YUV 8160x6120 (49.9MP), RAW 8160x6144 (50.1MP)
- ID 20 ultrawide: 3264x2448 (8MP)
- ID 1 front (public): JPEG/YUV 4080x3060, RAW 4096x3072
- ID 38 front 50MP: JPEG/YUV 8160x6120, RAW 8192x6144
- ID 51 macro: 1600x1200

## Stabilization
- availableOpticalStabilization = [0] (OFF only) and availableVideoStabilizationModes = [0] on every ID. An app using Camera2 cannot switch OIS or EIS on or off.
- Samsung vendor session keys exist: enableMFNR, HDRVideoMode, EISv3 sections in the vendor tags.

## Later on-device results (supersede the initial probe plan)

- Only public `0` and `1` are used. No 50 MP or hidden-lens switch.
- Camera extensions were unavailable on both lenses. The vendor noise reduction session flag produced shadow artifacts and is excluded.
- OIS operation is not inferred from the dump. Public stabilization is OFF only on this firmware.
- See [the regular video stream and recorder gates](docs/m55-capabilities.md) for the difference between high-speed tuples and achievable regular session frame rates.
