package com.miragecam.module.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import android.view.Surface
import com.miragecam.module.hook.SurfaceInspector
import com.miragecam.module.hook.VCamLog
import com.miragecam.module.shared.VCamConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.IdentityHashMap

/**
 * Multi-Surface OpenGL ES 2.0 renderer (with automatic Canvas fallback) optimized for
 * tile-based mobile GPUs: ARM Mali-G76 MC4 (POCO M5s) and Qualcomm Adreno 619 (POCO X5).
 *
 * Key GPU optimizations:
 * - Requests EGL_WINDOW_BIT | EGL_PBUFFER_BIT with DEPTH=0 / STENCIL=0 to avoid wasted tile RAM
 *   and Mali pbuffer config mismatch failures.
 * - Retries window creation with non-recordable / RGBX fallback EGLConfig on EGL_BAD_MATCH.
 * - Tracks active EGLSurface to eliminate redundant eglMakeCurrent() calls in single-surface mode.
 * - Checks FrameKey before touching VirtualFrameCache, and uses glTexSubImage2D for in-place
 *   texture updates during live pan/zoom without Mali texture reallocation.
 * - Sets eglSwapInterval(0) so multi-surface pumping never stalls on display VSync.
 */
class EglSurfaceRenderer {

    private class SurfaceSlot(
        val eglSurface: EGLSurface,
        val textureId: Int,
        var uploadedKey: VirtualFrameCache.FrameKey? = null,
        var uploadedTexW: Int = 0,
        var uploadedTexH: Int = 0,
        var lastDefaultW: Int = 0,
        var lastDefaultH: Int = 0,
        var framesSinceSizeCheck: Int = 0,
        var lastLoggedSpec: String? = null
    )

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var primaryConfig: EGLConfig? = null
    private var fallbackConfigs: List<EGLConfig> = emptyList()
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTextureLoc: Int = -1

    private val surfaceSlots = IdentityHashMap<Surface, SurfaceSlot>()
    private val canvasFallbackSurfaces = IdentityHashMap<Surface, Boolean>()
    private val canvasFailCounts = IdentityHashMap<Surface, Int>()
    private val canvasLoggedSpecs = IdentityHashMap<Surface, String>()
    private val failedSurfaces = IdentityHashMap<Surface, Boolean>()
    private val canvasPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val canvasDstRect = Rect()
    private val queryDimOut = IntArray(1)

    private val quadVertices: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            // X, Y,     U, V  (GLUtils uploads row 0 at v=0, so top=+1 maps to v=0)
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
    )

    private fun ensureEglInitialized(): Boolean {
        if (eglContext != EGL14.EGL_NO_CONTEXT && programId != 0) return true

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            VCamLog.e("EGL: eglGetDisplay failed")
            return false
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            VCamLog.e("EGL: eglInitialize failed")
            return false
        }

        val candidates = ArrayList<EGLConfig>(4)
        chooseEglConfig(display, withRecordable = true, alphaSize = 8, requirePbuffer = true)?.let { candidates.add(it) }
        chooseEglConfig(display, withRecordable = false, alphaSize = 8, requirePbuffer = true)?.let {
            if (!candidates.contains(it)) candidates.add(it)
        }
        chooseEglConfig(display, withRecordable = true, alphaSize = 0, requirePbuffer = true)?.let {
            if (!candidates.contains(it)) candidates.add(it)
        }
        chooseEglConfig(display, withRecordable = false, alphaSize = 0, requirePbuffer = true)?.let {
            if (!candidates.contains(it)) candidates.add(it)
        }

        val config = candidates.firstOrNull()
        if (config == null) {
            VCamLog.e("EGL: chooseConfig failed")
            return false
        }

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            VCamLog.e("EGL: eglCreateContext failed err=0x${Integer.toHexString(EGL14.eglGetError())}")
            return false
        }

        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        val pbuf = EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
        if (pbuf == null || pbuf == EGL14.EGL_NO_SURFACE) {
            VCamLog.e("EGL: eglCreatePbufferSurface failed err=0x${Integer.toHexString(EGL14.eglGetError())}")
            EGL14.eglDestroyContext(display, context)
            return false
        }

        if (!EGL14.eglMakeCurrent(display, pbuf, pbuf, context)) {
            VCamLog.e("EGL: eglMakeCurrent(pbuffer) failed")
            EGL14.eglDestroySurface(display, pbuf)
            EGL14.eglDestroyContext(display, context)
            return false
        }

        val program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            VCamLog.e("EGL: shader compile/link failed")
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuf)
            EGL14.eglDestroyContext(display, context)
            return false
        }

        // Disable unused pipeline stages once for Mali-G76 / Adreno 619 TBDR efficiency
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        eglDisplay = display
        primaryConfig = config
        fallbackConfigs = candidates.drop(1)
        eglContext = context
        pbufferSurface = pbuf
        currentEglSurface = pbuf
        programId = program
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")
        VCamLog.d("EGL initialized (GLES 2.0, configs=${candidates.size})")
        return true
    }

    private fun chooseEglConfig(
        display: EGLDisplay,
        withRecordable: Boolean,
        alphaSize: Int,
        requirePbuffer: Boolean
    ): EGLConfig? {
        val surfaceType = if (requirePbuffer) {
            EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT
        } else {
            EGL14.EGL_WINDOW_BIT
        }
        val list = ArrayList<Int>(20)
        list.add(EGL14.EGL_SURFACE_TYPE); list.add(surfaceType)
        list.add(EGL14.EGL_RED_SIZE); list.add(8)
        list.add(EGL14.EGL_GREEN_SIZE); list.add(8)
        list.add(EGL14.EGL_BLUE_SIZE); list.add(8)
        list.add(EGL14.EGL_ALPHA_SIZE); list.add(alphaSize)
        list.add(EGL14.EGL_DEPTH_SIZE); list.add(0)
        list.add(EGL14.EGL_STENCIL_SIZE); list.add(0)
        list.add(EGL14.EGL_RENDERABLE_TYPE); list.add(EGL14.EGL_OPENGL_ES2_BIT)
        if (withRecordable) {
            list.add(EGL_RECORDABLE_ANDROID); list.add(1)
        }
        list.add(EGL14.EGL_NONE)

        val attribs = list.toIntArray()
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)) {
            return null
        }
        return if (numConfigs[0] > 0) configs[0] else null
    }

    private fun createWindowSurfaceWithFallback(surface: Surface): EGLSurface {
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val allConfigs = buildList {
            primaryConfig?.let { add(it) }
            addAll(fallbackConfigs)
        }
        for (cfg in allConfigs) {
            val eglSurf = try {
                EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, surfAttribs, 0)
            } catch (t: Throwable) {
                VCamLog.d("EGL: eglCreateWindowSurface threw: ${t.message}")
                EGL14.EGL_NO_SURFACE
            }
            if (eglSurf != null && eglSurf != EGL14.EGL_NO_SURFACE) {
                return eglSurf
            }
        }
        return EGL14.EGL_NO_SURFACE
    }

    private fun makeSurfaceCurrent(target: EGLSurface): Boolean {
        if (currentEglSurface == target) return true
        val ok = EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)
        currentEglSurface = if (ok) target else EGL14.EGL_NO_SURFACE
        return ok
    }

    /**
     * Renders one frame to [surface]. Returns true if succeeded, false if surface is invalid/failed.
     */
    fun renderFrame(
        surface: Surface,
        sourceBitmap: Bitmap,
        config: VCamConfig,
        frameCache: VirtualFrameCache,
        extraRotationDegrees: Int,
        extraMirrorH: Boolean,
        swapDisplayAspect: Boolean = false,
        debugMeta: String = ""
    ): Boolean {
        if (!surface.isValid) {
            releaseSurface(surface)
            return false
        }
        if (failedSurfaces.containsKey(surface)) {
            return false
        }
        if (canvasFallbackSurfaces.containsKey(surface)) {
            return renderViaCanvas(
                surface, sourceBitmap, config, frameCache,
                extraRotationDegrees, extraMirrorH, swapDisplayAspect, debugMeta
            )
        }

        if (!ensureEglInitialized()) {
            canvasFallbackSurfaces[surface] = true
            return renderViaCanvas(
                surface, sourceBitmap, config, frameCache,
                extraRotationDegrees, extraMirrorH, swapDisplayAspect, debugMeta
            )
        }

        var slot = surfaceSlots[surface]
        var defaultSize: Pair<Int, Int>? = null
        if (slot == null) {
            defaultSize = SurfaceInspector.getDefaultBufferSize(surface)
        } else {
            slot.framesSinceSizeCheck++
            if (slot.framesSinceSizeCheck >= SIZE_CHECK_INTERVAL_FRAMES) {
                slot.framesSinceSizeCheck = 0
                defaultSize = SurfaceInspector.getDefaultBufferSize(surface)
                if (defaultSize != null && slot.lastDefaultW > 0 && slot.lastDefaultH > 0) {
                    if (defaultSize.first != slot.lastDefaultW || defaultSize.second != slot.lastDefaultH) {
                        VCamLog.d(
                            "EGL: Surface default size changed ${slot.lastDefaultW}x${slot.lastDefaultH} -> " +
                                "${defaultSize.first}x${defaultSize.second}, recreating EGLSurface"
                        )
                        releaseSurface(surface)
                        slot = null
                    }
                }
            }
        }

        if (slot == null) {
            val eglSurf = createWindowSurfaceWithFallback(surface)
            if (eglSurf == EGL14.EGL_NO_SURFACE) {
                val err = EGL14.eglGetError()
                VCamLog.d("EGL: windowSurface unavailable (err=0x${Integer.toHexString(err)}), trying Canvas fallback")
                canvasFallbackSurfaces[surface] = true
                return renderViaCanvas(
                    surface, sourceBitmap, config, frameCache,
                    extraRotationDegrees, extraMirrorH, swapDisplayAspect, debugMeta
                )
            }

            if (!makeSurfaceCurrent(eglSurf)) {
                EGL14.eglDestroySurface(eglDisplay, eglSurf)
                canvasFallbackSurfaces[surface] = true
                return renderViaCanvas(
                    surface, sourceBitmap, config, frameCache,
                    extraRotationDegrees, extraMirrorH, swapDisplayAspect, debugMeta
                )
            }

            // Avoid VSync stalls when pumping multiple surfaces on 60Hz (M5s) or 120Hz (X5)
            try {
                EGL14.eglSwapInterval(eglDisplay, 0)
            } catch (_: Throwable) {
            }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            val texId = texIds[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            slot = SurfaceSlot(
                eglSurface = eglSurf,
                textureId = texId,
                lastDefaultW = defaultSize?.first ?: 0,
                lastDefaultH = defaultSize?.second ?: 0
            )
            surfaceSlots[surface] = slot
        } else {
            if (!makeSurfaceCurrent(slot.eglSurface)) {
                val err = EGL14.eglGetError()
                VCamLog.d("EGL: eglMakeCurrent failed (err=0x${Integer.toHexString(err)}), dropping surface")
                releaseSurface(surface)
                return false
            }
        }

        val queriedW = querySurfaceDim(slot.eglSurface, EGL14.EGL_WIDTH)
        val queriedH = querySurfaceDim(slot.eglSurface, EGL14.EGL_HEIGHT)
        val fallbackW = defaultSize?.first ?: slot.lastDefaultW
        val fallbackH = defaultSize?.second ?: slot.lastDefaultH
        val surfW = (if (queriedW > 2) queriedW else fallbackW).coerceAtLeast(2)
        val surfH = (if (queriedH > 2) queriedH else fallbackH).coerceAtLeast(2)

        val normExtraRot = ((extraRotationDegrees % 360) + 360) % 360
        val swapLogicalAspect = swapDisplayAspect && (normExtraRot == 0 || normExtraRot == 180) && surfW > surfH
        val renderW = if (swapLogicalAspect) surfH else surfW
        val renderH = if (swapLogicalAspect) surfW else surfH

        val spec = "${surfW}x${surfH}->${renderW}x${renderH}:swap=$swapLogicalAspect:rot=$normExtraRot:$debugMeta"
        if (slot.lastLoggedSpec != spec) {
            slot.lastLoggedSpec = spec
            val suffix = if (debugMeta.isNotEmpty()) ", $debugMeta" else ""
            VCamLog.i("EGL render spec: buf=${surfW}x${surfH}, logical=${renderW}x${renderH}, swapAspect=$swapLogicalAspect, extraRot=$normExtraRot$suffix")
        }

        // Check FrameKey BEFORE calling frameCache.getBitmap() so steady-state ticks do zero CPU/lock work
        val expectedKey = frameCache.makeKey(
            width = renderW,
            height = renderH,
            config = config,
            source = sourceBitmap,
            extraRotationDegrees = normExtraRot,
            extraMirrorH = extraMirrorH
        )

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.textureId)
        if (slot.uploadedKey != expectedKey) {
            val (frameKey, renderedBitmap) = frameCache.getBitmap(
                source = sourceBitmap,
                width = renderW,
                height = renderH,
                config = config,
                extraRotationDegrees = normExtraRot,
                extraMirrorH = extraMirrorH
            )
            if (slot.uploadedTexW == renderedBitmap.width && slot.uploadedTexH == renderedBitmap.height) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, renderedBitmap)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, renderedBitmap, 0)
                slot.uploadedTexW = renderedBitmap.width
                slot.uploadedTexH = renderedBitmap.height
            }
            slot.uploadedKey = frameKey
        }

        GLES20.glViewport(0, 0, surfW, surfH)
        // Explicit glClear discards old tile contents on Mali-G76 / Adreno 619 TBDR (saves DDR readback)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glUniform1i(uTextureLoc, 0)

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)

        try {
            EGLExt.eglPresentationTimeANDROID(
                eglDisplay,
                slot.eglSurface,
                SystemClock.elapsedRealtimeNanos()
            )
        } catch (_: Throwable) {
            // Optional EGL extension
        }

        val swapped = EGL14.eglSwapBuffers(eglDisplay, slot.eglSurface)
        if (!swapped) {
            val err = EGL14.eglGetError()
            VCamLog.d("EGL: eglSwapBuffers failed (err=0x${Integer.toHexString(err)}), releasing surface")
            releaseSurface(surface)
            return false
        }
        return true
    }

    private fun renderViaCanvas(
        surface: Surface,
        sourceBitmap: Bitmap,
        config: VCamConfig,
        frameCache: VirtualFrameCache,
        extraRotationDegrees: Int,
        extraMirrorH: Boolean,
        swapDisplayAspect: Boolean,
        debugMeta: String = ""
    ): Boolean {
        return try {
            val canvas: Canvas = try {
                surface.lockHardwareCanvas()
            } catch (_: Throwable) {
                surface.lockCanvas(null)
            }
            try {
                val w = canvas.width.coerceAtLeast(2)
                val h = canvas.height.coerceAtLeast(2)
                val normExtraRot = ((extraRotationDegrees % 360) + 360) % 360
                val swapLogicalAspect = swapDisplayAspect && (normExtraRot == 0 || normExtraRot == 180) && w > h
                val renderW = if (swapLogicalAspect) h else w
                val renderH = if (swapLogicalAspect) w else h
                val spec = "${w}x${h}->${renderW}x${renderH}:swap=$swapLogicalAspect:rot=$normExtraRot:$debugMeta"
                if (canvasLoggedSpecs[surface] != spec) {
                    canvasLoggedSpecs[surface] = spec
                    val suffix = if (debugMeta.isNotEmpty()) ", $debugMeta" else ""
                    VCamLog.i("Canvas render spec: buf=${w}x${h}, logical=${renderW}x${renderH}, swapAspect=$swapLogicalAspect, extraRot=$normExtraRot$suffix")
                }
                val (_, rendered) = frameCache.getBitmap(
                    source = sourceBitmap,
                    width = renderW,
                    height = renderH,
                    config = config,
                    extraRotationDegrees = normExtraRot,
                    extraMirrorH = extraMirrorH
                )
                canvasDstRect.set(0, 0, w, h)
                canvas.drawBitmap(rendered, null, canvasDstRect, canvasPaint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            canvasFailCounts.remove(surface)
            true
        } catch (t: Throwable) {
            val fails = (canvasFailCounts[surface] ?: 0) + 1
            canvasFailCounts[surface] = fails
            VCamLog.d("Canvas fallback failed ($fails/$MAX_CANVAS_CONSECUTIVE_FAILURES) for surface: ${t.message}")
            if (fails >= MAX_CANVAS_CONSECUTIVE_FAILURES) {
                failedSurfaces[surface] = true
            }
            false
        }
    }

    private fun querySurfaceDim(eglSurf: EGLSurface, what: Int): Int {
        EGL14.eglQuerySurface(eglDisplay, eglSurf, what, queryDimOut, 0)
        return queryDimOut[0]
    }

    fun releaseSurface(surface: Surface) {
        canvasFallbackSurfaces.remove(surface)
        canvasFailCounts.remove(surface)
        canvasLoggedSpecs.remove(surface)
        failedSurfaces.remove(surface)
        val slot = surfaceSlots.remove(surface) ?: return
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                if (makeSurfaceCurrent(pbufferSurface)) {
                    GLES20.glDeleteTextures(1, intArrayOf(slot.textureId), 0)
                }
            }
            if (currentEglSurface == slot.eglSurface) {
                currentEglSurface = EGL14.EGL_NO_SURFACE
            }
            EGL14.eglDestroySurface(eglDisplay, slot.eglSurface)
        }
    }

    fun releaseAll() {
        val surfaces = surfaceSlots.keys.toList()
        for (s in surfaces) {
            releaseSurface(s)
        }
        canvasFallbackSurfaces.clear()
        canvasFailCounts.clear()
        canvasLoggedSpecs.clear()
        failedSurfaces.clear()

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                if (makeSurfaceCurrent(pbufferSurface) && programId != 0) {
                    GLES20.glDeleteProgram(programId)
                    programId = 0
                }
            }
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            currentEglSurface = EGL14.EGL_NO_SURFACE
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            // The default display may also be used by the host or video decoder.
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        primaryConfig = null
        fallbackConfigs = emptyList()
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            VCamLog.e("EGL link error: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            VCamLog.e("EGL shader compile error: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val SIZE_CHECK_INTERVAL_FRAMES = 15
        private const val MAX_CANVAS_CONSECUTIVE_FAILURES = 5

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                vTexCoord = aTexCoord;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
