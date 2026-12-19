package com.miragecam.module.shared

import android.content.SharedPreferences

enum class LensFilter(val code: Int) {
    ALL(0),
    BACK_ONLY(1),
    FRONT_ONLY(2);

    fun matchesLensFacing(lensFacing: Int?): Boolean {
        if (this == ALL || lensFacing == null) return true
        // CameraCharacteristics.LENS_FACING_FRONT == 0, LENS_FACING_BACK == 1
        return when (this) {
            ALL -> true
            BACK_ONLY -> lensFacing == 1
            FRONT_ONLY -> lensFacing == 0
        }
    }

    companion object {
        fun fromCode(code: Int): LensFilter = entries.firstOrNull { it.code == code } ?: ALL
    }
}

enum class ScaleMode(val code: Int) {
    CENTER_CROP(0),
    FIT_CENTER(1);

    companion object {
        fun fromCode(code: Int): ScaleMode = entries.firstOrNull { it.code == code } ?: CENTER_CROP
    }
}

data class VCamConfig(
    val enabled: Boolean = false,
    val lensFilter: LensFilter = LensFilter.ALL,
    val scaleMode: ScaleMode = ScaleMode.CENTER_CROP,
    val rotationQuarter: Int = 0,
    val fineRotation: Float = 0f,
    val mirrorH: Boolean = false,
    val mirrorV: Boolean = false,
    val zoom: Float = 1.0f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val autoSensorOrientation: Boolean = true,
    val previewSensorRotation: Boolean = false,
    val autoPreviewAspect: Boolean = true,
    val autoMirrorFront: Boolean = false,
    val fps: Int = DeviceProfile.current.recommendedFps,
    val debugLog: Boolean = false,
    val configRevision: Long = 0L,
    val photoRevision: Long = 0L,
    val photoWidth: Int = 0,
    val photoHeight: Int = 0,
    val photoBytesSize: Int = 0,
    val videoRevision: Long = 0L,
    val videoToken: String = ""
) {
    val totalUserRotationDegrees: Float
        get() = rotationQuarter.toFloat() + fineRotation

    val hasPhoto: Boolean
        get() = photoRevision > 0L && photoBytesSize > 0

    companion object {
        fun fromPrefs(prefs: SharedPreferences): VCamConfig {
            val defaultFps = DeviceProfile.current.recommendedFps
            return VCamConfig(
                enabled = prefs.getBoolean(VCamPrefsContract.KEY_ENABLED, false),
                lensFilter = LensFilter.fromCode(prefs.getInt(VCamPrefsContract.KEY_LENS_FILTER, 0)),
                scaleMode = ScaleMode.fromCode(prefs.getInt(VCamPrefsContract.KEY_SCALE_MODE, 0)),
                rotationQuarter = normalizeQuarter(prefs.getInt(VCamPrefsContract.KEY_ROTATION_QUARTER, 0)),
                fineRotation = prefs.getFloat(VCamPrefsContract.KEY_FINE_ROTATION, 0f).coerceIn(-45f, 45f),
                mirrorH = prefs.getBoolean(VCamPrefsContract.KEY_MIRROR_H, false),
                mirrorV = prefs.getBoolean(VCamPrefsContract.KEY_MIRROR_V, false),
                zoom = prefs.getFloat(VCamPrefsContract.KEY_ZOOM, 1.0f).coerceIn(0.5f, 3.0f),
                panX = prefs.getFloat(VCamPrefsContract.KEY_PAN_X, 0f).coerceIn(-1f, 1f),
                panY = prefs.getFloat(VCamPrefsContract.KEY_PAN_Y, 0f).coerceIn(-1f, 1f),
                autoSensorOrientation = prefs.getBoolean(VCamPrefsContract.KEY_AUTO_SENSOR_ORIENTATION, true),
                previewSensorRotation = prefs.getBoolean(VCamPrefsContract.KEY_PREVIEW_SENSOR_ROTATION, false),
                autoPreviewAspect = prefs.getBoolean(VCamPrefsContract.KEY_AUTO_PREVIEW_ASPECT, true),
                autoMirrorFront = prefs.getBoolean(VCamPrefsContract.KEY_AUTO_MIRROR_FRONT, false),
                fps = prefs.getInt(VCamPrefsContract.KEY_FPS, defaultFps).coerceIn(5, 30),
                debugLog = prefs.getBoolean(VCamPrefsContract.KEY_DEBUG_LOG, false),
                configRevision = prefs.getLong(VCamPrefsContract.KEY_CONFIG_REV, 0L),
                photoRevision = prefs.getLong(VCamPrefsContract.KEY_PHOTO_REV, 0L),
                photoWidth = prefs.getInt(VCamPrefsContract.KEY_PHOTO_WIDTH, 0),
                photoHeight = prefs.getInt(VCamPrefsContract.KEY_PHOTO_HEIGHT, 0),
                photoBytesSize = prefs.getInt(VCamPrefsContract.KEY_PHOTO_BYTES, 0),
                videoRevision = prefs.getLong("video_revision", 0L),
                videoToken = prefs.getString("video_token", "").orEmpty()
            )
        }

        fun normalizeQuarter(deg: Int): Int {
            val m = ((deg % 360) + 360) % 360
            return when {
                m < 45 || m >= 315 -> 0
                m < 135 -> 90
                m < 225 -> 180
                else -> 270
            }
        }
    }
}
