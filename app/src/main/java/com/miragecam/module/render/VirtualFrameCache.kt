package com.miragecam.module.render

import android.graphics.Bitmap
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.FrameTransform
import com.miragecam.module.shared.VCamConfig
import java.lang.ref.WeakReference

/**
 * Byte-budgeted LRU cache for rendered bitmaps, YUV planes, NV21 frames, and JPEG bytes
 * keyed by (dimensions, transform, configRevision, photoRevision).
 *
 * Tuned for low-to-mid RAM MIUI/HyperOS devices (POCO M5s 4-6GB / POCO X5 6-8GB):
 * - Temporary ARGB bitmaps rendered solely for YUV/NV21/JPEG conversion are recycled immediately
 *   instead of remaining pinned in heap.
 * - Enforces DeviceProfile.cacheBudgetBytes to avoid MIUI LMK kills and GC stalls.
 */
class VirtualFrameCache(
    private val budgetBytes: Long = DeviceProfile.current.cacheBudgetBytes,
    private val maxBitmaps: Int = DeviceProfile.current.maxCachedBitmaps,
    private val maxYuv: Int = DeviceProfile.current.maxCachedYuv
) {

    /**
     * Value-only key (no strong Bitmap reference) so EGL SurfaceSlot.uploadedKey never pins
     * old decoded video frames in heap after cache eviction.
     */
    data class FrameKey(
        val width: Int,
        val height: Int,
        val extraRot: Int,
        val extraMirrorH: Boolean,
        val configRev: Long,
        val photoRev: Long,
        val sourceGen: Long
    )

    private var trackedSourceRef: WeakReference<Bitmap>? = null
    private var trackedSourceGen: Long = 0L
    private var trackedConfigRev: Long = -1L
    private var trackedPhotoRev: Long = -1L

    private val bitmapCache = LinkedHashMap<FrameKey, Bitmap>(4, 0.75f, true)
    private val yuvCache = LinkedHashMap<FrameKey, YuvPlanes>(4, 0.75f, true)
    private val nv21Cache = LinkedHashMap<FrameKey, ByteArray>(2, 0.75f, true)
    private val jpegCache = LinkedHashMap<FrameKey, ByteArray>(2, 0.75f, true)

    @Synchronized
    private fun resolveSourceGen(source: Bitmap, config: VCamConfig): Long {
        if (config.configRevision != trackedConfigRev ||
            config.photoRevision != trackedPhotoRev ||
            source !== trackedSourceRef?.get()
        ) {
            trackedSourceRef = WeakReference(source)
            trackedSourceGen++
            clearInternal()
            trackedConfigRev = config.configRevision
            trackedPhotoRev = config.photoRevision
        }
        return trackedSourceGen
    }

    fun makeKey(
        width: Int,
        height: Int,
        config: VCamConfig,
        source: Bitmap,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false
    ): FrameKey {
        val normRot = ((extraRotationDegrees % 360) + 360) % 360
        val gen = resolveSourceGen(source, config)
        return FrameKey(width, height, normRot, extraMirrorH, config.configRevision, config.photoRevision, gen)
    }

    @Synchronized
    fun getBitmap(
        source: Bitmap,
        width: Int,
        height: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false
    ): Pair<FrameKey, Bitmap> {
        val gen = resolveSourceGen(source, config)
        val normRot = ((extraRotationDegrees % 360) + 360) % 360
        val key = FrameKey(width, height, normRot, extraMirrorH, config.configRevision, config.photoRevision, gen)
        val cached = bitmapCache[key]
        if (cached != null && !cached.isRecycled) {
            return key to cached
        }
        val rendered = FrameTransform.renderToBitmap(
            source = source,
            targetWidth = width,
            targetHeight = height,
            config = config,
            extraRotationDegrees = normRot,
            extraMirrorH = extraMirrorH
        )
        bitmapCache[key] = rendered
        trimToBudget(protectedBitmapKey = key)
        return key to rendered
    }

    @Synchronized
    fun getYuvPlanes(
        source: Bitmap,
        width: Int,
        height: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false
    ): YuvPlanes {
        val gen = resolveSourceGen(source, config)
        val normRot = ((extraRotationDegrees % 360) + 360) % 360
        val key = FrameKey(width, height, normRot, extraMirrorH, config.configRevision, config.photoRevision, gen)
        yuvCache[key]?.let { return it }

        val existingBmp = bitmapCache[key]?.takeIf { !it.isRecycled }
        val planes = if (existingBmp != null) {
            YuvConverter.bitmapToYuvPlanes(existingBmp)
        } else {
            val tempBmp = FrameTransform.renderToBitmap(
                source = source,
                targetWidth = width,
                targetHeight = height,
                config = config,
                extraRotationDegrees = normRot,
                extraMirrorH = extraMirrorH
            )
            try {
                YuvConverter.bitmapToYuvPlanes(tempBmp)
            } finally {
                tempBmp.recycle()
            }
        }
        yuvCache[key] = planes
        trimToBudget(protectedYuvKey = key)
        return planes
    }

    @Synchronized
    fun getNv21(
        source: Bitmap,
        width: Int,
        height: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false
    ): ByteArray {
        val gen = resolveSourceGen(source, config)
        val normRot = ((extraRotationDegrees % 360) + 360) % 360
        val key = FrameKey(width, height, normRot, extraMirrorH, config.configRevision, config.photoRevision, gen)
        nv21Cache[key]?.let { return it }

        val nv21 = yuvCache[key]?.toNv21() ?: run {
            val existingBmp = bitmapCache[key]?.takeIf { !it.isRecycled }
            if (existingBmp != null) {
                YuvConverter.bitmapToNv21(existingBmp)
            } else {
                val tempBmp = FrameTransform.renderToBitmap(
                    source = source,
                    targetWidth = width,
                    targetHeight = height,
                    config = config,
                    extraRotationDegrees = normRot,
                    extraMirrorH = extraMirrorH
                )
                try {
                    YuvConverter.bitmapToNv21(tempBmp)
                } finally {
                    tempBmp.recycle()
                }
            }
        }
        nv21Cache[key] = nv21
        trimToBudget(protectedNv21Key = key)
        return nv21
    }

    @Synchronized
    fun getJpeg(
        source: Bitmap,
        width: Int,
        height: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false,
        maxBytes: Int = Int.MAX_VALUE
    ): ByteArray {
        val gen = resolveSourceGen(source, config)
        val normRot = ((extraRotationDegrees % 360) + 360) % 360
        val key = FrameKey(width, height, normRot, extraMirrorH, config.configRevision, config.photoRevision, gen)
        val cached = jpegCache[key]
        if (cached != null && cached.size <= maxBytes) {
            return cached
        }

        // Do NOT pin high-res still bitmaps in bitmapCache; recycle temp bitmap right after JPEG encode
        val existingBmp = bitmapCache[key]?.takeIf { !it.isRecycled }
        val bytes = if (existingBmp != null) {
            YuvConverter.bitmapToJpegBytes(existingBmp, maxBytes)
        } else {
            val tempBmp = FrameTransform.renderToBitmap(
                source = source,
                targetWidth = width,
                targetHeight = height,
                config = config,
                extraRotationDegrees = normRot,
                extraMirrorH = extraMirrorH
            )
            try {
                YuvConverter.bitmapToJpegBytes(tempBmp, maxBytes)
            } finally {
                tempBmp.recycle()
            }
        }
        jpegCache[key] = bytes
        trimToBudget(protectedJpegKey = key)
        return bytes
    }

    @Synchronized
    fun clear() {
        clearInternal()
        trackedConfigRev = -1L
        trackedPhotoRev = -1L
        trackedSourceRef = null
        trackedSourceGen++
    }

    private fun clearInternal() {
        bitmapCache.clear()
        yuvCache.clear()
        nv21Cache.clear()
        jpegCache.clear()
    }

    private fun estimateTotalBytes(): Long {
        var total = 0L
        for (b in bitmapCache.values) {
            if (!b.isRecycled) total += b.allocationByteCount.toLong()
        }
        for (y in yuvCache.values) {
            total += y.estimatedBytes()
        }
        for (n in nv21Cache.values) {
            total += n.size.toLong()
        }
        for (j in jpegCache.values) {
            total += j.size.toLong()
        }
        return total
    }

    private fun trimToBudget(
        protectedBitmapKey: FrameKey? = null,
        protectedYuvKey: FrameKey? = null,
        protectedNv21Key: FrameKey? = null,
        protectedJpegKey: FrameKey? = null
    ) {
        while (bitmapCache.size > maxBitmaps) {
            val victim = bitmapCache.keys.firstOrNull { it != protectedBitmapKey } ?: break
            bitmapCache.remove(victim)
        }
        while (yuvCache.size > maxYuv) {
            val victim = yuvCache.keys.firstOrNull { it != protectedYuvKey } ?: break
            yuvCache.remove(victim)
        }
        while (nv21Cache.size > MAX_CACHED_NV21) {
            val victim = nv21Cache.keys.firstOrNull { it != protectedNv21Key } ?: break
            nv21Cache.remove(victim)
        }
        while (jpegCache.size > MAX_CACHED_JPEG) {
            val victim = jpegCache.keys.firstOrNull { it != protectedJpegKey } ?: break
            jpegCache.remove(victim)
        }

        // Enforce aggregate heap budget (evict least-critical caches first: jpeg -> nv21 -> bitmap -> yuv)
        var guard = 0
        while (estimateTotalBytes() > budgetBytes && guard++ < 16) {
            val evicted =
                evictOldest(jpegCache, protectedJpegKey) ||
                    evictOldest(nv21Cache, protectedNv21Key) ||
                    evictOldest(bitmapCache, protectedBitmapKey) ||
                    evictOldest(yuvCache, protectedYuvKey)
            if (!evicted) break
        }
    }

    private fun <V> evictOldest(map: LinkedHashMap<FrameKey, V>, protectedKey: FrameKey?): Boolean {
        val victim = map.keys.firstOrNull { it != protectedKey } ?: return false
        map.remove(victim)
        return true
    }

    companion object {
        private const val MAX_CACHED_NV21 = 2
        private const val MAX_CACHED_JPEG = 2
    }
}
