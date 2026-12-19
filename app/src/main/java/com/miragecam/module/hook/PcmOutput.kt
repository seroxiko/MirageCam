package com.miragecam.module.hook

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Writes only the samples returned by AudioRecord, preserving the caller's buffer state. */
internal object PcmOutput {
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_8BIT = 3
    const val ENCODING_PCM_FLOAT = 4
    const val ENCODING_PCM_24BIT_PACKED = 21
    const val ENCODING_PCM_32BIT = 22

    fun bytesPerSample(format: Int): Int = when (format) {
        ENCODING_PCM_8BIT -> 1
        ENCODING_PCM_16BIT -> 2
        ENCODING_PCM_24BIT_PACKED -> 3
        ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT -> 4
        else -> -1
    }

    fun write(target: Any, offset: Int, sampleOffset: Int, samples: FloatArray, format: Int, bytesPerSample: Int) {
        when (target) {
            is ShortArray -> for (i in samples.indices) target[offset + sampleOffset + i] = pcm16(samples[i])
            is FloatArray -> for (i in samples.indices) target[offset + sampleOffset + i] = samples[i]
            is ByteArray -> writeBytes(
                ByteBuffer.wrap(target).order(ByteOrder.nativeOrder()),
                offset + sampleOffset * bytesPerSample,
                samples,
                format
            )
            is ByteBuffer -> writeBytes(
                target.duplicate().apply { clear(); order(ByteOrder.nativeOrder()) },
                sampleOffset * bytesPerSample,
                samples,
                format
            )
        }
    }

    fun writeSilence(target: Any, offset: Int, count: Int, format: Int) {
        if (count <= 0 || offset < 0) return
        when (target) {
            is ShortArray -> {
                val end = minOf(target.size, offset + count)
                for (i in offset until end) target[i] = 0
            }
            is FloatArray -> {
                val end = minOf(target.size, offset + count)
                for (i in offset until end) target[i] = 0f
            }
            is ByteArray -> {
                val fill = if (format == ENCODING_PCM_8BIT) 128.toByte() else 0.toByte()
                val end = minOf(target.size, offset + count)
                for (i in offset until end) target[i] = fill
            }
            is ByteBuffer -> {
                if (target.isReadOnly) return
                val fill = if (format == ENCODING_PCM_8BIT) 128.toByte() else 0.toByte()
                val dup = target.duplicate().apply { clear() }
                val end = minOf(dup.capacity(), count)
                for (i in 0 until end) dup.put(i, fill)
            }
        }
    }

    private fun writeBytes(buffer: ByteBuffer, offset: Int, samples: FloatArray, format: Int) {
        var pos = offset
        for (sample in samples) when (format) {
            ENCODING_PCM_8BIT -> {
                buffer.put(pos, ((sample.coerceIn(-1f, 1f) * 128f + 128f).toInt().coerceIn(0, 255)).toByte())
                pos += 1
            }
            ENCODING_PCM_16BIT -> {
                buffer.putShort(pos, pcm16(sample))
                pos += 2
            }
            ENCODING_PCM_24BIT_PACKED -> {
                val v = (sample.coerceIn(-1f, 1f) * 8388607f).toInt().coerceIn(-8388608, 8388607)
                buffer.put(pos, (v and 0xFF).toByte())
                buffer.put(pos + 1, ((v shr 8) and 0xFF).toByte())
                buffer.put(pos + 2, ((v shr 16) and 0xFF).toByte())
                pos += 3
            }
            ENCODING_PCM_32BIT -> {
                val v = (sample.coerceIn(-1f, 1f).toDouble() * 2147483647.0).toLong()
                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                buffer.putInt(pos, v)
                pos += 4
            }
            ENCODING_PCM_FLOAT -> {
                buffer.putFloat(pos, sample)
                pos += 4
            }
        }
    }

    private fun pcm16(sample: Float): Short =
        (sample.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
}
