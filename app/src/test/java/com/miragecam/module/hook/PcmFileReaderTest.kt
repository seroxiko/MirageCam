package com.miragecam.module.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class PcmFileReaderTest {
    @Test fun stereoToMonoAndLoop() {
        val file = Files.createTempFile("pcm", ".raw").toFile()
        try {
            file.writeBytes(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(16384).putShort((-16384).toShort()).putShort(8192).putShort(8192)
                .putShort(0).putShort(0).putShort(16384).putShort(16384).array())
            PcmFileReader(file, 4, 2, 2, 0).use { r ->
                assertArrayEquals(floatArrayOf(0f, .25f, 0f, .5f, 0f), r.samples(0, 1000000, 4, 1, 5), .0001f)
                assertArrayEquals(floatArrayOf(0f, 0f, .25f), r.samples(-250000, 1000000, 4, 1, 3), .0001f)
            }
        } finally { file.delete() }
    }
    @Test fun pcm8AndInterpolation() {
        val file = Files.createTempFile("pcm8", ".raw").toFile()
        try {
            file.writeBytes(byteArrayOf(128.toByte(), 192.toByte(), 128.toByte(), 64.toByte()))
            PcmFileReader(file, 4, 1, 3, 0).use { r ->
                assertArrayEquals(floatArrayOf(0f, 0f, .25f, .25f, .5f, .5f), r.samples(0, 1000000, 8, 2, 3), .001f)
            }
        } finally { file.delete() }
    }
    @Test fun outputHonorsArrayOffsetAndDirectBufferState() {
        val samples = floatArrayOf(-1f, 0f, 1f)
        val arr = ShortArray(6) { 123 }
        PcmOutput.write(arr, 1, 1, samples, 2, 2)
        assertArrayEquals(shortArrayOf(123, 123, -32767, 0, 32767, 123), arr)
        val bytes = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        bytes.position(7); bytes.limit(9)
        PcmOutput.write(bytes, 0, 1, samples, 2, 2)
        assertEquals(7, bytes.position()); assertEquals(9, bytes.limit())
        val view = bytes.duplicate().apply { clear(); order(ByteOrder.nativeOrder()) }
        assertEquals((-32767).toShort(), view.getShort(2)); assertEquals(0.toShort(), view.getShort(4)); assertEquals(32767.toShort(), view.getShort(6))
    }
}
