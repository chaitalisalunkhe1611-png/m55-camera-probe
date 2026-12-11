# M55 Camera — Phase 2 (Night Mode RAW Burst Align & Merge)

Single-device pro Camera2 + NDK C++20 app engineered for the **Samsung Galaxy M55 5G (`SM-M556B`, Snapdragon 7 Gen 1 `SM7450`, Android 16 / SDK 36)**.

## What's New in Phase 2
- **Native C++20 + ARM64 NEON Night Mode (`:night-processor`):**
  - Captures a **6-frame or 8-frame constant-exposure `RAW_SENSOR` burst** (`4080x3072` on Main ID `0`, `4096x3072` on Front ID `1`) with `-0.5 EV` highlight protection and locked focus/WB.
  - Streams each 25 MB RAW frame directly into native C++ memory (`std::vector<uint16_t>`) and closes the Camera2 `Image` immediately so the 256 MB Dalvik JVM heap is never pressured.
  - Selects the sharpest reference frame among the first 3 frames via green-channel Laplacian variance.
  - Builds a **3-level half-resolution grayscale pyramid** (`2040x1536` -> `1020x768` -> `510x384`) using ARM64 NEON vector instructions.
  - Runs **4-threaded coarse-to-fine `16x16` block alignment** (snapped to even pixel shifts to preserve `GBRG` Bayer phase) covering up to ±48 pixels of handheld camera shake.
  - Performs **noise-adaptive robust temporal merging** using `TotalCaptureResult.SENSOR_NOISE_PROFILE` so static shadow noise drops by up to ~$\sqrt{8} pprox 2.8	imes$ while moving objects fall back to the reference frame without ghosting.
  - Outputs both a **merged 12.5MP Adobe DNG** (`DngCreator.writeByteBuffer`) and a **tone-mapped preview JPEG** to `Pictures/M55Camera/`.
- **All Phase 1 Features Preserved:** Full manual ISO/shutter/focus/EV/WB, tap-to-focus, AE/AF lock, 3x3 grid, horizon level, and quick-view thumbnail.

## Version Table

| Component | Version | Reason |
|---|---|---|
| Android Gradle Plugin (AGP) | `8.13.0` | Official `compileSdk 36` support; default NDK `27.0.12077973` |
| Gradle | `8.13` | Required by AGP `8.13.0` |
| Android NDK | `27.0.12077973` | AGP 8.13 default LTS NDK; C++20 + ARM64 NEON + 16 KB page alignment |
| CMake | `3.22.1+` | Auto-provisioned by AGP for `:night-processor` (`arm64-v8a` only) |
| JDK | `17` (Temurin) | Required by AGP `8.13.0` |
| Kotlin & Compose Compiler | `2.1.21` | Stable Kotlin 2.1 + Compose plugin |
| Jetpack Compose BOM | `2025.12.00` | Stable Compose 1.10 + Material 3 1.4 |
| `androidx.activity:activity-compose` | `1.12.4` | Verified with `compileSdk 36` |
| `androidx.core:core-ktx` | `1.17.0` | Stable AndroidX core |
| `androidx.lifecycle:lifecycle-runtime-ktx` / `-compose` | `2.9.1` | Lifecycle-aware state collection |
| `androidx.exifinterface:exifinterface` | `1.4.2` | Orientation & EXIF helpers |
| `kotlinx-coroutines-android` | `1.10.2` | Async I/O & native compute dispatch |

## Build & Install
1. Push to `main` on GitHub -> **Actions** builds `app-debug.apk` automatically (`arm64-v8a` native `.so` included).
2. Download `app-debug-apk`, unzip, and install:
   ```bash
   adb install -r app-debug.apk
   ```
3. Monitor native Night Mode timing & alignment logs:
   ```bash
   adb logcat -s M55Camera:D M55NightNative:D
   ```
