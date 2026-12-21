package com.miragecam.module.hook

import android.media.AudioFormat
import android.media.AudioRecord
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.nio.ByteBuffer
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Supplies embedded video audio to Java AudioRecord clients using their existing reads.
 *
 * Fixes:
 * - Re-entrancy depth guard prevents double execution when 3-arg read() delegates to 4-arg read().
 * - Per-AudioRecord sample cursor prevents clicks/skips/duplicates caused by OS scheduling jitter
 *   or burst/non-blocking reads, resyncing smoothly only on large drift (>120ms) or video restart.
 * - Supports 8/16/24/32-bit and float PCM; mutes any unknown encoding rather than leaking mic audio.
 */
internal object AudioRecordHook {
    private const val DRIFT_RESYNC_US = 120_000L

    private class StreamCursor(
        var revision: Long,
        var videoStartedAtMs: Long,
        var baseUs: Long,
        var samplesDelivered: Long
    )

    internal class CursorTracker {
        private val lock = Any()
        private val cursors = WeakHashMap<Any, StreamCursor>()

        fun nextStartUs(
            streamKey: Any,
            revision: Long,
            videoStartedAtMs: Long,
            clockElapsedUs: Long,
            frames: Int,
            rate: Int
        ): Long {
            val chunkUs = frames.toLong() * 1_000_000L / rate.toLong()
            val wallStartUs = clockElapsedUs - chunkUs
            synchronized(lock) {
                val existing = cursors[streamKey]
                if (existing == null ||
                    existing.revision != revision ||
                    existing.videoStartedAtMs != videoStartedAtMs
                ) {
                    val c = StreamCursor(revision, videoStartedAtMs, wallStartUs, frames.toLong())
                    cursors[streamKey] = c
                    return wallStartUs
                }
                val cursorUs = existing.baseUs + existing.samplesDelivered * 1_000_000L / rate.toLong()
                return if (abs(cursorUs - wallStartUs) > DRIFT_RESYNC_US) {
                    existing.baseUs = wallStartUs
                    existing.samplesDelivered = frames.toLong()
                    wallStartUs
                } else {
                    existing.samplesDelivered += frames.toLong()
                    cursorUs
                }
            }
        }
    }

    private val cursorTracker = CursorTracker()
    private val readDepth = ThreadLocal<Int>()

    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        try {
            XposedBridge.hookAllMethods(AudioRecord::class.java, "read", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val prev = readDepth.get() ?: 0
                    readDepth.set(prev + 1)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val remaining = (readDepth.get() ?: 1) - 1
                    if (remaining <= 0) {
                        readDepth.remove()
                    } else {
                        readDepth.set(remaining)
                        // Skip inner delegated read(..., READ_BLOCKING); replace once on outermost read().
                        return
                    }
                    try {
                        replaceRecordedSamples(param)
                    } catch (e: Throwable) {
                        VCamLog.e("Unable to provide video audio: ${e.javaClass.simpleName}")
                    }
                }
            })
            VCamLog.i("AudioRecord hook installed")
        } catch (e: Throwable) {
            VCamLog.e("AudioRecord hook unavailable", e)
        }
    }

    private fun replaceRecordedSamples(param: XC_MethodHook.MethodHookParam) {
        if (param.hasThrowable()) return
        val count = (param.result as? Int) ?: return
        if (count <= 0) return
        val record = param.thisObject as? AudioRecord ?: return
        val config = HookConfigReader.getConfig()
        if (!config.enabled || config.videoRevision <= 0 || !config.hasPhoto || config.videoToken.isEmpty()) return

        val target = param.args.firstOrNull() ?: return
        val arrayOffset = if (target is ByteBuffer) 0 else (param.args.getOrNull(1) as? Int ?: return)
        val rate = record.sampleRate
        val channels = record.channelCount
        val format = record.audioFormat
        val bytesPerSample = PcmOutput.bytesPerSample(format)
        if (rate <= 0 || channels !in 1..16 || bytesPerSample <= 0) {
            // Mute unsupported PCM encodings instead of leaking real microphone audio.
            PcmOutput.writeSilence(target, arrayOffset, count, format)
            return
        }

        val elementCount = when (target) {
            is ByteArray -> {
                if (arrayOffset < 0 || arrayOffset.toLong() + count > target.size || count % bytesPerSample != 0) {
                    PcmOutput.writeSilence(target, arrayOffset, count, format)
                    return
                }
                count / bytesPerSample
            }
            is ByteBuffer -> {
                if (!target.isDirect || target.isReadOnly || count > target.capacity()) {
                    return
                }
                if (count % bytesPerSample != 0) {
                    PcmOutput.writeSilence(target, 0, count, format)
                    return
                }
                count / bytesPerSample
            }
            is ShortArray -> {
                if (format != AudioFormat.ENCODING_PCM_16BIT || arrayOffset < 0 || arrayOffset.toLong() + count > target.size) {
                    PcmOutput.writeSilence(target, arrayOffset, count, format)
                    return
                }
                count
            }
            is FloatArray -> {
                if (format != AudioFormat.ENCODING_PCM_FLOAT || arrayOffset < 0 || arrayOffset.toLong() + count > target.size) {
                    PcmOutput.writeSilence(target, arrayOffset, count, format)
                    return
                }
                count
            }
            else -> return
        }
        if (elementCount % channels != 0) {
            PcmOutput.writeSilence(target, arrayOffset, count, format)
            return
        }

        val frames = elementCount / channels
        val clock = VideoFrameSource.clock(config.videoRevision)
        if (clock == null) {
            PcmOutput.writeSilence(target, arrayOffset, count, format)
            return
        }

        val startUs = cursorTracker.nextStartUs(
            streamKey = record,
            revision = config.videoRevision,
            videoStartedAtMs = clock.startedAtMs,
            clockElapsedUs = clock.elapsedUs,
            frames = frames,
            rate = rate
        )
        var written = 0
        while (written < frames) {
            val chunk = minOf(frames - written, rate.coerceAtLeast(1))
            val samples = VideoAudioSource.samples(
                config.videoRevision,
                config.videoToken,
                startUs + written.toLong() * 1_000_000L / rate.toLong(),
                clock.durationUs,
                chunk,
                rate,
                channels
            )
            PcmOutput.write(target, arrayOffset, written * channels, samples, format, bytesPerSample)
            written += chunk
        }
    }
}
