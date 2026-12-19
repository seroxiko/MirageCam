package com.miragecam.module.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class AudioAndVideoFixesTest {

    @Test
    fun cursorTrackerEliminatesJitterAndBurstDuplicates() {
        val tracker = AudioRecordHook.CursorTracker()
        val stream = Any()
        val rate = 48_000
        val frames = 960 // exactly 20_000 us

        // First read at t = 100ms -> [80ms .. 100ms]
        val t1 = tracker.nextStartUs(stream, revision = 1L, videoStartedAtMs = 500L, clockElapsedUs = 100_000L, frames = frames, rate = rate)
        assertEquals(80_000L, t1)

        // Second read arrives 7ms late due to OS scheduler jitter (t = 127ms): must stay contiguous at 100ms
        val t2 = tracker.nextStartUs(stream, revision = 1L, videoStartedAtMs = 500L, clockElapsedUs = 127_000L, frames = frames, rate = rate)
        assertEquals(100_000L, t2)

        // Third read arrives 0.5ms after second (burst/non-blocking): must advance to 120ms, never duplicate
        val t3 = tracker.nextStartUs(stream, revision = 1L, videoStartedAtMs = 500L, clockElapsedUs = 127_500L, frames = frames, rate = rate)
        assertEquals(120_000L, t3)

        // Large pause (>120ms drift): must resync to wall clock (500ms - 20ms = 480ms)
        val t4 = tracker.nextStartUs(stream, revision = 1L, videoStartedAtMs = 500L, clockElapsedUs = 500_000L, frames = frames, rate = rate)
        assertEquals(480_000L, t4)

        // Video restart (new startedAtMs) resets cursor
        val t5 = tracker.nextStartUs(stream, revision = 1L, videoStartedAtMs = 999L, clockElapsedUs = 40_000L, frames = frames, rate = rate)
        assertEquals(20_000L, t5)
    }

    @Test
    fun pcmOutputSupports24Bit32BitAndSilence() {
        val samples = floatArrayOf(-1f, 0f, 1f)

        val buf24 = ByteArray(9)
        PcmOutput.write(buf24, 0, 0, samples, PcmOutput.ENCODING_PCM_24BIT_PACKED, 3)
        // -8388607 = 0x800001 LE -> 0x01, 0x00, 0x80
        assertEquals(0x01.toByte(), buf24[0])
        assertEquals(0x00.toByte(), buf24[1])
        assertEquals(0x80.toByte(), buf24[2])
        // 0 -> 0, 0, 0
        assertEquals(0.toByte(), buf24[3])
        assertEquals(0.toByte(), buf24[4])
        assertEquals(0.toByte(), buf24[5])
        // +8388607 = 0x7FFFFF LE -> 0xFF, 0xFF, 0x7F
        assertEquals(0xFF.toByte(), buf24[6])
        assertEquals(0xFF.toByte(), buf24[7])
        assertEquals(0x7F.toByte(), buf24[8])

        val buf32 = ByteArray(12)
        PcmOutput.write(buf32, 0, 0, samples, PcmOutput.ENCODING_PCM_32BIT, 4)
        val ints = ByteBuffer.wrap(buf32).order(ByteOrder.nativeOrder())
        assertEquals(-2147483647, ints.getInt(0))
        assertEquals(0, ints.getInt(4))
        assertEquals(2147483647, ints.getInt(8))

        // Silence fills unsigned midpoint 128 for 8-bit PCM and 0 for 16-bit PCM
        val u8 = ByteArray(4) { 42 }
        PcmOutput.writeSilence(u8, 1, 2, PcmOutput.ENCODING_PCM_8BIT)
        assertArrayEquals(byteArrayOf(42, 128.toByte(), 128.toByte(), 42), u8)

        val s16 = ShortArray(4) { 777 }
        PcmOutput.writeSilence(s16, 1, 2, PcmOutput.ENCODING_PCM_16BIT)
        assertArrayEquals(shortArrayOf(777, 0, 0, 777), s16)

        // Negative offset safely ignored
        PcmOutput.writeSilence(s16, -1, 2, PcmOutput.ENCODING_PCM_16BIT)
        assertArrayEquals(shortArrayOf(777, 0, 0, 777), s16)
    }

    @Test
    fun pcmFileReaderValidatesBeforeOpeningFile() {
        val missing = File("non_existent_pcm_validation_test.raw")
        assertThrows(IllegalArgumentException::class.java) {
            PcmFileReader(missing, 0, 2, PcmOutput.ENCODING_PCM_16BIT, 0)
        }
    }

    @Test
    fun pcmFileReaderExact48kHzNoTruncationDrift() {
        val file = Files.createTempFile("pcm48k", ".raw").toFile()
        try {
            val frames = 100
            val bb = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) bb.putShort((i * 200).toShort())
            file.writeBytes(bb.array())
            PcmFileReader(file, 48_000, 1, PcmOutput.ENCODING_PCM_16BIT, 0L).use { r ->
                val out = r.samples(0L, 1_000_000L, 48_000, 1, frames)
                for (i in 0 until frames) {
                    assertEquals("frame $i", (i * 200) / 32768f, out[i], 0.0002f)
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun hardwareVideoDecoderCaps4KAndPreservesAspectAndEvenDims() {
        assertEquals(1280 to 720, HardwareVideoDecoder.computeOutputDimensions(3840, 2160, 0, 1280))
        assertEquals(720 to 1280, HardwareVideoDecoder.computeOutputDimensions(3840, 2160, 90, 1280))
        assertEquals(1280 to 720, HardwareVideoDecoder.computeOutputDimensions(1920, 1080, 180, 1280))
        assertEquals(720 to 1280, HardwareVideoDecoder.computeOutputDimensions(1280, 720, 270, 1280))
        val (oddW, oddH) = HardwareVideoDecoder.computeOutputDimensions(721, 1281, 0, 1280)
        assertEquals(0, oddW % 2)
        assertEquals(0, oddH % 2)
        assertEquals(true, oddW <= 1280 && oddH <= 1280)
    }
}
