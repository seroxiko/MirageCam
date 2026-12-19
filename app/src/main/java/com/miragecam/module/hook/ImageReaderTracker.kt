package com.miragecam.module.hook

import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.WeakHashMap

data class ImageReaderMeta(
    val width: Int,
    val height: Int,
    val format: Int,
    val maxImages: Int
)

/**
 * Tracks target-app ImageReader instances so Camera2Hook knows exact width, height,
 * and ImageFormat (YUV_420_888, JPEG, RGBA_8888, PRIVATE) for any ImageReader Surface.
 *
 * Also provides an Android 12 (API 31-32) / strict-Gralloc shadow 1D JPEG ImageReader fallback:
 * when ImageWriter.Builder.setWidthAndHeight(blobBytes, 1) is unavailable (API < 33) or rejected
 * by vendor Gralloc, we generate a genuine android.media.Image via an internal 1D BLOB ImageReader,
 * queue it for the target reader's acquireNextImage()/acquireLatestImage(), and invoke the app's
 * OnImageAvailableListener seamlessly.
 */
object ImageReaderTracker {

    private const val JPEG_BLOB_TRAILER_SIZE = 8
    private const val CAMERA3_JPEG_BLOB_ID = 0x00FF

    private data class ListenerEntry(
        val listenerRef: WeakReference<ImageReader.OnImageAvailableListener>,
        val handlerRef: WeakReference<Handler>?
    )

    private class ShadowJpegPipe(
        val blobBytes: Int,
        val reader: ImageReader,
        val writer: ImageWriter
    ) {
        fun closeQuietly() {
            try {
                writer.close()
            } catch (_: Throwable) {
            }
            try {
                reader.close()
            } catch (_: Throwable) {
            }
        }
    }

    private val isInternalCreation = ThreadLocal<Boolean>()
    private val mapLock = Any()
    private val surfaceMetaMap = WeakHashMap<Surface, ImageReaderMeta>()
    private val surfaceReaderMap = WeakHashMap<Surface, WeakReference<ImageReader>>()
    private val readerSurfaceMap = WeakHashMap<ImageReader, Surface>()
    private val readerListenerMap = WeakHashMap<ImageReader, ListenerEntry>()
    private val pendingShadowImages = WeakHashMap<ImageReader, ArrayDeque<Image>>()
    private val shadowPipes = WeakHashMap<ImageReader, ShadowJpegPipe>()
    private val shadowImageDims = WeakHashMap<Image, Pair<Int, Int>>()

    @Volatile
    private var hasAnyPendingShadowImages = false

    @Volatile
    private var shadowImageHooked = false

    @Volatile
    private var installed = false

    fun <T> runAsInternal(block: () -> T): T {
        val prev = isInternalCreation.get() ?: false
        isInternalCreation.set(true)
        return try {
            block()
        } finally {
            isInternalCreation.set(prev)
        }
    }

    fun getMeta(surface: Surface?): ImageReaderMeta? {
        if (surface == null) return null
        synchronized(mapLock) {
            return surfaceMetaMap[surface]
        }
    }

    /**
     * Fallback JPEG delivery path for Android 12 (API 31-32, where ImageWriter.Builder doesn't exist)
     * or vendor Gralloc implementations that reject 1D BLOB ImageWriter attachment on a 2D JPEG reader.
     */
    fun deliverShadowJpegImage(
        targetSurface: Surface,
        jpegBytes: ByteArray,
        outW: Int,
        outH: Int,
        timestampNs: Long
    ): Boolean {
        val targetReader: ImageReader
        val listener: ImageReader.OnImageAvailableListener?
        val listenerHandler: Handler?
        val evictedImages = ArrayList<Image>(2)
        synchronized(mapLock) {
            targetReader = surfaceReaderMap[targetSurface]?.get() ?: return false
            val entry = readerListenerMap[targetReader]
            listener = entry?.listenerRef?.get()
            listenerHandler = entry?.handlerRef?.get()
            // Evict excess queued shadow images BEFORE acquiring a new one so maxImages(3)
            // is never exhausted when the target app still holds 1 image open.
            pendingShadowImages[targetReader]?.let { queue ->
                while (queue.size >= 2) {
                    queue.pollFirst()?.let { evictedImages.add(it) }
                }
            }
        }
        for (old in evictedImages) {
            try {
                old.close()
            } catch (_: Throwable) {
            }
        }

        val neededBytes = ((jpegBytes.size + JPEG_BLOB_TRAILER_SIZE + 65535) and 65535.inv())
            .coerceAtLeast(512 * 1024)

        val pipe = getOrCreateShadowPipe(targetReader, neededBytes) ?: return false
        val inImg = try {
            pipe.writer.dequeueInputImage()
        } catch (t: Throwable) {
            VCamLog.e("Shadow JPEG dequeueInputImage failed", t)
            closeShadowPipe(targetReader)
            return false
        }

        val acquiredImage: Image? = try {
            if (inImg.height != 1) {
                inImg.close()
                closeShadowPipe(targetReader)
                return false
            }
            val plane = inImg.planes.firstOrNull()
            if (plane == null) {
                inImg.close()
                return false
            }
            val buf = plane.buffer
            val blobTotalSize = minOf(inImg.width, buf.capacity())
            val writeTrailer = blobTotalSize > JPEG_BLOB_TRAILER_SIZE
            val maxPayload = if (writeTrailer) blobTotalSize - JPEG_BLOB_TRAILER_SIZE else blobTotalSize
            val toWrite = minOf(jpegBytes.size, maxPayload)

            buf.clear()
            buf.put(jpegBytes, 0, toWrite)
            if (writeTrailer) {
                val trailerOffset = blobTotalSize - JPEG_BLOB_TRAILER_SIZE
                buf.order(ByteOrder.LITTLE_ENDIAN)
                buf.putShort(trailerOffset, CAMERA3_JPEG_BLOB_ID.toShort())
                buf.putShort(trailerOffset + 2, 0)
                buf.putInt(trailerOffset + 4, toWrite)
            }
            buf.rewind()
            inImg.timestamp = timestampNs
            pipe.writer.queueInputImage(inImg)

            runAsInternal {
                pipe.reader.acquireNextImage()
            }
        } catch (t: Throwable) {
            try {
                inImg.close()
            } catch (_: Throwable) {
            }
            VCamLog.e("Shadow JPEG pipeline failed", t)
            closeShadowPipe(targetReader)
            return false
        }

        if (acquiredImage == null) {
            VCamLog.e("Shadow JPEG acquireNextImage returned null")
            return false
        }

        ensureShadowImageDimsHooked(acquiredImage.javaClass)
        synchronized(mapLock) {
            shadowImageDims[acquiredImage] = outW to outH
            val queue = pendingShadowImages.getOrPut(targetReader) { ArrayDeque(2) }
            while (queue.size >= 2) {
                try {
                    queue.pollFirst()?.close()
                } catch (_: Throwable) {
                }
            }
            queue.addLast(acquiredImage)
            hasAnyPendingShadowImages = true
        }

        if (listener != null) {
            val dispatchHandler = listenerHandler ?: Handler(Looper.getMainLooper())
            dispatchHandler.post {
                try {
                    listener.onImageAvailable(targetReader)
                } catch (t: Throwable) {
                    VCamLog.e("Shadow JPEG onImageAvailable dispatch failed", t)
                }
            }
        }
        VCamLog.i("Delivered shadow JPEG ${outW}x${outH} (${jpegBytes.size / 1024} KB, ts=$timestampNs)")
        return true
    }

    private fun getOrCreateShadowPipe(targetReader: ImageReader, minBlobBytes: Int): ShadowJpegPipe? {
        synchronized(mapLock) {
            val existing = shadowPipes[targetReader]
            if (existing != null && existing.blobBytes >= minBlobBytes) {
                return existing
            }
            existing?.closeQuietly()
            shadowPipes.remove(targetReader)
        }

        val candidates = intArrayOf(
            maxOf(minBlobBytes, 2 * 1024 * 1024),
            maxOf(minBlobBytes, 1 * 1024 * 1024),
            minBlobBytes
        ).distinct()

        for (blobSize in candidates) {
            var reader: ImageReader? = null
            try {
                val pair = runAsInternal {
                    val r = ImageReader.newInstance(blobSize, 1, ImageFormat.JPEG, 3)
                    reader = r
                    val writer = ImageWriter.newInstance(r.surface, 3, ImageFormat.JPEG)
                    ShadowJpegPipe(blobSize, r, writer)
                }
                synchronized(mapLock) {
                    shadowPipes[targetReader] = pair
                }
                return pair
            } catch (t: Throwable) {
                try {
                    reader?.close()
                } catch (_: Throwable) {
                }
                VCamLog.d("Shadow JPEG pipe alloc (${blobSize / 1024} KB) failed: ${t.message}")
            }
        }
        return null
    }

    private fun closeShadowPipe(reader: ImageReader) {
        synchronized(mapLock) {
            shadowPipes.remove(reader)?.closeQuietly()
        }
    }

    private fun ensureShadowImageDimsHooked(imgClass: Class<*>) {
        if (shadowImageHooked) return
        synchronized(this) {
            if (shadowImageHooked) return
            shadowImageHooked = true
            try {
                XposedBridge.hookAllMethods(imgClass, "getWidth", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val img = param.thisObject as? Image ?: return
                        val dims = synchronized(mapLock) { shadowImageDims[img] } ?: return
                        param.result = dims.first
                    }
                })
                XposedBridge.hookAllMethods(imgClass, "getHeight", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val img = param.thisObject as? Image ?: return
                        val dims = synchronized(mapLock) { shadowImageDims[img] } ?: return
                        param.result = dims.second
                    }
                })
            } catch (t: Throwable) {
                VCamLog.d("Shadow SurfaceImage dims hook skipped: ${t.message}")
            }
        }
    }

    private fun recordReader(reader: ImageReader) {
        if (isInternalCreation.get() == true) return
        try {
            val surface = reader.surface ?: return
            val meta = ImageReaderMeta(
                width = reader.width,
                height = reader.height,
                format = reader.imageFormat,
                maxImages = reader.maxImages
            )
            synchronized(mapLock) {
                surfaceMetaMap[surface] = meta
                surfaceReaderMap[surface] = WeakReference(reader)
                readerSurfaceMap[reader] = surface
            }
            VCamLog.d("Tracked ImageReader: ${meta.width}x${meta.height} fmt=0x${Integer.toHexString(meta.format)} max=${meta.maxImages}")
        } catch (t: Throwable) {
            VCamLog.e("Failed to record ImageReader", t)
        }
    }

    private fun pollShadowImage(reader: ImageReader, latestOnly: Boolean): Image? {
        if (!hasAnyPendingShadowImages) return null
        synchronized(mapLock) {
            val queue = pendingShadowImages[reader] ?: return null
            if (queue.isEmpty()) return null
            val chosen = if (latestOnly) {
                while (queue.size > 1) {
                    try {
                        queue.pollFirst()?.close()
                    } catch (_: Throwable) {
                    }
                }
                queue.pollFirst()
            } else {
                queue.pollFirst()
            }
            if (queue.isEmpty()) {
                pendingShadowImages.remove(reader)
                hasAnyPendingShadowImages = pendingShadowImages.isNotEmpty()
            }
            return chosen
        }
    }

    fun install() {
        if (installed) return
        installed = true

        try {
            XposedBridge.hookAllMethods(ImageReader::class.java, "newInstance", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val reader = param.result as? ImageReader ?: return
                    recordReader(reader)
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook ImageReader.newInstance", t)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                XposedBridge.hookAllMethods(ImageReader.Builder::class.java, "build", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val reader = param.result as? ImageReader ?: return
                        recordReader(reader)
                    }
                })
            } catch (t: Throwable) {
                VCamLog.e("Failed to hook ImageReader.Builder.build", t)
            }
        }

        try {
            XposedBridge.hookAllMethods(
                ImageReader::class.java,
                "setOnImageAvailableListener",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isInternalCreation.get() == true) return
                        val reader = param.thisObject as? ImageReader ?: return
                        val listener = param.args.getOrNull(0) as? ImageReader.OnImageAvailableListener
                        val handler = param.args.getOrNull(1) as? Handler
                        synchronized(mapLock) {
                            if (listener != null) {
                                readerListenerMap[reader] = ListenerEntry(
                                    WeakReference(listener),
                                    handler?.let { WeakReference(it) }
                                )
                            } else {
                                readerListenerMap.remove(reader)
                            }
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook ImageReader.setOnImageAvailableListener", t)
        }

        try {
            XposedBridge.hookAllMethods(ImageReader::class.java, "acquireNextImage", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!hasAnyPendingShadowImages || isInternalCreation.get() == true) return
                    val reader = param.thisObject as? ImageReader ?: return
                    val shadow = pollShadowImage(reader, latestOnly = false)
                    if (shadow != null) {
                        param.result = shadow
                    }
                }
            })
            XposedBridge.hookAllMethods(ImageReader::class.java, "acquireLatestImage", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!hasAnyPendingShadowImages || isInternalCreation.get() == true) return
                    val reader = param.thisObject as? ImageReader ?: return
                    val shadow = pollShadowImage(reader, latestOnly = true)
                    if (shadow != null) {
                        param.result = shadow
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook ImageReader acquire methods", t)
        }

        try {
            XposedBridge.hookAllMethods(ImageReader::class.java, "close", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val reader = param.thisObject as? ImageReader ?: return
                    var pipeToClose: ShadowJpegPipe? = null
                    var imagesToClose: List<Image> = emptyList()
                    synchronized(mapLock) {
                        val surf = readerSurfaceMap.remove(reader)
                        if (surf != null) {
                            surfaceMetaMap.remove(surf)
                            surfaceReaderMap.remove(surf)
                        }
                        readerListenerMap.remove(reader)
                        pipeToClose = shadowPipes.remove(reader)
                        pendingShadowImages.remove(reader)?.let { q ->
                            imagesToClose = q.toList()
                            q.clear()
                        }
                        hasAnyPendingShadowImages = pendingShadowImages.isNotEmpty()
                    }
                    for (img in imagesToClose) {
                        try {
                            img.close()
                        } catch (_: Throwable) {
                        }
                    }
                    pipeToClose?.closeQuietly()
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook ImageReader.close", t)
        }
    }
}
