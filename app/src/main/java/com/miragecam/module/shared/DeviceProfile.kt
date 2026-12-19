package com.miragecam.module.shared

import android.os.Build

enum class DeviceTier {
    FLAGSHIP,
    MID_RANGE,
    BUDGET,
    GENERIC
}

/**
 * Hardware-adaptive runtime profile for Android 12-17 devices across Qualcomm Snapdragon,
 * MediaTek Dimensity/Helio, Google Tensor, Samsung Exynos, HiSilicon Kirin, and Unisoc SoCs.
 */
data class DeviceProfile(
    val tier: DeviceTier,
    val displayName: String,
    val socLabel: String,
    val recommendedFps: Int,
    val maxJpegEdgePx: Int,
    val maxVideoEdgePx: Int,
    val cacheBudgetBytes: Long,
    val maxCachedBitmaps: Int,
    val maxCachedYuv: Int,
    val jpegBlobCandidateSizes: IntArray,
    val preferredDummySizes: Array<Pair<Int, Int>>,
    val preferSmallDummyYuv: Boolean,
    val isMediaTek: Boolean,
    val isQualcomm: Boolean,
    val hasAggressiveBgLimits: Boolean
) {
    val summaryLabel: String
        get() = "$displayName ($socLabel · ${recommendedFps} FPS · JPEG≤${maxJpegEdgePx}px)"

    companion object {
        val current: DeviceProfile by lazy {
            detect(
                device = safeStr { Build.DEVICE },
                model = safeStr { Build.MODEL },
                product = safeStr { Build.PRODUCT },
                hardware = safeStr { Build.HARDWARE },
                board = safeStr { Build.BOARD },
                socModel = safeStr { Build.SOC_MODEL },
                manufacturer = safeStr { Build.MANUFACTURER }
            )
        }

        private inline fun safeStr(block: () -> String?): String {
            return try {
                block().orEmpty()
            } catch (_: Throwable) {
                ""
            }
        }

        fun detect(
            device: String,
            model: String,
            product: String,
            hardware: String,
            board: String,
            socModel: String,
            manufacturer: String
        ): DeviceProfile {
            return com.miragecam.module.compat.DeviceCompatibility.detect(
                device, model, product, hardware, board, socModel, manufacturer
            )
        }
    }
}
