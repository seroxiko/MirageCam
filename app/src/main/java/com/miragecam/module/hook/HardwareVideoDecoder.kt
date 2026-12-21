package com.miragecam.module.hook

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.DisplayOrientationResolver
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Sequential hardware decode into an external texture, downscaled on the GPU to a safe
 * memory/bandwidth budget before RGBA readback.
 */
internal object HardwareVideoDecoder {

    private const val MAX_CONSECUTIVE_EMPTY_LOOPS = 3

    internal fun computeOutputDimensions(rawWidth: Int, rawHeight: Int, normRotation: Int, maxEdge: Int): Pair<Int, Int> {
        val rotW = if (normRotation == 90 || normRotation == 270) rawHeight else rawWidth
        val rotH = if (normRotation == 90 || normRotation == 270) rawWidth else rawHeight
        val longest = max(rotW, rotH).coerceAtLeast(2)
        val cap = maxEdge.coerceAtLeast(2)
        val scale = if (longest > cap) cap.toFloat() / longest.toFloat() else 1f
        val outW = ((rotW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        val outH = ((rotH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        return outW to outH
    }

    fun play(
        fd: FileDescriptor,
        durationMs: Long,
        rotation: Int,
        keepRunning: () -> Boolean,
        onStarted: (Long) -> Unit,
        onFrame: (Bitmap, Long) -> Unit,
        needsFrame: () -> Boolean = { true }
    ) {
        require(durationMs > 0)
        val extractor = MediaExtractor()
        val callbackThread = HandlerThread("MirageCam-FrameAvailable").apply { start() }
        var codec: MediaCodec? = null
        var texture: SurfaceTexture? = null
        var surface: Surface? = null
        var display = EGL14.EGL_NO_DISPLAY
        var eglSurface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        var program = 0
        val textures = IntArray(1)
        try {
            extractor.setDataSource(fd)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("No video track")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val rawWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            val rawHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(rawWidth > 0 && rawHeight > 0)
            val normRotation = ((rotation % 360) + 360) % 360
            require(normRotation in intArrayOf(0, 90, 180, 270))
            // Apply display rotation ourselves, consistently with the still-image decoder.
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0)) {
                "EGL display unavailable"
            }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            val attrs = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE
            )
            check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
                "No EGL config"
            }
            val cfg = configs[0]!!
            eglContext = EGL14.eglCreateContext(
                display, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context unavailable" }

            // Cap readback size to the current device profile budget to avoid OOM/bandwidth stalls.
            val maxEdge = DeviceProfile.current.maxVideoEdgePx
            val (width, height) = computeOutputDimensions(rawWidth, rawHeight, normRotation, maxEdge)
            val byteCount = Math.multiplyExact(Math.multiplyExact(width, height), 4)

            eglSurface = EGL14.eglCreatePbufferSurface(
                display, cfg,
                intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0
            )
            check(eglSurface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) {
                "EGL surface unavailable"
            }
            program = makeProgram()
            GLES20.glGenTextures(1, textures, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            texture = SurfaceTexture(textures[0])
            val tex = texture
            val available = Semaphore(0)
            tex.setOnFrameAvailableListener({ available.release() }, Handler(callbackThread.looper))
            surface = Surface(tex)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, surface, null, 0)
            decoder.start()
            val uv = textureCoordinates(normRotation)
            val quad = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, uv[0], uv[1], 1f, -1f, uv[2], uv[3], -1f, 1f, uv[4], uv[5], 1f, 1f, uv[6], uv[7]))
                position(0)
            }
            val pixels = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
            val matrix = FloatArray(16)
            val info = MediaCodec.BufferInfo()
            val positionAttr = GLES20.glGetAttribLocation(program, "aPos")
            val uvAttr = GLES20.glGetAttribLocation(program, "aUv")
            val matrixUniform = GLES20.glGetUniformLocation(program, "uMatrix")
            val samplerUniform = GLES20.glGetUniformLocation(program, "tex")
            var inputEnded = false
            var loop = 0L
            var firstPtsUs = -1L
            var framesInLoop = 0
            var consecutiveEmptyLoops = 0
            val durationUs = Math.multiplyExact(durationMs, 1000L)
            val startedMs = SystemClock.elapsedRealtime()
            onStarted(startedMs)
            var checkedMatrixRotation = false
            while (keepRunning()) {
                if (!inputEnded) {
                    val slot = decoder.dequeueInputBuffer(10_000)
                    if (slot >= 0) {
                        val buf = decoder.getInputBuffer(slot) ?: error("No codec input buffer")
                        buf.clear()
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime.coerceAtLeast(0), 0)
                            extractor.advance()
                        }
                    }
                }
                val slot = decoder.dequeueOutputBuffer(info, 10_000)
                if (slot < 0) continue
                val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val hasFrame = info.size > 0 && !isCodecConfig
                val rawPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                if (hasFrame) {
                    framesInLoop++
                    if (firstPtsUs < 0L) firstPtsUs = rawPtsUs
                }
                val relPtsUs = if (firstPtsUs >= 0L) (rawPtsUs - firstPtsUs).coerceAtLeast(0L) else 0L
                val targetUs = loop * durationUs + relPtsUs
                var elapsedUs = (SystemClock.elapsedRealtime() - startedMs) * 1000L
                if (hasFrame) {
                    while (keepRunning() && targetUs > elapsedUs + 1000L) {
                        try {
                            Thread.sleep(minOf(20L, ((targetUs - elapsedUs) / 1000L).coerceAtLeast(1L)))
                        } catch (_: InterruptedException) {
                        }
                        elapsedUs = (SystemClock.elapsedRealtime() - startedMs) * 1000L
                    }
                }
                // Skip stale frames rather than accumulating latency on a busy device.
                val show = hasFrame && keepRunning() && elapsedUs - targetUs <= 150_000L && needsFrame()
                if (show) available.drainPermits()
                decoder.releaseOutputBuffer(slot, show)
                if (show) {
                    check(available.tryAcquire(2, TimeUnit.SECONDS)) { "Video texture timeout" }
                    tex.updateTexImage()
                    tex.getTransformMatrix(matrix)
                    if (!checkedMatrixRotation) {
                        checkedMatrixRotation = true
                        val codecAppliedQuarter = (normRotation == 90 || normRotation == 270) &&
                            DisplayOrientationResolver.hasQuarterRotationInGlMatrix(matrix)
                        val codecApplied180 = normRotation == 180 &&
                            DisplayOrientationResolver.has180RotationInGlMatrix(matrix)
                        if (codecAppliedQuarter || codecApplied180) {
                            // Some vendor MediaCodec decoders ignore KEY_ROTATION=0 and still apply
                            // the container rotation in SurfaceTexture's transform matrix.
                            val unrotatedUv = textureCoordinates(0)
                            quad.clear()
                            quad.put(
                                floatArrayOf(
                                    -1f, -1f, unrotatedUv[0], unrotatedUv[1],
                                     1f, -1f, unrotatedUv[2], unrotatedUv[3],
                                    -1f,  1f, unrotatedUv[4], unrotatedUv[5],
                                     1f,  1f, unrotatedUv[6], unrotatedUv[7]
                                )
                            )
                            quad.position(0)
                            VCamLog.i("HardwareVideoDecoder: MediaCodec already rotated transform matrix ($normRotation°); disabled duplicate UV rotation")
                        }
                    }
                    GLES20.glViewport(0, 0, width, height)
                    GLES20.glUseProgram(program)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
                    GLES20.glUniform1i(samplerUniform, 0)
                    GLES20.glUniformMatrix4fv(matrixUniform, 1, false, matrix, 0)
                    quad.position(0)
                    GLES20.glEnableVertexAttribArray(positionAttr)
                    GLES20.glVertexAttribPointer(positionAttr, 2, GLES20.GL_FLOAT, false, 16, quad)
                    quad.position(2)
                    GLES20.glEnableVertexAttribArray(uvAttr)
                    GLES20.glVertexAttribPointer(uvAttr, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GLES20.glDisableVertexAttribArray(positionAttr)
                    GLES20.glDisableVertexAttribArray(uvAttr)
                    pixels.clear()
                    GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                    check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "Video readback failed" }
                    pixels.position(0)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bitmap.copyPixelsFromBuffer(pixels)
                    if (keepRunning()) onFrame(bitmap, relPtsUs) else bitmap.recycle()
                }
                if (end && keepRunning()) {
                    if (framesInLoop == 0) {
                        consecutiveEmptyLoops++
                        check(consecutiveEmptyLoops < MAX_CONSECUTIVE_EMPTY_LOOPS) {
                            "Video decoder stalled at EOS without producing frames"
                        }
                        try {
                            Thread.sleep(50L)
                        } catch (_: InterruptedException) {
                        }
                    } else {
                        consecutiveEmptyLoops = 0
                    }
                    framesInLoop = 0
                    val nowElapsedUs = (SystemClock.elapsedRealtime() - startedMs) * 1000L
                    loop = maxOf(loop + 1L, nowElapsedUs / durationUs)
                    val inLoop = (nowElapsedUs - loop * durationUs).coerceAtLeast(0L)
                    extractor.seekTo(inLoop, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    decoder.flush()
                    inputEnded = false
                }
            }
        } finally {
            try { codec?.stop() } catch (_: Throwable) { }
            try { codec?.release() } catch (_: Throwable) { }
            try { surface?.release() } catch (_: Throwable) { }
            try { texture?.release() } catch (_: Throwable) { }
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (program != 0) GLES20.glDeleteProgram(program)
                if (textures[0] != 0) GLES20.glDeleteTextures(1, textures, 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
                // The default EGLDisplay is shared with the host app and other module contexts.
                // Destroy only our resources; terminating the display can invalidate theirs.
            }
            extractor.release()
            callbackThread.quitSafely()
        }
    }

    internal fun textureCoordinates(rotation: Int): FloatArray = when (rotation) {
        90 -> floatArrayOf(0f, 0f, 0f, 1f, 1f, 0f, 1f, 1f)
        180 -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f)
        270 -> floatArrayOf(1f, 1f, 1f, 0f, 0f, 1f, 0f, 0f)
        else -> floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    }

    private fun makeProgram(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Video shader failed" }
            return id
        }
        val vertex = shader(
            GLES20.GL_VERTEX_SHADER,
            "attribute vec4 aPos; attribute vec2 aUv; uniform mat4 uMatrix; varying vec2 vUv; void main(){gl_Position=aPos;vUv=(uMatrix*vec4(aUv,0.,1.)).xy;}"
        )
        val fragment = shader(
            GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 vUv; uniform samplerExternalOES tex; void main(){gl_FragColor=texture2D(tex,vUv);}"
        )
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Video shader link failed" }
        return program
    }
}
