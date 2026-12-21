package com.miragecam.module.hook

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import com.miragecam.module.render.EglSurfaceRenderer
import com.miragecam.module.render.VirtualFrameCache
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.DisplayOrientationResolver
import com.miragecam.module.shared.FrameTransform
import com.miragecam.module.shared.SurfaceKind
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Legacy Camera1 API hook (android.hardware.Camera) for apps that still use Camera1.
 * Handles preview Surface/SurfaceTexture (EGL), NV21 preview callbacks, and takePicture JPEG.
 *
 * Optimized for POCO M5s / POCO X5:
 * - Caches previewSize via setParameters() hook instead of calling synchronous cam.parameters
 *   Binder IPC on every onPreviewFrame() callback (eliminates 30 cameraserver IPCs/sec).
 * - Uses 320x240 dummy SurfaceTexture and drift-free display-priority frame pacing.
 */
@Suppress("DEPRECATION")
object Camera1Hook {

    private val lock = Any()
    private val states = WeakHashMap<Camera, Camera1State>()
    private val hookedCallbackClasses = ConcurrentHashMap.newKeySet<String>()
    private val inInternalPreviewTexture = ThreadLocal<Boolean>()

    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true

        try {
            XposedBridge.hookAllMethods(Camera::class.java, "open", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cam = param.result as? Camera ?: return
                    val camId = if (param.args.isNotEmpty() && param.args[0] is Int) {
                        param.args[0] as Int
                    } else {
                        findDefaultBackCameraId()
                    }
                    val info = Camera.CameraInfo()
                    try {
                        Camera.getCameraInfo(camId, info)
                    } catch (_: Throwable) {
                    }
                    synchronized(lock) {
                        states[cam] = Camera1State(
                            cameraId = camId,
                            sensorOrientation = info.orientation,
                            lensFacing = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) 0 else 1
                        )
                    }
                    VCamLog.d("Camera1.open(id=$camId, ori=${info.orientation}, facing=${info.facing})")
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "setParameters", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val params = param.args.firstOrNull() as? Camera.Parameters ?: return
                    val state = synchronized(lock) { states[cam] } ?: return
                    try {
                        params.previewSize?.let { sz ->
                            state.cachedPreviewWidth = sz.width
                            state.cachedPreviewHeight = sz.height
                        }
                    } catch (_: Throwable) {
                    }
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "setDisplayOrientation", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val deg = param.args.firstOrNull() as? Int ?: return
                    val state = getOrCreateState(cam)
                    state.displayOrientation = ((deg % 360) + 360) % 360
                    VCamLog.d("Camera1.setDisplayOrientation(cam=${state.cameraId}, deg=${state.displayOrientation})")
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "setPreviewTexture", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (inInternalPreviewTexture.get() == true) return
                    val cam = param.thisObject as? Camera ?: return
                    val tex = param.args.firstOrNull() as? SurfaceTexture ?: return
                    val state = getOrCreateState(cam)
                    if (state.isDummyTexture(tex)) return
                    if (!state.evaluateActive(forceReload = true)) return

                    state.setRealPreviewSurface(Surface(tex), ownsSurface = true)
                    param.args[0] = state.ensureDummyTexture()
                    VCamLog.i("Camera1.setPreviewTexture hijacked (cam=${state.cameraId})")
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "setPreviewDisplay", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val holder = param.args.firstOrNull() as? SurfaceHolder ?: return
                    val state = getOrCreateState(cam)
                    if (!state.evaluateActive(forceReload = true)) return

                    state.setRealPreviewSurface(holder.surface, ownsSurface = false)
                    inInternalPreviewTexture.set(true)
                    try {
                        cam.setPreviewTexture(state.ensureDummyTexture())
                        param.result = null
                        VCamLog.i("Camera1.setPreviewDisplay hijacked (cam=${state.cameraId})")
                    } catch (t: Throwable) {
                        VCamLog.e("Camera1.setPreviewDisplay redirect failed", t)
                    } finally {
                        inInternalPreviewTexture.remove()
                    }
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "startPreview", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val state = synchronized(lock) { states[cam] } ?: return
                    if (state.virtualActive) {
                        state.refreshPreviewSizeIfNeeded(cam)
                        state.startPump()
                    }
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "stopPreview", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    synchronized(lock) { states[cam] }?.stopPump()
                }
            })

            XposedBridge.hookAllMethods(Camera::class.java, "release", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val state = synchronized(lock) { states.remove(cam) }
                    state?.releaseAll()
                }
            })

            val cbHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cb = param.args.firstOrNull() as? Camera.PreviewCallback ?: return
                    hookPreviewCallbackClass(cb.javaClass)
                }
            }
            XposedBridge.hookAllMethods(Camera::class.java, "setPreviewCallback", cbHook)
            XposedBridge.hookAllMethods(Camera::class.java, "setPreviewCallbackWithBuffer", cbHook)
            XposedBridge.hookAllMethods(Camera::class.java, "setOneShotPreviewCallback", cbHook)

            XposedBridge.hookAllMethods(Camera::class.java, "takePicture", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cam = param.thisObject as? Camera ?: return
                    val state = getOrCreateState(cam)
                    if (!state.evaluateActive(forceReload = true)) return

                    val shutter = param.args.getOrNull(0) as? Camera.ShutterCallback
                    val jpegCb = param.args.lastOrNull() as? Camera.PictureCallback

                    val config = HookConfigReader.getConfig(forceReload = true)
                    val bmp = HookConfigReader.getSourceBitmap(config) ?: return

                    val params = try {
                        cam.parameters
                    } catch (_: Throwable) {
                        null
                    }
                    val picSize = params?.pictureSize
                    val picRotation = try {
                        params?.get("rotation")?.toIntOrNull() ?: 0
                    } catch (_: Throwable) {
                        0
                    }
                    val normPicRot = ((picRotation % 360) + 360) % 360
                    val swapPicDims = normPicRot == 90 || normPicRot == 270
                    val rawW = if (picSize != null) {
                        if (swapPicDims) picSize.height else picSize.width
                    } else {
                        bmp.width
                    }
                    val rawH = if (picSize != null) {
                        if (swapPicDims) picSize.width else picSize.height
                    } else {
                        bmp.height
                    }
                    val maxEdge = DeviceProfile.current.maxJpegEdgePx
                    val longest = maxOf(rawW, rawH).coerceAtLeast(2)
                    val scale = if (longest > maxEdge) maxEdge.toFloat() / longest.toFloat() else 1f
                    val targetW = ((rawW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    val targetH = ((rawH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    val mirrorFront = config.autoMirrorFront && state.lensFacing == 0

                    val jpegBytes = state.frameCache.getJpeg(
                        source = bmp,
                        width = targetW,
                        height = targetH,
                        config = config,
                        extraRotationDegrees = 0,
                        extraMirrorH = mirrorFront
                    )

                    try {
                        shutter?.onShutter()
                    } catch (_: Throwable) {
                    }
                    try {
                        jpegCb?.onPictureTaken(jpegBytes, cam)
                    } catch (t: Throwable) {
                        VCamLog.e("Camera1 jpegCb.onPictureTaken failed", t)
                    }
                    VCamLog.i("Camera1.takePicture delivered virtual JPEG ${targetW}x${targetH} (${jpegBytes.size / 1024} KB)")
                    param.result = null
                }
            })

            VCamLog.i("Camera1Hook installed")
        } catch (t: Throwable) {
            VCamLog.e("Failed to install Camera1Hook", t)
        }
    }

    private fun hookPreviewCallbackClass(cls: Class<*>) {
        val name = cls.name
        if (!hookedCallbackClasses.add(name)) return
        try {
            XposedBridge.hookAllMethods(cls, "onPreviewFrame", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args.size < 2) return
                    val data = param.args[0] as? ByteArray ?: return
                    val cam = param.args[1] as? Camera ?: return
                    val state = synchronized(lock) { states[cam] } ?: return
                    if (!state.evaluateActive(forceReload = false)) return

                    val config = HookConfigReader.getConfig(forceReload = false)
                    val bmp = HookConfigReader.getSourceBitmap(config) ?: return
                    state.refreshPreviewSizeIfNeeded(cam)
                    val pw = state.cachedPreviewWidth
                    val ph = state.cachedPreviewHeight
                    if (pw <= 0 || ph <= 0) return

                    val extraRot = if (config.autoSensorOrientation) {
                        FrameTransform.sensorPreRotation(state.sensorOrientation)
                    } else 0
                    val mirrorFront = config.autoMirrorFront && state.lensFacing == 0

                    val nv21 = state.frameCache.getNv21(
                        source = bmp,
                        width = pw,
                        height = ph,
                        config = config,
                        extraRotationDegrees = extraRot,
                        extraMirrorH = mirrorFront
                    )
                    if (nv21.size == data.size) {
                        System.arraycopy(nv21, 0, data, 0, nv21.size)
                    } else {
                        param.args[0] = nv21
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook PreviewCallback $name", t)
        }
    }

    private fun findDefaultBackCameraId(): Int {
        val count = try {
            Camera.getNumberOfCameras()
        } catch (_: Throwable) {
            0
        }
        val info = Camera.CameraInfo()
        for (i in 0 until count) {
            try {
                Camera.getCameraInfo(i, info)
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i
            } catch (_: Throwable) {
            }
        }
        return 0
    }

    private fun getOrCreateState(cam: Camera): Camera1State {
        synchronized(lock) {
            return states.getOrPut(cam) { Camera1State(0, 90, 1) }
        }
    }

    private class Camera1State(
        val cameraId: Int,
        val sensorOrientation: Int,
        val lensFacing: Int
    ) {
        @Volatile
        var virtualActive: Boolean = false

        @Volatile
        var displayOrientation: Int = -1

        @Volatile
        var cachedPreviewWidth: Int = 0

        @Volatile
        var cachedPreviewHeight: Int = 0

        val frameCache = VirtualFrameCache()

        @Volatile
        private var realSurface: Surface? = null
        private var ownsRealSurface: Boolean = false
        @Volatile
        private var dummyTexture: SurfaceTexture? = null

        private var pumpThread: HandlerThread? = null
        private var pumpHandler: Handler? = null
        private var eglRenderer: EglSurfaceRenderer? = null

        @Volatile
        private var running = false

        private val pumpRunnable = object : Runnable {
            override fun run() {
                if (!running || !virtualActive) return
                val tickStartMs = SystemClock.uptimeMillis()
                val config = HookConfigReader.getConfig(forceReload = false)
                val bmp = HookConfigReader.getSourceBitmap(config)
                val surf = realSurface
                if (bmp != null && surf != null && surf.isValid) {
                    val renderer = eglRenderer ?: EglSurfaceRenderer().also { eglRenderer = it }
                    val tracked = SurfaceOriginTracker.inspectDisplayGeometry(surf)
                    val effectiveKind = if (tracked.kind != SurfaceKind.UNKNOWN) {
                        tracked.kind
                    } else if (ownsRealSurface) {
                        SurfaceKind.SURFACE_TEXTURE
                    } else {
                        SurfaceKind.SURFACE_VIEW
                    }
                    val isLandscape = try {
                        Resources.getSystem()?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
                    } catch (_: Throwable) {
                        false
                    }
                    val plan = DisplayOrientationResolver.resolve(
                        surfaceKind = effectiveKind,
                        sensorOrientation = sensorOrientation,
                        displayOrientationOverride = displayOrientation,
                        viewWidth = tracked.viewWidth,
                        viewHeight = tracked.viewHeight,
                        viewTransformRotationDeg = tracked.viewTransformRotationDeg,
                        isDeviceLandscape = isLandscape,
                        config = config
                    )
                    val mirrorFront = config.autoMirrorFront && lensFacing == 0
                    val debugMeta = "cam1=$cameraId,kind=$effectiveKind,sensorOri=$sensorOrientation,dispOri=$displayOrientation," +
                        "view=${tracked.viewWidth.toInt()}x${tracked.viewHeight.toInt()},vRot=${tracked.viewTransformRotationDeg}," +
                        "prevRot=${config.previewSensorRotation},autoAsp=${config.autoPreviewAspect}"
                    renderer.renderFrame(
                        surface = surf,
                        sourceBitmap = bmp,
                        config = config,
                        frameCache = frameCache,
                        extraRotationDegrees = plan.extraRotationDegrees,
                        extraMirrorH = mirrorFront,
                        swapDisplayAspect = plan.swapDisplayAspect,
                        debugMeta = debugMeta
                    )
                }
                val intervalMs = VideoFrameSource.intervalMs(config.videoRevision, config.fps)
                val elapsedMs = SystemClock.uptimeMillis() - tickStartMs
                val nextDelayMs = (intervalMs - elapsedMs).coerceAtLeast(8L)
                pumpHandler?.postDelayed(this, nextDelayMs)
            }
        }

        fun refreshPreviewSizeIfNeeded(cam: Camera) {
            if (cachedPreviewWidth > 0 && cachedPreviewHeight > 0) return
            try {
                cam.parameters?.previewSize?.let { sz ->
                    cachedPreviewWidth = sz.width
                    cachedPreviewHeight = sz.height
                }
            } catch (_: Throwable) {
            }
        }

        fun evaluateActive(forceReload: Boolean): Boolean {
            val config = HookConfigReader.getConfig(forceReload)
            val active = config.enabled &&
                config.hasPhoto &&
                config.lensFilter.matchesLensFacing(lensFacing) &&
                HookConfigReader.getSourceBitmap(config) != null
            virtualActive = active
            return active
        }

        fun isDummyTexture(tex: SurfaceTexture): Boolean = dummyTexture === tex

        @Synchronized
        fun ensureDummyTexture(): SurfaceTexture {
            dummyTexture?.let { return it }
            return SurfaceTexture(false).apply {
                setDefaultBufferSize(320, 240)
                dummyTexture = this
            }
        }

        @Synchronized
        fun setRealPreviewSurface(surface: Surface, ownsSurface: Boolean) {
            val prevSurface = realSurface
            val prevOwned = ownsRealSurface
            realSurface = surface
            ownsRealSurface = ownsSurface
            if (prevSurface != null && prevSurface !== surface) {
                val h = pumpHandler
                if (h != null) {
                    h.post {
                        try {
                            eglRenderer?.releaseSurface(prevSurface)
                        } catch (_: Throwable) {
                        }
                        if (prevOwned) {
                            try {
                                prevSurface.release()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } else if (prevOwned) {
                    try {
                        prevSurface.release()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        @Synchronized
        fun startPump() {
            if (pumpThread == null) {
                val t = HandlerThread(
                    "MirageCam-Cam1-$cameraId",
                    Process.THREAD_PRIORITY_DISPLAY
                ).apply { start() }
                pumpThread = t
                pumpHandler = Handler(t.looper)
            }
            if (!running) {
                running = true
                pumpHandler?.removeCallbacks(pumpRunnable)
                pumpHandler?.post(pumpRunnable)
            }
        }

        @Synchronized
        fun stopPump() {
            running = false
            pumpHandler?.removeCallbacks(pumpRunnable)
        }

        @Synchronized
        fun releaseAll() {
            running = false
            virtualActive = false
            val h = pumpHandler
            val t = pumpThread
            val prevSurface = realSurface
            val prevOwned = ownsRealSurface
            pumpHandler = null
            pumpThread = null
            realSurface = null
            ownsRealSurface = false
            if (h != null && t != null) {
                h.removeCallbacksAndMessages(null)
                h.post {
                    try {
                        eglRenderer?.releaseAll()
                    } catch (_: Throwable) {
                    }
                    eglRenderer = null
                    if (prevOwned) {
                        try {
                            prevSurface?.release()
                        } catch (_: Throwable) {
                        }
                    }
                    frameCache.clear()
                    t.quitSafely()
                }
            } else if (prevOwned) {
                try {
                    prevSurface?.release()
                } catch (_: Throwable) {
                }
            }
            try {
                dummyTexture?.release()
            } catch (_: Throwable) {
            }
            dummyTexture = null
        }
    }
}
