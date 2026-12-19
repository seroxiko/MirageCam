package com.miragecam.module.render

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class YuvConverterTest {

    private fun samplePlanes(width: Int = 6, height: Int = 4): YuvPlanes {
        val uvW = (width + 1) / 2
        val uvH = (height + 1) / 2
        val y = ByteArray(width * height) { (it + 10).toByte() }
        val u = ByteArray(uvW * uvH) { (0x40 + it).toByte() }
        val v = ByteArray(uvW * uvH) { (0x90 + it).toByte() }
        return YuvPlanes(width, height, y, u, v)
    }

    @Test
    fun writeChromaPlanes_nv12FullAndPaddedStride() {
        val planes = samplePlanes(6, 4) // uv = 3x2 -> 6 bytes per UV row
        val rowStride = 16 // simulates Adreno/Mali stride padding
        val backing = ByteBuffer.allocateDirect(rowStride * 2)
        val uBuf = backing.duplicate()
        backing.position(1)
        val vBuf = backing.slice()

        YuvConverter.writeChromaPlanes(
            planes = planes,
            uvW = 3,
            uvH = 2,
            uBuf = uBuf,
            uRowStride = rowStride,
            uPixelStride = 2,
            vBuf = vBuf,
            vRowStride = rowStride,
            vPixelStride = 2
        )

        for (r in 0 until 2) {
            for (c in 0 until 3) {
                val idx = r * 3 + c
                assertEquals("U($r,$c)", planes.u[idx], uBuf.get(r * rowStride + c * 2))
                assertEquals("V($r,$c)", planes.v[idx], vBuf.get(r * rowStride + c * 2))
            }
        }
    }

    @Test
    fun writeChromaPlanes_nv12TruncatedPrimaryTail() {
        // Real Android BufferQueue NV12 slice: uBuf has size (uvH * rowStride - 1), stopping at last U byte
        val planes = samplePlanes(6, 4) // uv = 3x2 -> rowBytes = 6
        val rowStride = 6
        val backing = ByteBuffer.allocateDirect(12)
        backing.limit(11)
        val uBuf = backing.slice()
        backing.clear()
        backing.position(1)
        val vBuf = backing.slice() // capacity 11, covers last V at index 10

        YuvConverter.writeChromaPlanes(
            planes = planes,
            uvW = 3,
            uvH = 2,
            uBuf = uBuf,
            uRowStride = rowStride,
            uPixelStride = 2,
            vBuf = vBuf,
            vRowStride = rowStride,
            vPixelStride = 2
        )

        for (r in 0 until 2) {
            for (c in 0 until 3) {
                val idx = r * 3 + c
                assertEquals("U($r,$c)", planes.u[idx], uBuf.get(r * rowStride + c * 2))
                assertEquals("V($r,$c)", planes.v[idx], vBuf.get(r * rowStride + c * 2))
            }
        }
    }

    @Test
    fun writeChromaPlanes_nv21TruncatedPrimaryTail() {
        // MediaTek Helio G95 NV21 layout: vBuf starts at offset 0, uBuf starts at offset 1
        val planes = samplePlanes(6, 4)
        val rowStride = 6
        val backing = ByteBuffer.allocateDirect(12)
        backing.limit(11)
        val vBuf = backing.slice()
        backing.clear()
        backing.position(1)
        val uBuf = backing.slice()

        YuvConverter.writeChromaPlanes(
            planes = planes,
            uvW = 3,
            uvH = 2,
            uBuf = uBuf,
            uRowStride = rowStride,
            uPixelStride = 2,
            vBuf = vBuf,
            vRowStride = rowStride,
            vPixelStride = 2
        )

        for (r in 0 until 2) {
            for (c in 0 until 3) {
                val idx = r * 3 + c
                assertEquals("U($r,$c)", planes.u[idx], uBuf.get(r * rowStride + c * 2))
                assertEquals("V($r,$c)", planes.v[idx], vBuf.get(r * rowStride + c * 2))
            }
        }
    }

    @Test
    fun writeChromaPlanes_i420PlanarAndNonAliasedStride2() {
        val planes = samplePlanes(6, 4)

        // Planar I420 (pixelStride=1, padded rowStride=8)
        val uI420 = ByteBuffer.allocateDirect(16)
        val vI420 = ByteBuffer.allocateDirect(16)
        YuvConverter.writeChromaPlanes(planes, 3, 2, uI420, 8, 1, vI420, 8, 1)
        for (r in 0 until 2) {
            for (c in 0 until 3) {
                val idx = r * 3 + c
                assertEquals(planes.u[idx], uI420.get(r * 8 + c))
                assertEquals(planes.v[idx], vI420.get(r * 8 + c))
            }
        }

        // Separate non-aliased buffers with pixelStride=2
        val uSep = ByteBuffer.allocateDirect(20)
        val vSep = ByteBuffer.allocateDirect(20)
        YuvConverter.writeChromaPlanes(planes, 3, 2, uSep, 10, 2, vSep, 10, 2)
        for (r in 0 until 2) {
            for (c in 0 until 3) {
                val idx = r * 3 + c
                assertEquals(planes.u[idx], uSep.get(r * 10 + c * 2))
                assertEquals(planes.v[idx], vSep.get(r * 10 + c * 2))
            }
        }
    }
}
