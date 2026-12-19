# Changelog

All notable changes to MirageCam will be documented in this file.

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
