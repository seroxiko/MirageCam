package com.miragecam.module.shared

object VCamPrefsContract {
    const val MODULE_PACKAGE = "com.miragecam.module"
    const val CONFIG_PREFS_NAME = "vcam_config"
    const val MEDIA_PREFS_NAME = "vcam_media"
    const val PRESETS_PREFS_NAME = "vcam_presets"

    const val BASE64_CHUNK_SIZE = 32 * 1024
    const val MAX_IMPORT_EDGE_PX = 2048
    const val IMPORT_JPEG_QUALITY = 92

    // Config keys
    const val KEY_ENABLED = "enabled"
    const val KEY_LENS_FILTER = "lens_filter"
    const val KEY_SCALE_MODE = "scale_mode"
    const val KEY_ROTATION_QUARTER = "rotation_quarter"
    const val KEY_FINE_ROTATION = "fine_rotation"
    const val KEY_MIRROR_H = "mirror_h"
    const val KEY_MIRROR_V = "mirror_v"
    const val KEY_ZOOM = "zoom"
    const val KEY_PAN_X = "pan_x"
    const val KEY_PAN_Y = "pan_y"
    const val KEY_AUTO_SENSOR_ORIENTATION = "auto_sensor_orientation"
    const val KEY_PREVIEW_SENSOR_ROTATION = "preview_sensor_rotation"
    const val KEY_AUTO_PREVIEW_ASPECT = "auto_preview_aspect"
    const val KEY_AUTO_MIRROR_FRONT = "auto_mirror_front"
    const val KEY_FPS = "fps"
    const val KEY_DEBUG_LOG = "debug_log"
    const val KEY_CONFIG_REV = "config_rev"
    const val KEY_PHOTO_REV = "photo_rev"
    const val KEY_PHOTO_WIDTH = "photo_width"
    const val KEY_PHOTO_HEIGHT = "photo_height"
    const val KEY_PHOTO_BYTES = "photo_bytes"

    // Media chunk keys
    const val KEY_MEDIA_REV = "media_rev"
    const val KEY_CHUNK_COUNT = "chunk_count"
    const val KEY_CHUNK_PREFIX = "chunk_"
}
