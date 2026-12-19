package com.miragecam.module.hook

import android.graphics.ImageFormat
import android.graphics.Point
import android.util.Size
import android.view.Surface
import java.lang.reflect.Method

/**
 * Safe reflection helpers for querying internal Surface metadata (default BufferQueue
 * dimensions, native pixel format, and whether a Surface belongs to a hardware video encoder)
 * across Android 12–17 (MIUI 13/14, HyperOS 1/2, AOSP) without hard framework dependencies.
 */
object SurfaceInspector {

    const val HAL_PIXEL_FORMAT_BLOB = 0x21

    private val isHwVideoEncoderMethod: Method? by lazy {
        try {
            val cls = Class.forName("android.hardware.camera2.utils.SurfaceUtils")
            cls.getMethod("isSurfaceForHwVideoEncoder", Surface::class.java).apply {
                isAccessible = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    private val getSurfaceSizeMethod: Method? by lazy {
        try {
            val cls = Class.forName("android.hardware.camera2.utils.SurfaceUtils")
            cls.getMethod("getSurfaceSize", Surface::class.java).apply {
                isAccessible = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    private val getSurfaceFormatMethod: Method? by lazy {
        try {
            val cls = Class.forName("android.hardware.camera2.utils.SurfaceUtils")
            cls.getMethod("getSurfaceFormat", Surface::class.java).apply {
                isAccessible = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    private val getDefaultSizeMethod: Method? by lazy {
        try {
            Surface::class.java.getMethod("getDefaultSize").apply {
                isAccessible = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun isHwVideoEncoder(surface: Surface): Boolean {
        val m = isHwVideoEncoderMethod ?: return false
        return try {
            (m.invoke(null, surface) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Queries the Surface's native BufferQueue format via hidden SurfaceUtils.getSurfaceFormat().
     * Useful for detecting NDK AImageReader or pre-hooked YUV_420_888 / BLOB Surfaces so
     * Mali-G76 / Adreno 619 EGL never tries eglCreateWindowSurface() on them.
     */
    fun getSurfaceFormat(surface: Surface): Int? {
        if (!surface.isValid) return null
        val m = getSurfaceFormatMethod ?: return null
        return try {
            val raw = m.invoke(null, surface) as? Int ?: return null
            if (raw == HAL_PIXEL_FORMAT_BLOB) ImageFormat.JPEG else raw
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns the consumer's current default BufferQueue size (width, height) if available.
     */
    fun getDefaultBufferSize(surface: Surface): Pair<Int, Int>? {
        if (!surface.isValid) return null
        getSurfaceSizeMethod?.let { m ->
            try {
                val sz = m.invoke(null, surface) as? Size
                if (sz != null && sz.width > 0 && sz.height > 0) {
                    return sz.width to sz.height
                }
            } catch (_: Throwable) {
            }
        }
        getDefaultSizeMethod?.let { m ->
            try {
                val pt = m.invoke(surface) as? Point
                if (pt != null && pt.x > 0 && pt.y > 0) {
                    return pt.x to pt.y
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }
}
