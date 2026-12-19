package com.miragecam.module.hook

import android.app.AndroidAppHelper
import android.os.SystemClock
import com.miragecam.module.shared.VideoSharing
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Decodes the selected audio track asynchronously into a private, paged PCM cache. */
internal object VideoAudioSource {
    private var track: Track? = null
    private val cleanedOrphans = AtomicBoolean(false)

    @Synchronized
    fun samples(
        revision: Long,
        token: String,
        startUs: Long,
        durationUs: Long,
        frames: Int,
        rate: Int,
        channels: Int
    ): FloatArray {
        var current = track
        if (current == null || current.revision != revision || current.token != token ||
            (current.failed && SystemClock.elapsedRealtime() >= current.retryAt)
        ) {
            current?.stop()
            current = Track(revision, token)
            track = current
            current.start()
        }
        return current.samples(startUs, durationUs, rate, channels, frames)
    }

    @Synchronized
    fun stop(revision: Long) {
        if (track?.revision == revision) {
            track?.stop()
            track = null
        }
    }

    private fun cleanupOrphanPcmFiles(cacheDir: File, keep: File?) {
        if (!cleanedOrphans.compareAndSet(false, true)) return
        try {
            cacheDir.listFiles { _, name ->
                name.startsWith("miragecam-audio-") && name.endsWith(".pcm")
            }?.forEach { stale ->
                if (keep == null || stale.absolutePath != keep.absolutePath) {
                    try {
                        stale.delete()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private class Track(val revision: Long, val token: String) {
        @Volatile private var running = true
        @Volatile var failed = false
            private set
        @Volatile var retryAt = 0L
            private set
        private val lock = Any()
        private var reader: PcmFileReader? = null
        private var tempFile: File? = null
        private val thread = Thread({ run() }, "MirageCam-Audio").apply { isDaemon = true }

        fun start() = thread.start()

        fun stop() {
            running = false
            thread.interrupt()
            synchronized(lock) {
                try { reader?.close() } catch (_: Throwable) { }
                reader = null
                tempFile?.delete()
                tempFile = null
            }
        }

        fun samples(startUs: Long, durationUs: Long, rate: Int, channels: Int, frames: Int): FloatArray {
            synchronized(lock) {
                return try {
                    reader?.samples(startUs, durationUs, rate, channels, frames)
                } catch (_: Throwable) {
                    null
                } ?: FloatArray(frames * channels)
            }
        }

        private fun run() {
            val uri = VideoSharing.videoUri(revision, token)
            var file: File? = null
            var hasDecodedAudio = false
            try {
                val context = AndroidAppHelper.currentApplication() ?: error("Application context is not ready")
                cleanupOrphanPcmFiles(context.cacheDir, keep = null)
                file = File.createTempFile("miragecam-audio-", ".pcm", context.cacheDir)
                val pcm = file
                synchronized(lock) {
                    if (!running) return
                    tempFile = pcm
                }
                val descriptor = VideoPermission.openReadableVideo(context, uri, revision, token)
                    ?: error("Audio source unavailable")
                descriptor.use { fd ->
                    val result = MediaPcmDecoder.decode(fd.fileDescriptor, pcm, { running }) { metadata ->
                        synchronized(lock) {
                            if (running) {
                                reader = PcmFileReader(
                                    pcm,
                                    metadata.rate,
                                    metadata.channels,
                                    metadata.encoding,
                                    metadata.firstPtsUs
                                )
                                hasDecodedAudio = true
                            }
                        }
                    }
                    if (result == null && !hasDecodedAudio) {
                        // Video has no audio track: clean up the unused 0-byte temp file.
                        synchronized(lock) {
                            tempFile?.delete()
                            tempFile = null
                        }
                    }
                }
            } catch (e: Throwable) {
                if (running) {
                    failed = true
                    retryAt = SystemClock.elapsedRealtime() + 5000L
                    VCamLog.e("Unable to decode video audio: ${e.javaClass.simpleName}: ${e.message}")
                    synchronized(lock) {
                        try { reader?.close() } catch (_: Throwable) { }
                        reader = null
                        tempFile?.delete()
                        tempFile = null
                    }
                }
            } finally {
                if (!running || failed) {
                    try { file?.delete() } catch (_: Throwable) { }
                }
            }
        }
    }
}
