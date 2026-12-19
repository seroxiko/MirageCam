package com.miragecam.module.hook

import android.app.AndroidAppHelper
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import com.miragecam.module.shared.VideoPolicy
import com.miragecam.module.shared.VideoSharing
import java.util.concurrent.atomic.AtomicBoolean

/** Video decoding runs on its own thread; slow decoders never block the camera callback. */
internal object VideoFrameSource {
    data class Clock(val elapsedUs: Long, val durationUs: Long, val startedAtMs: Long)

    private var playback: Playback? = null

    @Synchronized
    fun frame(revision: Long, token: String, fallbackFps: Int): Bitmap? {
        if (revision <= 0L || token.isEmpty()) {
            val prev = playback
            playback = null
            prev?.stop()
            if (prev != null) VideoAudioSource.stop(prev.revision)
            return null
        }
        var current = playback
        if (current == null || current.revision != revision || current.token != token ||
            (!current.running && SystemClock.elapsedRealtime() >= current.retryAt)
        ) {
            val prev = current
            current = Playback(revision, token, fallbackFps)
            playback = current
            prev?.stop()
            if (prev != null && (prev.revision != revision || prev.token != token)) {
                VideoAudioSource.stop(prev.revision)
            }
            current.start()
        }
        current.fallbackFps = fallbackFps
        current.requestFrame()
        return current.latest
    }

    @Synchronized
    fun intervalMs(revision: Long, fallbackFps: Int): Long {
        val p = playback
        return if (revision > 0 && p != null && p.revision == revision) p.intervalMs()
        else (1000L / fallbackFps.coerceAtLeast(1)).coerceAtLeast(1)
    }

    @Synchronized
    fun clock(revision: Long): Clock? {
        val p = playback ?: return null
        if (p.revision != revision || !p.running || p.startedAtMs <= 0L || p.durationMs <= 0L) return null
        return Clock(
            elapsedUs = (SystemClock.elapsedRealtime() - p.startedAtMs) * 1000L,
            durationUs = p.durationMs * 1000L,
            startedAtMs = p.startedAtMs
        )
    }

    @Synchronized
    private fun onPlaybackExited(exited: Playback) {
        if (playback === exited) {
            VideoAudioSource.stop(exited.revision)
        }
    }

    private class Playback(val revision: Long, val token: String, @Volatile var fallbackFps: Int) {
        @Volatile var latest: Bitmap? = null
        @Volatile var running = true
        @Volatile var lastRequest = SystemClock.elapsedRealtime()
        @Volatile var retryAt = 0L
        @Volatile private var videoFps = 0f
        @Volatile var startedAtMs = 0L
        @Volatile var durationMs = 0L
        private val frameRequested = AtomicBoolean(true)
        private val thread = Thread({ run() }, "MirageCam-Video").apply { isDaemon = true }

        fun requestFrame() {
            lastRequest = SystemClock.elapsedRealtime()
            frameRequested.set(true)
        }

        fun start() = thread.start()

        fun stop() {
            running = false
            thread.interrupt()
        }

        fun intervalMs(): Long = VideoPolicy.intervalMs(videoFps, fallbackFps)

        private fun run() {
            val uri = VideoSharing.videoUri(revision, token)
            val retriever = MediaMetadataRetriever()
            try {
                val context = AndroidAppHelper.currentApplication() ?: error("Application context is not ready")
                val descriptor = VideoPermission.openReadableVideo(context, uri, revision, token)
                    ?: error("Video access is not available")
                descriptor.use { fd ->
                    retriever.setDataSource(fd.fileDescriptor)
                    val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    require(duration > 0) { "Video has no valid duration" }
                    durationMs = duration
                    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(fd.fileDescriptor)
                        for (i in 0 until extractor.trackCount) {
                            val format = extractor.getTrackFormat(i)
                            if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true &&
                                format.containsKey(MediaFormat.KEY_FRAME_RATE)
                            ) {
                                videoFps = try {
                                    format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                                } catch (_: ClassCastException) {
                                    format.getFloat(MediaFormat.KEY_FRAME_RATE)
                                }
                                break
                            }
                        }
                    } catch (_: Exception) {
                        /* use the app setting */
                    } finally {
                        extractor.release()
                    }
                    try {
                        HardwareVideoDecoder.play(
                            fd.fileDescriptor,
                            duration,
                            rotation,
                            keepRunning = { running && SystemClock.elapsedRealtime() - lastRequest <= 3000L },
                            onStarted = { start ->
                                startedAtMs = start
                                VCamLog.i("Sequential video decoder started")
                            },
                            onFrame = { frame, _ ->
                                if (running) latest = frame else frame.recycle()
                            },
                            needsFrame = { frameRequested.getAndSet(false) }
                        )
                    } catch (e: Throwable) {
                        if (running && SystemClock.elapsedRealtime() - lastRequest <= 3000L) {
                            VCamLog.e("Sequential video decoder unavailable; using compatibility decoder: ${e.javaClass.simpleName}")
                            val started = startedAtMs.takeIf { it > 0L }
                                ?: SystemClock.elapsedRealtime().also { startedAtMs = it }
                            while (running) {
                                val begin = SystemClock.elapsedRealtime()
                                if (begin - lastRequest > 3000L) break
                                val positionUs = ((begin - started) % duration) * 1000L
                                if (frameRequested.getAndSet(false)) {
                                    val decoded = retriever.getFrameAtTime(positionUs, MediaMetadataRetriever.OPTION_CLOSEST)
                                    if (running && decoded != null) latest = decoded else decoded?.recycle()
                                }
                                val remaining = intervalMs() - (SystemClock.elapsedRealtime() - begin)
                                if (remaining > 0 && running) {
                                    try {
                                        Thread.sleep(remaining)
                                    } catch (_: InterruptedException) {
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (running) {
                    retryAt = SystemClock.elapsedRealtime() + 5000L
                    VCamLog.e("Unable to play video: ${e.javaClass.simpleName}: ${e.message}")
                }
            } finally {
                running = false
                try {
                    retriever.release()
                } catch (_: Throwable) {
                }
                onPlaybackExited(this)
            }
        }
    }
}
