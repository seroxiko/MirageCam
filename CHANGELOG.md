# Changelog

All notable changes to MirageCam will be documented in this file.

## [1.1] - 2026-12-22

### Added
- **Public-API Surface Origin Tracking (`SurfaceOriginTracker`):** Tracks `SurfaceView`, `TextureView`, raw `SurfaceTexture`, `MediaCodec.createInputSurface()`, and `MediaRecorder.getSurface()` using identity-safe `IdentityWeakMap` tables across Android 12–17 without relying on blocked hidden `SurfaceUtils` APIs.
- **Unified Display Orientation & Aspect Resolver (`DisplayOrientationResolver`):** Automatically reads `TextureView.setTransform(Matrix)`, view rotation, and effective scaled view dimensions to counter-rotate explicit 90°/180°/270° preview transforms and prevent portrait/landscape aspect squashing across Camera2, CameraX, Flutter, and Camera1 apps.
- **GitHub Star Support Card & Dynamic Version Badge:** Added a localized 7-language GitHub Star card in the app footer (`MainActivity`) and bound the header version pill dynamically to `BuildConfig.VERSION_NAME`.
- **Expanded Render Diagnostics & Unit Tests:** Added detailed `EGL`/`Canvas`/`ImageWriter` render spec logging (`kind`, `sensorOri`, `view`, `vRot`, `prevRot`, `autoAsp`) and 9 new unit tests in `DisplayOrientationResolverTest` (33 unit tests total).

### Fixed
- **Display Surface Misclassification:** Prevented `SurfaceView`, `TextureView`, `SurfaceTexture`, and hardware video encoder surfaces from ever being misclassified as untracked `RGBA_8888 ImageReader` surfaces (which previously bypassed preview orientation/aspect logic), while preserving NDK `RGBA_8888 AImageReader` detection via CPU-read usage bits.
- **Duplicate Vendor Video Decoder Rotation:** Added GL transform matrix inspection (`90° / 180° / 270°`) in `HardwareVideoDecoder` so vendor `MediaCodec` decoders that ignore `KEY_ROTATION = 0` no longer double-rotate portrait or upside-down videos.
- **Mid-Session Disable Safety:** Added `restoreRequestRealTargetsIfDummy()` and session-scoped probe cache resets in `Camera2Hook` to prevent `CaptureRequest contains unconfigured Surface` crashes when toggling MirageCam off between `CaptureRequest.build()` and `createCaptureSession()`.
- **Synchronous `XSharedPreferences` Sync:** Added `xposedsharedprefs` metadata in `AndroidManifest.xml`, switched UI toggles and debounced slider saves in `MainActivity` to synchronous `commit()`, and hardened `HookConfigReader` against empty initial prefs.
- **Audio & Video Edge Cases:** Muted unaligned `AudioRecord` direct `ByteBuffer` reads instead of returning early, added a `frameAtTime` thumbnail fallback when importing videos without a `0 ms` sync frame, and fixed aspect-ratio handling for `180°`-rotated portrait views.

## [1.0] - 2026-12-20

### Added
- Initial public open-source release (`versionCode 1`, `versionName 1.0`, `com.miragecam.module`).
- Full **Android 12–17 (API 31–37)** support: compiled and targeted against Android 17 (API 37), native edge-to-edge window insets, predictive back navigation, Android 13+ Material You monochrome themed icon, and Camera2 API 36/37 `updateOutputConfigurations` + `JPEG_R` / `HEIC_ULTRAHDR` compatibility.
- **Prism Glass Material 3 UI** with deep indigo backdrop, frosted glass cards, Violet → Cyan neo-gradient accents, rounded viewfinder preview with cyan corner brackets, and responsive layout for phones, tablets, and foldables.
- Virtual photo and looping video camera across **Camera2**, **CameraX**, and legacy **Camera1** with EGL ES 2.0 + Canvas fallback, stride-safe `ImageWriter` YUV/RGBA delivery, and 1D BLOB / shadow `ImageReader` JPEG still capture.
- Hardware-accelerated video decoding (`MediaCodec` + OES texture) with tier-capped GPU downscaling, `firstPtsUs` synchronization, EOS stall protection, and `MediaMetadataRetriever` fallback.
- Synchronized video audio replacement for Java `AudioRecord` (`8/16/24/32-bit` & `float` PCM) with overload re-entrancy protection and continuous drift-compensated sample cursor.
- Adaptive multi-device & multi-SoC profiling (`FLAGSHIP`, `MID_RANGE`, `BUDGET`, `GENERIC`) across Qualcomm Snapdragon, MediaTek Dimensity/Helio, Google Tensor, Samsung Exynos, HiSilicon Kirin, and Unisoc.
- 7 built-in languages: English (default), Russian, French, German, Spanish, Portuguese (Brazil), and Simplified Chinese, with Android 13–17 per-app `localeConfig`.
- Capability-based private video sharing (`VideoContentProvider` + `PendingIntent`-verified `VideoAccessReceiver`) with grant reuse and revocation.
- GitHub Actions CI/CD workflow for automated unit testing and tagged APK releases.
