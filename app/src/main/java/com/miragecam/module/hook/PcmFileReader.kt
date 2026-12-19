package com.miragecam.module.hook

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.floor

/** Paged PCM reader, resampled against a presentation timestamp; does not load long tracks in memory. */
internal class PcmFileReader(
    file: File,
    private val sampleRate: Int,
    private val channels: Int,
    private val encoding: Int,
    private val firstTimestampUs: Long
) : Closeable {
    private val bytesPerSample: Int
    private val frameBytes: Int
    private val page: ByteArray
    private val input: RandomAccessFile
    private var frameCount = 0L
    private var pageStart = -1L
    private var pageLength = 0

    init {
        require(sampleRate > 0 && channels in 1..16) { "Invalid PCM parameters" }
        bytesPerSample = when (encoding) {
            2 -> 2
            3 -> 1
            4 -> 4
            else -> error("Unsupported PCM format")
        }
        frameBytes = bytesPerSample * channels
        page = ByteArray(65536 - (65536 % frameBytes))
        require(page.isNotEmpty()) { "Invalid PCM page size" }
        input = RandomAccessFile(file, "r")
    }

    /** Returns interleaved destination samples, with silence for missing parts of the soundtrack. */
    @Synchronized
    fun samples(startUs: Long, videoDurationUs: Long, outputRate: Int, outputChannels: Int, frames: Int): FloatArray {
        require(videoDurationUs > 0 && outputRate > 0 && outputChannels in 1..16 && frames >= 0)
        frameCount = input.length() / frameBytes
        // The producer may be extending the last page while audio is playing.
        if (pageStart >= 0 && pageLength < page.size) pageStart = -1L
        val out = FloatArray(Math.multiplyExact(frames, outputChannels))
        val durD = videoDurationUs.toDouble()
        val usPerOutFrame = 1_000_000.0 / outputRate.toDouble()
        val sampleRatePerUs = sampleRate.toDouble() / 1_000_000.0
        val aChannels = FloatArray(outputChannels)
        for (frame in 0 until frames) {
            val absoluteUs = startUs.toDouble() + frame.toDouble() * usPerOutFrame
            if (absoluteUs < 0.0) continue
            var videoUs = absoluteUs % durD
            if (videoUs < 0.0) videoUs += durD
            val sourcePosition = (videoUs - firstTimestampUs.toDouble()) * sampleRatePerUs
            if (sourcePosition < 0.0) continue
            val base = floor(sourcePosition).toLong()
            val blend = (sourcePosition - base.toDouble()).toFloat()
            // Read all channels of `base` before `base + 1` to avoid page thrashing at page boundaries.
            for (ch in 0 until outputChannels) {
                aChannels[ch] = remap(base, ch, outputChannels)
            }
            val dstBase = frame * outputChannels
            if (blend == 0f) {
                for (ch in 0 until outputChannels) {
                    out[dstBase + ch] = aChannels[ch].coerceIn(-1f, 1f)
                }
            } else {
                for (ch in 0 until outputChannels) {
                    val a = aChannels[ch]
                    val b = remap(base + 1, ch, outputChannels)
                    out[dstBase + ch] = (a + (b - a) * blend).coerceIn(-1f, 1f)
                }
            }
        }
        return out
    }

    private fun remap(frame: Long, ch: Int, outputChannels: Int): Float {
        if (outputChannels == 1 && channels > 1) {
            var sum = 0f
            for (i in 0 until channels) sum += sample(frame, i)
            return sum / channels
        }
        return sample(frame, if (channels == 1) 0 else ch.coerceAtMost(channels - 1))
    }

    private fun sample(frame: Long, channel: Int): Float {
        if (frame < 0 || frame >= frameCount) return 0f
        val pos = frame * frameBytes + channel * bytesPerSample
        val pageIndex = pos / page.size * page.size
        if (pageIndex != pageStart) {
            input.seek(pageIndex)
            pageLength = input.read(page).coerceAtLeast(0)
            pageStart = pageIndex
        }
        val p = (pos - pageStart).toInt()
        if (p < 0 || p + bytesPerSample > pageLength) return 0f
        return when (encoding) {
            2 -> ((page[p].toInt() and 255) or (page[p + 1].toInt() shl 8)).toShort() / 32768f
            3 -> ((page[p].toInt() and 255) - 128) / 128f
            else -> {
                val bits = (page[p].toInt() and 255) or ((page[p + 1].toInt() and 255) shl 8) or
                    ((page[p + 2].toInt() and 255) shl 16) or (page[p + 3].toInt() shl 24)
                Float.fromBits(bits).let { if (it.isFinite()) it.coerceIn(-1f, 1f) else 0f }
            }
        }
    }

    override fun close() = input.close()
}
