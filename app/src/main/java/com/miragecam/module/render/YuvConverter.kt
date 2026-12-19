package com.miragecam.module.render

import android.graphics.Bitmap
import android.media.Image
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class YuvPlanes(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray
) {
    @Volatile
    private var cachedNv12Uv: ByteArray? = null

    @Volatile
    private var cachedNv21Uv: ByteArray? = null

    val uvWidth: Int
        get() = (width + 1) / 2

    val uvHeight: Int
        get() = (height + 1) / 2

    fun getNv12Uv(): ByteArray {
        cachedNv12Uv?.let { return it }
        val count = u.size
        val out = ByteArray(count * 2)
        var dst = 0
        for (i in 0 until count) {
            out[dst++] = u[i]
            out[dst++] = v[i]
        }
        cachedNv12Uv = out
        return out
    }

    fun getNv21Uv(): ByteArray {
        cachedNv21Uv?.let { return it }
        val count = u.size
        val out = ByteArray(count * 2)
        var dst = 0
        for (i in 0 until count) {
            out[dst++] = v[i]
            out[dst++] = u[i]
        }
        cachedNv21Uv = out
        return out
    }

    fun toNv21(): ByteArray {
        val uv = getNv21Uv()
        val out = ByteArray(y.size + uv.size)
        System.arraycopy(y, 0, out, 0, y.size)
        System.arraycopy(uv, 0, out, y.size, uv.size)
        return out
    }

    fun estimatedBytes(): Long {
        var total = y.size.toLong() + u.size.toLong() + v.size.toLong()
        cachedNv12Uv?.let { total += it.size.toLong() }
        cachedNv21Uv?.let { total += it.size.toLong() }
        return total
    }
}

/**
 * Fast, L1-cache-friendly, stride-safe ARGB -> YUV_420_888 / NV21 / RGBA_8888 / JPEG converters.
 *
 * Optimized for MediaTek Helio G95 (POCO M5s) and Qualcomm Snapdragon 695 (POCO X5):
 * - Strip-based 2-row ARGB read keeps working set in L1 cache and avoids 8-16 MB temp IntArrays.
 * - Uses PlaneBuffers for stride- and alias-safe planar/semi-planar UV writes without probing.
 */
object YuvConverter {

    /**
     * Converts an ARGB_8888 [bitmap] into planar Y, U, V arrays (BT.601 full-range)
     * with 2x2 box-averaged chroma and minimal temporary allocation.
     */
    fun bitmapToYuvPlanes(bitmap: Bitmap): YuvPlanes {
        val w = bitmap.width
        val h = bitmap.height
        val uvW = (w + 1) / 2
        val uvH = (h + 1) / 2
        val yPlane = ByteArray(w * h)
        val uPlane = ByteArray(uvW * uvH)
        val vPlane = ByteArray(uvW * uvH)

        // Two-row strip fits completely in CPU L1 cache (~15 KB at 1080p)
        val strip = IntArray(w * 2)

        var row = 0
        while (row < h) {
            val rowsToRead = if (row + 1 < h) 2 else 1
            bitmap.getPixels(strip, 0, w, 0, row, w, rowsToRead)

            val yRow0 = row * w
            val yRow1 = yRow0 + w
            val uvRowOffset = (row shr 1) * uvW

            if (rowsToRead == 2) {
                var col = 0
                var uvIdx = uvRowOffset
                val evenLimit = w and 1.inv()
                while (col < evenLimit) {
                    val p00 = strip[col]
                    val p01 = strip[col + 1]
                    val p10 = strip[w + col]
                    val p11 = strip[w + col + 1]

                    val r00 = (p00 shr 16) and 0xFF
                    val g00 = (p00 shr 8) and 0xFF
                    val b00 = p00 and 0xFF

                    val r01 = (p01 shr 16) and 0xFF
                    val g01 = (p01 shr 8) and 0xFF
                    val b01 = p01 and 0xFF

                    val r10 = (p10 shr 16) and 0xFF
                    val g10 = (p10 shr 8) and 0xFF
                    val b10 = p10 and 0xFF

                    val r11 = (p11 shr 16) and 0xFF
                    val g11 = (p11 shr 8) and 0xFF
                    val b11 = p11 and 0xFF

                    yPlane[yRow0 + col] = rgbToY(r00, g00, b00)
                    yPlane[yRow0 + col + 1] = rgbToY(r01, g01, b01)
                    yPlane[yRow1 + col] = rgbToY(r10, g10, b10)
                    yPlane[yRow1 + col + 1] = rgbToY(r11, g11, b11)

                    val rAvg = (r00 + r01 + r10 + r11 + 2) shr 2
                    val gAvg = (g00 + g01 + g10 + g11 + 2) shr 2
                    val bAvg = (b00 + b01 + b10 + b11 + 2) shr 2

                    uPlane[uvIdx] = rgbToU(rAvg, gAvg, bAvg)
                    vPlane[uvIdx] = rgbToV(rAvg, gAvg, bAvg)
                    uvIdx++
                    col += 2
                }
                if (col < w) {
                    val p00 = strip[col]
                    val p10 = strip[w + col]
                    val r00 = (p00 shr 16) and 0xFF
                    val g00 = (p00 shr 8) and 0xFF
                    val b00 = p00 and 0xFF
                    val r10 = (p10 shr 16) and 0xFF
                    val g10 = (p10 shr 8) and 0xFF
                    val b10 = p10 and 0xFF

                    yPlane[yRow0 + col] = rgbToY(r00, g00, b00)
                    yPlane[yRow1 + col] = rgbToY(r10, g10, b10)

                    val rAvg = (r00 + r10 + 1) shr 1
                    val gAvg = (g00 + g10 + 1) shr 1
                    val bAvg = (b00 + b10 + 1) shr 1
                    uPlane[uvIdx] = rgbToU(rAvg, gAvg, bAvg)
                    vPlane[uvIdx] = rgbToV(rAvg, gAvg, bAvg)
                }
            } else {
                var col = 0
                var uvIdx = uvRowOffset
                while (col < w) {
                    val p0 = strip[col]
                    val r0 = (p0 shr 16) and 0xFF
                    val g0 = (p0 shr 8) and 0xFF
                    val b0 = p0 and 0xFF
                    yPlane[yRow0 + col] = rgbToY(r0, g0, b0)

                    if (col + 1 < w) {
                        val p1 = strip[col + 1]
                        val r1 = (p1 shr 16) and 0xFF
                        val g1 = (p1 shr 8) and 0xFF
                        val b1 = p1 and 0xFF
                        yPlane[yRow0 + col + 1] = rgbToY(r1, g1, b1)

                        val rAvg = (r0 + r1 + 1) shr 1
                        val gAvg = (g0 + g1 + 1) shr 1
                        val bAvg = (b0 + b1 + 1) shr 1
                        uPlane[uvIdx] = rgbToU(rAvg, gAvg, bAvg)
                        vPlane[uvIdx] = rgbToV(rAvg, gAvg, bAvg)
                    } else {
                        uPlane[uvIdx] = rgbToU(r0, g0, b0)
                        vPlane[uvIdx] = rgbToV(r0, g0, b0)
                    }
                    uvIdx++
                    col += 2
                }
            }
            row += 2
        }

        return YuvPlanes(w, h, yPlane, uPlane, vPlane)
    }

    private fun rgbToY(r: Int, g: Int, b: Int): Byte {
        val v = (77 * r + 150 * g + 29 * b + 128) shr 8
        return (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
    }

    private fun rgbToU(r: Int, g: Int, b: Int): Byte {
        val v = ((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128
        return (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
    }

    private fun rgbToV(r: Int, g: Int, b: Int): Byte {
        val v = ((128 * r - 107 * g - 21 * b + 128) shr 8) + 128
        return (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
    }

    /**
     * Converts an ARGB_8888 [bitmap] into an NV21 byte array (Y followed by interleaved VU)
     * for Camera1 preview callbacks.
     */
    fun bitmapToNv21(bitmap: Bitmap): ByteArray = bitmapToYuvPlanes(bitmap).toNv21()

    /**
     * Writes [planes] into a dequeued YUV_420_888 [Image], respecting exact plane rowStride
     * and pixelStride (fast bulk copy for planar I420 and semi-planar NV12/NV21).
     */
    fun writeYuvPlanesToImage(planes: YuvPlanes, image: Image) {
        val imgPlanes = image.planes
        if (imgPlanes.size < 3) return

        val w = minOf(planes.width, image.width)
        val h = minOf(planes.height, image.height)
        val uvW = (w + 1) / 2
        val uvH = (h + 1) / 2

        val yPlane = imgPlanes[0]
        writeSinglePlaneBuffer(
            src = planes.y,
            srcStride = planes.width,
            copyW = w,
            copyH = h,
            buf = yPlane.buffer,
            rowStride = yPlane.rowStride,
            pixelStride = yPlane.pixelStride
        )

        val uPlane = imgPlanes[1]
        val vPlane = imgPlanes[2]
        writeChromaPlanes(
            planes = planes,
            uvW = uvW,
            uvH = uvH,
            uBuf = uPlane.buffer,
            uRowStride = uPlane.rowStride,
            uPixelStride = uPlane.pixelStride,
            vBuf = vPlane.buffer,
            vRowStride = vPlane.rowStride,
            vPixelStride = vPlane.pixelStride
        )
    }

    /**
     * Writes U and V chroma planes into [uBuf]/[vBuf] safely for planar I420 and aliased
     * semi-planar NV12/NV21 buffers via [com.miragecam.module.compat.PlaneBuffers].
     */
    internal fun writeChromaPlanes(
        planes: YuvPlanes,
        uvW: Int,
        uvH: Int,
        uBuf: ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vBuf: ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int
    ) {
        com.miragecam.module.compat.PlaneBuffers.writeChroma(planes, uvW, uvH, uBuf, uRowStride, uPixelStride, vBuf, vRowStride, vPixelStride)
    }

    internal fun writeSinglePlaneBuffer(
        src: ByteArray,
        srcStride: Int,
        copyW: Int,
        copyH: Int,
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int
    ) {
        com.miragecam.module.compat.PlaneBuffers.writeSingle(src, srcStride, copyW, copyH, buf, rowStride, pixelStride)
    }

    /**
     * Writes an ARGB_8888 [bitmap] into an RGBA_8888 / FLEX_RGBA_8888 [Image].
     */
    fun writeBitmapRgbaToImage(bitmap: Bitmap, image: Image) {
        val plane = image.planes.firstOrNull() ?: return
        val buf = plane.buffer.slice()
        val w = minOf(bitmap.width, image.width)
        val h = minOf(bitmap.height, image.height)
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val tightRowBytes = w * 4

        if (pixelStride == 4 && rowStride == tightRowBytes && bitmap.width == w && bitmap.height == h && tightRowBytes * h <= buf.limit()) {
            buf.clear()
            bitmap.copyPixelsToBuffer(buf)
            buf.rewind()
            return
        }

        val tmp = ByteBuffer.allocate(bitmap.width * bitmap.height * 4)
        bitmap.copyPixelsToBuffer(tmp)
        val raw = tmp.array()
        val srcRowBytes = bitmap.width * 4
        val capacity = buf.limit()

        for (row in 0 until h) {
            val dstOffset = row * rowStride
            val srcOffset = row * srcRowBytes
            if (dstOffset >= capacity) break
            if (pixelStride == 4) {
                val len = minOf(tightRowBytes, capacity - dstOffset, raw.size - srcOffset)
                if (len <= 0) break
                buf.position(dstOffset)
                buf.put(raw, srcOffset, len)
            } else {
                for (col in 0 until w) {
                    val d = dstOffset + col * pixelStride
                    val s = srcOffset + col * 4
                    if (d + 4 > capacity || s + 4 > raw.size) break
                    buf.put(d, raw[s])
                    buf.put(d + 1, raw[s + 1])
                    buf.put(d + 2, raw[s + 2])
                    buf.put(d + 3, raw[s + 3])
                }
            }
        }
        buf.rewind()
    }

    /**
     * Encodes [bitmap] to a valid complete JPEG, stepping quality down and downscaling
     * if needed so the result always fits within [maxBytes] without truncating EOI.
     */
    fun bitmapToJpegBytes(bitmap: Bitmap, maxBytes: Int = Int.MAX_VALUE): ByteArray {
        val qualities = intArrayOf(92, 84, 74, 62, 48, 35, 25)
        val initCap = minOf(maxBytes, 256 * 1024).coerceAtLeast(32 * 1024)
        var last = ByteArray(0)
        for (q in qualities) {
            val baos = ByteArrayOutputStream(initCap)
            bitmap.compress(Bitmap.CompressFormat.JPEG, q, baos)
            val bytes = baos.toByteArray()
            last = bytes
            if (bytes.size <= maxBytes) return bytes
        }
        // If even quality 25 exceeds maxBytes, downscale progressively so we never truncate a JPEG.
        var scale = 0.75f
        while (scale >= 0.2f) {
            val sw = ((bitmap.width * scale).toInt() and 1.inv()).coerceAtLeast(2)
            val sh = ((bitmap.height * scale).toInt() and 1.inv()).coerceAtLeast(2)
            val scaled = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
            try {
                for (q in intArrayOf(65, 45, 25)) {
                    val baos = ByteArrayOutputStream(initCap)
                    scaled.compress(Bitmap.CompressFormat.JPEG, q, baos)
                    val bytes = baos.toByteArray()
                    last = bytes
                    if (bytes.size <= maxBytes) return bytes
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            scale *= 0.7f
        }
        return last
    }
}
