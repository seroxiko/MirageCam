<div align="center">

<h1><img src="docs/icon.svg" width="44" height="44" align="absmiddle" alt="MirageCam icon" />&nbsp;&nbsp;MirageCam</h1>

**Privacy-first Android virtual photo & video camera with Prism Glass UI, live framing & synchronized audio**

[![Version](https://img.shields.io/badge/Version-1.1-8B5CF6?style=flat-square)](https://github.com/seroxiko/MirageCam/releases/tag/v1.1)
[![GitHub Stars](https://img.shields.io/github/stars/seroxiko/MirageCam?style=flat-square&color=F59E0B&logo=github)](https://github.com/seroxiko/MirageCam/stargazers)
[![Android CI](https://github.com/seroxiko/MirageCam/actions/workflows/build.yml/badge.svg?style=flat-square)](https://github.com/seroxiko/MirageCam/actions/workflows/build.yml)
[![Android](https://img.shields.io/badge/Android-12%E2%80%9317%20(API%2031%E2%80%9337)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com/)
[![Camera](https://img.shields.io/badge/Camera-Camera2%20%7C%20CameraX%20%7C%20Camera1-06B6D4?style=flat-square)](#camera-pipeline--hooks)
[![Framework](https://img.shields.io/badge/Framework-LSPosed%20%7C%20Vector%20(93%2B)-6366F1?style=flat-square)](#installation--setup)
[![Languages](https://img.shields.io/badge/Languages-7-3B82F6?style=flat-square)](#languages)
[![License: MIT](https://img.shields.io/badge/License-MIT-2563EB?style=flat-square)](LICENSE)

[Download](https://github.com/seroxiko/MirageCam/releases/tag/v1.1) · [Screenshots](#screenshots) · [Highlights](#highlights) · [Framing & Presets](#framing-controls--presets) · [Video & Audio](#video--audio-pipeline) · [Camera Pipeline](#camera-pipeline--hooks) · [Device Profiles](#adaptive-device--soc-profiles) · [Languages](#languages) · [Build](#building-from-source)

</div>

---

**MirageCam** is an open-source Xposed / LSPosed virtual camera engine for **Android 12–17 (API 31–37)** featuring a **Prism Glass Material 3** interface, full edge-to-edge support, adaptive multi-SoC performance profiling, **7 built-in languages**, live WYSIWYG framing with 4 preset slots, and synchronized video + audio playback across **Camera2**, **CameraX**, and legacy **Camera1** apps — all packaged into a single lightweight R8-optimized APK with zero internet or camera permissions.

> **Disclaimer — Intended for Testing & Development**
> MirageCam is built strictly for **software development, automated/manual QA testing, privacy research, accessibility, and educational purposes**. The module requires explicit per-app scoping inside LSPosed/Vector, never collects telemetry or network data, and leaves users solely responsible for complying with applicable laws and the terms of service of any applications they test.

---

## Screenshots

UI captures showcasing MirageCam (Prism Glass Material 3, Android 12–17 edge-to-edge layout):

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/01-home-photo-active.png" width="245" alt="Active Photo Mode" /><br />
      <b>Live Virtual Camera · Active</b><br />
      <sub>Prism Glass UI, LSPosed status, lens filter &amp; photo preview</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/02-video-audio-loop.png" width="245" alt="Video Loop &amp; Audio Sync" /><br />
      <b>Looping Video &amp; Audio Sync</b><br />
      <sub>9:16 video feed, AudioRecord PCM sync &amp; OEM background tip</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/03-live-framing-presets.png" width="245" alt="Live Framing &amp; Presets" /><br />
      <b>Live Framing &amp; 4 Presets</b><br />
      <sub>Real-time zoom, fine rotation, mirror &amp; P1–P4 preset slots</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/04-camera2-compatibility.png" width="245" alt="Camera2 Engine &amp; FPS Tuning" /><br />
      <b>Camera2 Engine &amp; FPS</b><br />
      <sub>Adaptive SoC profile, 15–30 FPS selector &amp; sensor toggles</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/05-aspect-landscape-fit.png" width="245" alt="Multi-Aspect 4:3 &amp; Fit Mode" /><br />
      <b>Multi-Aspect &amp; Fit Mode</b><br />
      <sub>WYSIWYG 3:4 / 9:16 / 4:3 / 1:1 preview with cyan corner guides</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/06-multilanguage-fr.png" width="245" alt="7 Built-In Languages" /><br />
      <b>7 Built-In Languages</b><br />
      <sub>Localized UI (shown in French) + Android 13–17 per-app locale</sub>
    </td>
  </tr>
</table>

---

## Highlights

- **Photo & Looping Video Virtual Camera:** Feed any high-resolution photo or looping video into scoped camera apps, with automatic EXIF normalization, even-dimension YUV alignment, and live switching.
- **Hardware Video Decode + Synchronized Audio:** Sequential `MediaCodec` GPU OES texture decoding with resolution budgeting (`1080p / 1280p / 1440p` by device tier), `firstPtsUs` timestamp normalization, `MediaMetadataRetriever` compatibility fallback, and jitter-free `AudioRecord` PCM replacement (`8/16/24/32-bit` & `float`).
- **Full Android 12–17 (API 31–37) Support:** Targets API 37 with native edge-to-edge insets, predictive back navigation, Android 13+ monochrome Material You themed icon, Android 13+ per-app `localeConfig`, and Android 16/17 Camera2 `updateOutputConfigurations` + `JPEG_R` / `HEIC_ULTRAHDR` compatibility.
- **Comprehensive Camera2, CameraX & Camera1 Hooks:** Renders preview/encoder surfaces via OpenGL ES 2.0 (with resilient Canvas fallback), pushes `YUV_420_888` / `NV21` / `YV12` / `RGBA_8888` buffers via `ImageWriter`, and synthesizes complete `JPEG` still captures (including API 31–32 shadow 1D BLOB `ImageReader` fallback).
- **Smart Surface Classification & Orientation Resolver (`SurfaceOriginTracker` + `DisplayOrientationResolver`):** Tracks `SurfaceView`, `TextureView`, `SurfaceTexture`, `MediaCodec`, and `MediaRecorder` origins via public APIs across Android 12–17, reads `TextureView.setTransform(Matrix)` and view geometry automatically, prevents display surfaces from being misrouted as `RGBA_8888 ImageReader`s, and guards `HardwareVideoDecoder` against duplicate vendor codec rotations (`90° / 180° / 270°`).
- **Adaptive Multi-Device & Multi-SoC Engine:** Automatically profiles Qualcomm Snapdragon, MediaTek Dimensity/Helio, Google Tensor, Samsung Exynos, HiSilicon Kirin, and Unisoc devices to balance frame rate, cache budget, and HAL dummy stream bandwidth.
- **Prism Glass Material 3 UI & Live WYSIWYG Preview:** Deep indigo backdrop, frosted glass cards, Violet → Cyan accents, responsive phone/tablet/foldable layout, and instant framing adjustments synced over `XSharedPreferences`.
- **Zero Telemetry & Private Media IPC:** No `INTERNET`, `CAMERA`, or `RECORD_AUDIO` permissions in MirageCam. Videos stay in private app storage and are granted only to scoped apps via 256-bit capability tokens and `PendingIntent`-verified temporary URI grants.

---

## Framing Controls & Presets

Every framing adjustment updates live inside both the WYSIWYG preview and active virtual camera streams using unified `FrameTransform` matrix math:

| Control | Range / Options | Behavior |
| --- | --- | --- |
| **Quarter Rotation** | `↺ -90°` / `↻ +90°` | Rotates source frame in 90° increments |
| **Fine Rotation** | `-45°` to `+45°` (`1°` step) | Smooth angle correction with live readout |
| **Mirror** | `⇄ H` / `⇅ V` | Independent horizontal and vertical mirroring |
| **Scale Mode** | `Fill` (`CENTER_CROP`) / `Fit` (`FIT_CENTER`) | Crop-to-fill viewport or letterbox intact |
| **Zoom** | `0.50×` to `3.00×` (`0.05×` step) | Smooth debounced scaling |
| **Aspect Preview** | `3:4` · `9:16` · `4:3` · `1:1` | Preview framing for any camera aspect ratio |
| **Presets (`P1–P4`)** | Tap = load · Long-press = save | Stores rotation, fine angle, mirror, zoom & scale mode |

---

## Video & Audio Pipeline

1. **Zero-Copy GPU Decode (`HardwareVideoDecoder`):** Decodes video via hardware `MediaCodec` onto an external `SurfaceTexture` (`GL_TEXTURE_EXTERNAL_OES`), applies container rotation and tier-capped GPU scaling in OpenGL ES 2.0, and normalizes `firstPtsUs` so trimmed clips start immediately in sync.
2. **Compatibility Fallback:** If a device codec rejects the OES pipeline or stalls at EOS, `VideoFrameSource` automatically switches to `MediaMetadataRetriever` frame extraction.
3. **Synchronized Audio Replacement (`AudioRecordHook` + `MediaPcmDecoder` + `PcmFileReader`):**
   - Decodes the video's audio track asynchronously into a paged temporary PCM cache (automatically sweeping orphaned `.pcm` cache files).
   - Intercepts Java `android.media.AudioRecord.read()` once per outermost call (eliminating overload double-hooks) and tracks a continuous per-stream sample cursor (`CursorTracker`) to avoid clicks, skips, or duplicated chunks under OS jitter or `READ_NON_BLOCKING`.
   - Supports `PCM_8BIT`, `PCM_16BIT`, `PCM_24BIT_PACKED`, `PCM_32BIT`, and `PCM_FLOAT`, outputting clean silence whenever a video has no audio track or is still initializing.
   - *Note:* Apps capturing microphone audio strictly inside native `MediaRecorder`, AAudio, or OpenSL ES are outside Java `AudioRecord` hooks.

---

## Camera Pipeline & Hooks

### Camera2 / CameraX (`Camera2Hook`)
- **Session Interception:** Hooks `createCaptureSession`, `createCaptureSession(SessionConfiguration)`, `createCaptureSessionByOutputConfigurations`, `createConstrainedHighSpeedCaptureSession`, `createReprocessableCaptureSession*`, and OEM `createCustomCaptureSession` with nested re-entrancy depth protection.
- **Dynamic Surfaces:** Intercepts `finalizeOutputConfigurations`, `updateOutputConfiguration`, Android 16/17 plural `updateOutputConfigurations`, `prepare`, and `OutputConfiguration.addSurface` / `removeSurface`.
- **Identity-Safe Request Tracking:** Latches virtual mode per `CameraCaptureSession` (preventing unconfigured-surface crashes when toggling mid-session) and tracks `CaptureRequest` targets in an `IdentityWeakMap` immune to `mSurfaceSet` hashCode mutations and `.equals()` collisions.
- **Surface Routing:**
  - Preview / `SurfaceView` / `TextureView` / `MediaCodec` surfaces → `EglSurfaceRenderer` (GLES 2.0 with multi-config & Canvas fallback).
  - `YUV_420_888`, `NV21`, `YV12`, `RGBA_8888` `ImageReader` surfaces (including untracked NDK `AImageReader`) → `ImageWriter` + stride-safe `PlaneBuffers`.
  - `JPEG` / `JPEG_R` still captures → `ImageWriter.Builder` 1D BLOB (API 33–37) with automatic 1D shadow `ImageReader` fallback (API 31–32 & strict Gralloc) and progressive downscale so `FF D9` EOI is never truncated.

### Legacy Camera1 (`Camera1Hook`)
- Redirects `setPreviewTexture` and `setPreviewDisplay` (with self-hook guard) to an internal dummy `SurfaceTexture`, renders virtual frames via EGL, replaces `NV21` buffers in `PreviewCallback.onPreviewFrame`, and delivers virtual JPEG bytes in `takePicture`.

---

## Adaptive Device & SoC Profiles

`DeviceCompatibility` inspects device SoC metadata at runtime and selects conservative thermal & memory limits automatically:

| Tier | Matched SoCs / Devices | Recommended FPS | Max JPEG Edge | Max Video Decode | Cache Budget |
| --- | --- | :---: | :---: | :---: | :---: |
| **FLAGSHIP** | Snapdragon 8-series, Dimensity 8xxx/9xxx, Google Tensor, Exynos 2xxx | `30 FPS` | `2560 px` | `1440 px` | `48 MB` |
| **MID_RANGE** | Snapdragon 7-series / 695 / 6 Gen, Dimensity 6xxx–7xxx, Exynos 1380+, Kirin | `24 FPS` | `2560 px` | `1280 px` | `32 MB` |
| **BUDGET** | MediaTek Helio G/P/A (`MT67xx`), Snapdragon 4xx/662/680/685, Exynos 850/1280, Unisoc | `20 FPS` | `2048 px` | `1080 px` | `20 MB` |
| **GENERIC** | Any other Android 12–17 device or emulator | `24 FPS` | `2048 px` | `1280 px` | `24 MB` |

---

## Languages

MirageCam follows the system locale automatically and declares `android:localeConfig` for **Android 13–17 Per-App Language** selection in System Settings:

- **English** (`en`, default)
- **Русский** (`ru`)
- **Français** (`fr`)
- **Deutsch** (`de`)
- **Español** (`es`)
- **Português (Brasil)** (`pt-BR`)
- **简体中文** (`zh-CN`)

---

## Installation & Setup

### Requirements
- **Android 12–17** (`minSdk 31`, `compileSdk 37`, `targetSdk 37`)
- **Root + LSPosed / Vector** supporting New `XSharedPreferences` (`xposedminversion >= 93`)

### Steps
1. Download **`MirageCam-1.1.apk`** from [Releases](https://github.com/seroxiko/MirageCam/releases/tag/v1.1) and install it.
2. Open **LSPosed Manager** (or Vector), enable **MirageCam**, and select only the target camera apps in **Scope** *(do not select System Framework or System UI)*.
3. Restart **MirageCam** and confirm the status card turns cyan (**Module active**).
4. Pick a **photo** or **video**, tune framing/presets as needed, and toggle **Enable virtual camera**.
5. Reopen the camera in your target app.

### OEM ROM Notes (MIUI / HyperOS / ColorOS / Realme UI / Funtouch / EMUI)
For **video mode**, enable **Autostart** and set **Battery → Unrestricted** for MirageCam so background URI grant broadcasts are never blocked when MirageCam is swiped from recents.

### Debugging
Enable **Verbose logs** inside MirageCam and inspect output via:
```bash
adb logcat -s MirageCam
```

---

## Privacy & Security Architecture

- **Zero network / sensor permissions:** MirageCam requests neither `INTERNET`, `CAMERA`, nor `RECORD_AUDIO`.
- **Scoped configuration sync:** Settings and preview thumbnails sync exclusively through LSPosed New `XSharedPreferences` to apps explicitly enabled in Scope.
- **Capability-based private video sharing:** Imported videos stay inside private app storage (`files/video/`). `VideoContentProvider` (`exported="false"`, `grantUriPermissions="true"`) validates a per-selection 256-bit `SecureRandom` token in constant time (`MessageDigest.isEqual`), while `VideoAccessReceiver` verifies caller identity via kernel-authenticated `PendingIntent.creatorUid` / `creatorPackage` (and `sentFromUid` on API 34+). Old URI grants are revoked automatically upon replacement.
- See [SECURITY.md](SECURITY.md) for vulnerability reporting.

---

## Building from Source

### Prerequisites
- **JDK 17 or 21**
- **Android SDK** (`platforms;android-37.0`, `build-tools;36.0.0`)
- Bundled **Gradle Wrapper 9.6.0** (AGP `9.3.3`)

### Build & Test Commands

**Linux / macOS:**
```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

**Windows (PowerShell):**
```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleRelease
```

### Release Signing
`assembleRelease` falls back to debug signing when no release keystore is configured. For a release-signed APK, either copy `keystore.properties.example` → `keystore.properties` (ignored by Git) or provide `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` environment variables.

---

## Contributing

Bug reports, device compatibility profiles, translations, and pull requests are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md).

---

## Support the Project

> **Enjoying MirageCam?**
> If this project saves you time in development, QA, or privacy testing, please consider giving it a **[⭐ Star on GitHub](https://github.com/seroxiko/MirageCam)** — it helps others discover the module and supports future Android updates!

---

## License

Released under the [MIT License](LICENSE).
