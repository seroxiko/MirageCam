package com.miragecam.module.hook

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream

/** Decodes one audio track to a private, streaming PCM file rather than retaining it in RAM. */
internal object MediaPcmDecoder {
    data class Metadata(val rate: Int, val channels: Int, val encoding: Int, val firstPtsUs: Long)

    private fun extractFormatParams(format: MediaFormat, fallback: MediaFormat): Triple<Int, Int, Int> {
        val rate = when {
            format.containsKey(MediaFormat.KEY_SAMPLE_RATE) -> format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            fallback.containsKey(MediaFormat.KEY_SAMPLE_RATE) -> fallback.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            else -> 0
        }
        val channels = when {
            format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) -> format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            fallback.containsKey(MediaFormat.KEY_CHANNEL_COUNT) -> fallback.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            else -> 0
        }
        val encoding = when {
            format.containsKey(MediaFormat.KEY_PCM_ENCODING) -> format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            fallback.containsKey(MediaFormat.KEY_PCM_ENCODING) -> fallback.getInteger(MediaFormat.KEY_PCM_ENCODING)
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        return Triple(rate, channels, encoding)
    }

    fun decode(fd: FileDescriptor, output: File, keepRunning: () -> Boolean, onReady: (Metadata) -> Unit = {}): Metadata? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(fd)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(index)
            val inputFormat = extractor.getTrackFormat(index)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            var inputEnded = false
            var outputEnded = false
            var rate = 0
            var channels = 0
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var firstPts = -1L
            var ready = false
            FileOutputStream(output).use { stream ->
                val info = MediaCodec.BufferInfo()
                val copy = ByteArray(64 * 1024)
                while (!outputEnded && keepRunning()) {
                    if (!inputEnded) {
                        val inputIndex = decoder.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val buffer = decoder.getInputBuffer(inputIndex) ?: error("Audio input buffer missing")
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime.coerceAtLeast(0), 0)
                                extractor.advance()
                            }
                        }
                    }
                    when (val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val (newRate, newChannels, newEncoding) = extractFormatParams(decoder.outputFormat, inputFormat)
                            require(newRate > 0 && newChannels in 1..16 && newEncoding in intArrayOf(2, 3, 4)) {
                                "Unsupported decoded audio"
                            }
                            require(rate == 0 || (rate == newRate && channels == newChannels && encoding == newEncoding)) {
                                "Audio format changed"
                            }
                            rate = newRate
                            channels = newChannels
                            encoding = newEncoding
                        }
                        else -> if (outputIndex >= 0) {
                            try {
                                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    // Some decoders emit PCM buffers without a prior INFO_OUTPUT_FORMAT_CHANGED.
                                    if (rate <= 0 || channels <= 0) {
                                        val (initRate, initChannels, initEncoding) = extractFormatParams(decoder.outputFormat, inputFormat)
                                        require(initRate > 0 && initChannels in 1..16 && initEncoding in intArrayOf(2, 3, 4)) {
                                            "Missing output audio format"
                                        }
                                        rate = initRate
                                        channels = initChannels
                                        encoding = initEncoding
                                    }
                                    if (firstPts < 0) firstPts = info.presentationTimeUs.coerceAtLeast(0)
                                    val buffer = decoder.getOutputBuffer(outputIndex) ?: error("Audio output buffer missing")
                                    buffer.position(info.offset)
                                    buffer.limit(info.offset + info.size)
                                    while (buffer.hasRemaining()) {
                                        val n = minOf(buffer.remaining(), copy.size)
                                        buffer.get(copy, 0, n)
                                        stream.write(copy, 0, n)
                                    }
                                    if (!ready) {
                                        ready = true
                                        onReady(Metadata(rate, channels, encoding, firstPts))
                                    }
                                }
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEnded = true
                            } finally {
                                decoder.releaseOutputBuffer(outputIndex, false)
                            }
                        }
                    }
                }
            }
            if (!keepRunning() || !outputEnded || rate <= 0 || channels <= 0 || firstPts < 0) return null
            return Metadata(rate, channels, encoding, firstPts)
        } finally {
            try { codec?.stop() } catch (_: Throwable) { }
            try { codec?.release() } catch (_: Throwable) { }
            extractor.release()
        }
    }
}
