package com.miragecam.module.hook

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import com.miragecam.module.render.EglSurfaceRenderer
import com.miragecam.module.render.VirtualFrameCache
import com.miragecam.module.render.YuvConverter
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.DisplayOrientationResolver
import com.miragecam.module.shared.FrameTransform
import com.miragecam.module.shared.SurfaceKind
import com.miragecam.module.shared.VCamConfig
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.nio.ByteOrder
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Comprehensive Camera2 / CameraX hook for Android 12–17 (MIUI 13/14, HyperOS 1/2, AOSP),
 * specifically tuned for POCO M5s (Helio G95 / Mali-G76) and POCO X5 5G (Snapdragon 695 / Adreno 619).
 *
 * Strategy:
 * 1. Capture camera characteristics (sensor orientation, lens facing, smallest low-power dummy YUV size).
 * 2. When virtual camera is active, redirect real CameraDevice HAL outputs (including Xiaomi MIUI's
 *    createCustomCaptureSession vendor opModes) to a tiny self-draining dummy YUV ImageReader (320x240)
 *    so HAL produces real TotalCaptureResult metadata with minimal ISP heat and memory traffic.
 * 3. Pump our transformed photo directly into the app's real Surfaces:
 *    - Preview / TextureView / SurfaceView / MediaCodec Surfaces -> OpenGL ES 2.0 (EglSurfaceRenderer)
 *    - YUV_420_888 / RGBA_8888 ImageReader Surfaces (including untracked NDK AImageReader) -> ImageWriter
 *    - JPEG / JPEG_R ImageReader Surfaces -> ImageWriter BLOB (API 33+) with automatic shadow 1D
 *      ImageReader fallback (API 31-32 Android 12 & strict MTK/Qualcomm Gralloc).
 */
object Camera2Hook {

    private data class CameraInfo(
        val cameraId: String,
        val sensorOrientation: Int = 90,
        val lensFacing: Int? = null,
        val dummyWidth: Int = 320,
        val dummyHeight: Int = 240
    )

    private val cameraInfoById = ConcurrentHashMap<String, CameraInfo>()

    // ImageFormat.JPEG_R == 0x1005 (API 34+), HEIC_ULTRAHDR == 0x1006 (API 36+)
    private const val FORMAT_JPEG_R = 0x1005
    private const val FORMAT_HEIC_ULTRAHDR = 0x1006
    private const val JPEG_BLOB_TRAILER_SIZE = 8
    private const val CAMERA3_JPEG_BLOB_ID = 0x00FF

    private fun isJpegFormat(format: Int): Boolean =
        format == ImageFormat.JPEG || format == FORMAT_JPEG_R

    private fun isStillOnlyFormat(format: Int): Boolean =
        isJpegFormat(format) || format == ImageFormat.HEIC || format == FORMAT_HEIC_ULTRAHDR

    private class PendingCapture(
        val request: CaptureRequest,
        val targets: Set<Surface>,
        val jpegOrientation: Int?
    ) {
        val startedTimestamp = AtomicLong(-1L)
        val delivered = AtomicBoolean(false)
    }

    /**
     * Wraps the app's CaptureCallback for still captures so we observe the exact HAL
     * CaptureResult.SENSOR_TIMESTAMP and stamp the identical nanosecond timestamp onto
     * our virtual ImageReader buffer (required by CameraX MetadataImageReader).
     */
    private class VirtualCaptureCallback(
        private val delegate: CameraCaptureSession.CaptureCallback?,
        private val state: DeviceSessionState,
        private val pending: List<PendingCapture>
    ) : CameraCaptureSession.CaptureCallback() {

        private fun findPendingForStart(request: CaptureRequest): PendingCapture? {
            return pending.firstOrNull { !it.delivered.get() && it.startedTimestamp.get() < 0L && it.request === request }
                ?: pending.firstOrNull { !it.delivered.get() && it.startedTimestamp.get() < 0L && it.request == request }
                ?: pending.firstOrNull { !it.delivered.get() && it.startedTimestamp.get() < 0L }
                ?: pending.firstOrNull { !it.delivered.get() && it.request === request }
                ?: pending.firstOrNull { !it.delivered.get() }
        }

        private fun findPendingForFinish(request: CaptureRequest): PendingCapture? {
            return pending.firstOrNull { !it.delivered.get() && it.request === request }
                ?: pending.firstOrNull { !it.delivered.get() && it.request == request }
                ?: pending.firstOrNull { !it.delivered.get() }
        }

        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            findPendingForStart(request)?.startedTimestamp?.set(timestamp)
            delegate?.onCaptureStarted(session, request, timestamp, frameNumber)
        }

        override fun onReadoutStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                delegate?.onReadoutStarted(session, request, timestamp, frameNumber)
            }
        }

        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult
        ) {
            delegate?.onCaptureProgressed(session, request, partialResult)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val entry = findPendingForFinish(request)
            if (entry != null && entry.delivered.compareAndSet(false, true)) {
                val resultTs = try {
                    result.get(CaptureResult.SENSOR_TIMESTAMP)
                } catch (_: Throwable) {
                    null
                }
                val startedTs = entry.startedTimestamp.get()
                val exactTs = resultTs ?: if (startedTs > 0L) startedTs else SystemClock.elapsedRealtimeNanos()
                VCamLog.d("Still capture HAL completed: resultTs=$resultTs startedTs=$startedTs -> exactTs=$exactTs")
                state.pushSingleCapture(entry.targets, entry.jpegOrientation, exactTs, delayMs = 0L)
            }
            delegate?.onCaptureCompleted(session, request, result)
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            val entry = findPendingForFinish(request)
            if (entry != null && entry.delivered.compareAndSet(false, true)) {
                val startedTs = entry.startedTimestamp.get()
                val fallbackTs = if (startedTs > 0L) startedTs else SystemClock.elapsedRealtimeNanos()
                state.pushSingleCapture(entry.targets, entry.jpegOrientation, fallbackTs, delayMs = 0L)
            }
            delegate?.onCaptureFailed(session, request, failure)
        }

        override fun onCaptureSequenceCompleted(
            session: CameraCaptureSession,
            sequenceId: Int,
            frameNumber: Long
        ) {
            delegate?.onCaptureSequenceCompleted(session, sequenceId, frameNumber)
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            delegate?.onCaptureSequenceAborted(session, sequenceId)
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long
        ) {
            delegate?.onCaptureBufferLost(session, request, target, frameNumber)
        }
    }

    private const val EXTRA_DEPTH_INC = "vcam_depth_inc"

    private val lock = Any()
    private val deviceStates = WeakHashMap<CameraDevice, DeviceSessionState>()
    private val builderToDevice = WeakHashMap<CaptureRequest.Builder, DeviceSessionState>()
    private val builderRealTargets = WeakHashMap<CaptureRequest.Builder, MutableSet<Surface>>()
    private val builderHasDummy = WeakHashMap<CaptureRequest.Builder, Boolean>()
    private val requestRealTargets = IdentityWeakMap<CaptureRequest, Set<Surface>>()
    private val deferredOcSurfaces = WeakHashMap<OutputConfiguration, MutableSet<Surface>>()

    private val sessionCreateDepth = ThreadLocal<Int>()
    private val repeatingHookDepth = ThreadLocal<Int>()
    private val captureHookDepth = ThreadLocal<Int>()

    private fun enterDepth(tl: ThreadLocal<Int>, param: XC_MethodHook.MethodHookParam): Boolean {
        val prev = tl.get() ?: 0
        tl.set(prev + 1)
        param.setObjectExtra(EXTRA_DEPTH_INC, true)
        return prev == 0
    }

    private fun exitDepth(tl: ThreadLocal<Int>, param: XC_MethodHook.MethodHookParam) {
        if (param.getObjectExtra(EXTRA_DEPTH_INC) != true) return
        val cur = (tl.get() ?: 1) - 1
        if (cur <= 0) tl.remove() else tl.set(cur)
    }

    private val dummyDrainThread: HandlerThread by lazy {
        HandlerThread("MirageCam-DummyDrain", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    }
    private val dummyDrainHandler: Handler by lazy {
        Handler(dummyDrainThread.looper)
    }

    @Volatile
    private var installed = false

    fun install(classLoader: ClassLoader) {
        if (installed) return
        installed = true

        hookCameraManager(classLoader)
        hookCaptureRequestBuilder(classLoader)
        hookOutputConfiguration(classLoader)
        hookCameraDeviceImpl(classLoader)
        hookCameraCaptureSessionImpl(classLoader)
        VCamLog.i("Camera2Hook installed")
    }

    private fun hookCameraManager(classLoader: ClassLoader) {
        try {
            val cmClass = XposedHelpers.findClass("android.hardware.camera2.CameraManager", classLoader)

            XposedBridge.hookAllMethods(cmClass, "getCameraCharacteristics", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val camId = param.args.firstOrNull() as? String ?: return
                    val chars = param.result as? CameraCharacteristics ?: return
                    recordCharacteristics(camId, chars)
                }
            })

            val openCamHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val camId = param.args.firstOrNull() as? String ?: return
                    val cm = param.thisObject as? CameraManager ?: return
                    if (!cameraInfoById.containsKey(camId)) {
                        try {
                            recordCharacteristics(camId, cm.getCameraCharacteristics(camId))
                        } catch (_: Throwable) {
                        }
                    }
                    VCamLog.d("CameraManager.${param.method.name}(id=$camId, info=${cameraInfoById[camId]})")
                }
            }

            XposedBridge.hookAllMethods(cmClass, "openCamera", openCamHook)
            try {
                // Used by Xiaomi MIUI / HyperOS privileged camera apps
                XposedBridge.hookAllMethods(cmClass, "openCameraForUid", openCamHook)
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook CameraManager", t)
        }
    }

    private fun recordCharacteristics(camId: String, chars: CameraCharacteristics) {
        try {
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val dummySize = pickDummyYuvSize(chars)
            cameraInfoById[camId] = CameraInfo(
                cameraId = camId,
                sensorOrientation = orientation,
                lensFacing = facing,
                dummyWidth = dummySize.width,
                dummyHeight = dummySize.height
            )
        } catch (_: Throwable) {
        }
    }

    private fun pickDummyYuvSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(320, 240)
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(320, 240)
        // Pick smallest supported standard 4:3/CIF dummy size (320x240 preferred) to cut ISP heat & DMA bandwidth 4x
        for ((prefW, prefH) in DeviceProfile.current.preferredDummySizes) {
            sizes.firstOrNull { it.width == prefW && it.height == prefH }?.let { return it }
        }
        val moderate = sizes.filter { it.width >= 176 && it.height >= 144 }
        return moderate.minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(320, 240)
    }

    private fun hookCaptureRequestBuilder(classLoader: ClassLoader) {
        try {
            val builderClass = XposedHelpers.findClass(
                "android.hardware.camera2.CaptureRequest\$Builder",
                classLoader
            )

            XposedBridge.hookAllMethods(builderClass, "addTarget", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val builder = param.thisObject as? CaptureRequest.Builder ?: return
                    val surface = param.args.firstOrNull() as? Surface ?: return

                    val state: DeviceSessionState
                    synchronized(lock) {
                        state = builderToDevice[builder] ?: return
                    }

                    val dummy = state.dummySurface
                    if (dummy != null && surface === dummy) {
                        return
                    }

                    val active = if (state.sessionConfigured) {
                        state.virtualActive
                    } else {
                        state.evaluateVirtualActive(forceReload = false)
                    }
                    synchronized(lock) {
                        val set = builderRealTargets.getOrPut(builder) { newIdentitySurfaceSet() }
                        set.add(surface)
                        state.recordRealSurface(surface)
                    }

                    if (!active) return

                    val sink = state.ensureDummySurface() ?: return
                    val alreadyHasDummy: Boolean
                    synchronized(lock) {
                        alreadyHasDummy = builderHasDummy[builder] == true
                        if (!alreadyHasDummy) {
                            builderHasDummy[builder] = true
                        }
                    }

                    if (alreadyHasDummy) {
                        param.result = null
                    } else {
                        param.args[0] = sink
                    }
                }
            })

            XposedBridge.hookAllMethods(builderClass, "removeTarget", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val builder = param.thisObject as? CaptureRequest.Builder ?: return
                    val surface = param.args.firstOrNull() as? Surface ?: return

                    val state: DeviceSessionState
                    synchronized(lock) {
                        state = builderToDevice[builder] ?: return
                        builderRealTargets[builder]?.remove(surface)
                    }
                    if (!state.virtualActive) return

                    val remainingEmpty: Boolean
                    synchronized(lock) {
                        remainingEmpty = builderRealTargets[builder].isNullOrEmpty()
                    }
                    if (!remainingEmpty) {
                        param.result = null
                    } else {
                        val sink = state.dummySurface
                        if (sink != null) {
                            param.args[0] = sink
                            synchronized(lock) { builderHasDummy[builder] = false }
                        }
                    }
                }
            })

            XposedBridge.hookAllMethods(builderClass, "build", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val builder = param.thisObject as? CaptureRequest.Builder ?: return
                    val request = param.result as? CaptureRequest ?: return
                    synchronized(lock) {
                        val targets = builderRealTargets[builder]
                        if (!targets.isNullOrEmpty()) {
                            val copy = newIdentitySurfaceSet()
                            copy.addAll(targets)
                            requestRealTargets[request] = copy
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook CaptureRequest.Builder", t)
        }
    }

    private fun hookOutputConfiguration(classLoader: ClassLoader) {
        try {
            val ocClass = XposedHelpers.findClass(
                "android.hardware.camera2.params.OutputConfiguration",
                classLoader
            )
            XposedBridge.hookAllMethods(ocClass, "addSurface", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val oc = param.thisObject as? OutputConfiguration ?: return
                    val surface = param.args.firstOrNull() as? Surface ?: return
                    synchronized(lock) {
                        deferredOcSurfaces.getOrPut(oc) { newIdentitySurfaceSet() }.add(surface)
                    }
                }
            })
            try {
                XposedBridge.hookAllMethods(ocClass, "removeSurface", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val oc = param.thisObject as? OutputConfiguration ?: return
                        val surface = param.args.firstOrNull() as? Surface ?: return
                        synchronized(lock) {
                            deferredOcSurfaces[oc]?.remove(surface)
                        }
                    }
                })
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook OutputConfiguration", t)
        }
    }

    private fun hookCameraDeviceImpl(classLoader: ClassLoader) {
        val devImplClass = try {
            XposedHelpers.findClass("android.hardware.camera2.impl.CameraDeviceImpl", classLoader)
        } catch (t: Throwable) {
            VCamLog.e("CameraDeviceImpl not found", t)
            return
        }

        val createReqHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val device = param.thisObject as? CameraDevice ?: return
                val builder = param.result as? CaptureRequest.Builder ?: return
                val state = getOrCreateDeviceState(device)
                synchronized(lock) {
                    builderToDevice[builder] = state
                }
            }
        }
        try {
            XposedBridge.hookAllMethods(devImplClass, "createCaptureRequest", createReqHook)
            XposedBridge.hookAllMethods(devImplClass, "createReprocessCaptureRequest", createReqHook)
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook CameraDeviceImpl.createCaptureRequest", t)
        }

        // Hook all public and Xiaomi MIUI/HyperOS system session creation entrypoints
        val sessionMethodNames = listOf(
            "createCaptureSession",
            "createCaptureSessionByOutputConfigurations",
            "createConstrainedHighSpeedCaptureSession",
            "createReprocessableCaptureSession",
            "createReprocessableCaptureSessionByConfigurations",
            "createCustomCaptureSession"
        )

        val createSessionHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!enterDepth(sessionCreateDepth, param)) return
                val device = param.thisObject as? CameraDevice ?: return
                val state = getOrCreateDeviceState(device)

                val shouldHijack = state.evaluateVirtualActive(forceReload = true)
                if (!shouldHijack) {
                    state.onRealSessionStarted()
                    return
                }

                val sink = state.ensureDummySurface() ?: run {
                    state.onRealSessionStarted()
                    return
                }
                val args = param.args
                if (args.isEmpty()) return

                try {
                    val methodName = param.method.name
                    when {
                        methodName == "createCustomCaptureSession" && args.size >= 3 && args[1] is List<*> -> {
                            // Xiaomi MIUI / HyperOS signature:
                            // (InputConfiguration?, List<OutputConfiguration>, int operatingMode, StateCallback, Handler)
                            val origOpMode = args[2] as? Int ?: 0
                            args[0] = null
                            handleListSessionArg(args, 1, args[1] as List<*>, state, sink, methodName)
                            if (args[2] is Int) {
                                args[2] = SessionConfiguration.SESSION_REGULAR
                            }
                            VCamLog.i("Hijacked MIUI createCustomCaptureSession (opMode=0x${Integer.toHexString(origOpMode)} -> 0)")
                        }
                        args[0] is SessionConfiguration -> {
                            val first = args[0] as SessionConfiguration
                            val realSurfaces = extractSurfacesFromOutputConfigs(first.outputConfigurations)
                            state.onSessionStarted(realSurfaces)
                            val replacement = SessionConfiguration(
                                SessionConfiguration.SESSION_REGULAR,
                                listOf(OutputConfiguration(sink)),
                                first.executor,
                                first.stateCallback
                            )
                            args[0] = replacement
                            VCamLog.i("Hijacked createCaptureSession(SessionConfiguration) cam=${state.cameraInfo.cameraId} realSurfaces=${realSurfaces.size}")
                        }
                        args[0] is List<*> -> {
                            handleListSessionArg(args, 0, args[0] as List<*>, state, sink, methodName)
                        }
                        args.size > 1 && args[1] is List<*> -> {
                            handleListSessionArg(args, 1, args[1] as List<*>, state, sink, methodName)
                        }
                    }
                } catch (t: Throwable) {
                    VCamLog.e("Error hijacking ${param.method.name}", t)
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                exitDepth(sessionCreateDepth, param)
            }
        }

        for (methodName in sessionMethodNames) {
            try {
                XposedBridge.hookAllMethods(devImplClass, methodName, createSessionHook)
            } catch (_: Throwable) {
            }
        }

        try {
            XposedBridge.hookAllMethods(devImplClass, "close", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val device = param.thisObject as? CameraDevice ?: return
                    val state: DeviceSessionState?
                    synchronized(lock) {
                        state = deviceStates.remove(device)
                    }
                    state?.releaseAll()
                }
            })
        } catch (t: Throwable) {
            VCamLog.e("Failed to hook CameraDeviceImpl.close", t)
        }
    }

    private fun handleListSessionArg(
        args: Array<Any?>,
        index: Int,
        list: List<*>,
        state: DeviceSessionState,
        sink: Surface,
        methodName: String
    ) {
        val isOutputConfigList = list.any { it is OutputConfiguration } ||
            methodName.contains("OutputConfiguration", ignoreCase = true) ||
            methodName.contains("ByConfigurations", ignoreCase = true) ||
            methodName == "createCustomCaptureSession"

        if (isOutputConfigList) {
            val ocs = list.filterIsInstance<OutputConfiguration>()
            val realSurfaces = extractSurfacesFromOutputConfigs(ocs)
            state.onSessionStarted(realSurfaces)
            args[index] = listOf(OutputConfiguration(sink))
            VCamLog.i("Hijacked $methodName(OutputConfigs) cam=${state.cameraInfo.cameraId} realSurfaces=${realSurfaces.size}")
        } else {
            val realSurfaces = list.filterIsInstance<Surface>()
            state.onSessionStarted(realSurfaces)
            args[index] = listOf(sink)
            VCamLog.i("Hijacked $methodName(Surfaces) cam=${state.cameraInfo.cameraId} realSurfaces=${realSurfaces.size}")
        }
    }

    private fun extractSurfacesFromOutputConfigs(configs: List<OutputConfiguration>): List<Surface> {
        val result = ArrayList<Surface>()
        for (oc in configs) {
            try {
                val surfaces = oc.surfaces
                if (surfaces.isNotEmpty()) {
                    result.addAll(surfaces)
                } else {
                    oc.surface?.let { result.add(it) }
                }
            } catch (_: Throwable) {
                try {
                    oc.surface?.let { result.add(it) }
                } catch (_: Throwable) {
                }
            }
            synchronized(lock) {
                deferredOcSurfaces[oc]?.let { result.addAll(it) }
            }
        }
        return result
    }

    private fun hookCameraCaptureSessionImpl(classLoader: ClassLoader) {
        val sessionClassNames = listOf(
            "android.hardware.camera2.impl.CameraCaptureSessionImpl",
            "android.hardware.camera2.impl.CameraConstrainedHighSpeedCaptureSessionImpl"
        )

        val repeatingMethods = listOf(
            "setRepeatingRequest",
            "setSingleRepeatingRequest",
            "setRepeatingBurst",
            "setRepeatingBurstRequests"
        )

        val captureMethods = listOf(
            "capture",
            "captureSingleRequest",
            "captureBurst",
            "captureBurstRequests"
        )

        for (className in sessionClassNames) {
            val cls = try {
                XposedHelpers.findClass(className, classLoader)
            } catch (_: Throwable) {
                continue
            }

            // Repeating requests
            val repeatingHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!enterDepth(repeatingHookDepth, param)) return
                    val session = param.thisObject as? CameraCaptureSession ?: return
                    val state = findDeviceState(session) ?: return
                    val requests = extractRequests(param.args.firstOrNull())
                    if (!state.virtualActive) {
                        val dummy = state.dummySurface
                        if (dummy != null) {
                            for (req in requests) restoreRequestRealTargetsIfDummy(req, dummy)
                        }
                        return
                    }

                    val realTargets = newIdentitySurfaceSet()
                    val sink = state.ensureDummySurface()
                    for (req in requests) {
                        if (sink != null) ensureRequestTargetsDummy(req, sink)
                        synchronized(lock) {
                            requestRealTargets[req]?.let { realTargets.addAll(it) }
                        }
                    }

                    if (realTargets.isEmpty()) {
                        realTargets.addAll(state.snapshotNonJpegSurfaces())
                    }
                    state.setRepeatingSurfaces(realTargets)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitDepth(repeatingHookDepth, param)
                }
            }
            for (m in repeatingMethods) {
                try {
                    XposedBridge.hookAllMethods(cls, m, repeatingHook)
                } catch (_: Throwable) {
                }
            }

            // Single still captures
            val captureHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!enterDepth(captureHookDepth, param)) return
                    val session = param.thisObject as? CameraCaptureSession ?: return
                    val state = findDeviceState(session) ?: return
                    val requests = extractRequests(param.args.firstOrNull())
                    if (!state.virtualActive) {
                        val dummy = state.dummySurface
                        if (dummy != null) {
                            for (req in requests) restoreRequestRealTargetsIfDummy(req, dummy)
                        }
                        return
                    }

                    val sink = state.ensureDummySurface()
                    val pendingList = ArrayList<PendingCapture>()
                    for (req in requests) {
                        if (sink != null) ensureRequestTargetsDummy(req, sink)
                        val targets = newIdentitySurfaceSet()
                        synchronized(lock) {
                            requestRealTargets[req]?.let { targets.addAll(it) }
                        }
                        val jpegOrientation = try {
                            req.get(CaptureRequest.JPEG_ORIENTATION)
                        } catch (_: Throwable) {
                            null
                        }
                        if (targets.isNotEmpty()) {
                            pendingList.add(PendingCapture(req, targets, jpegOrientation))
                        }
                    }

                    if (pendingList.isEmpty()) return

                    val args = param.args
                    val cbIndex = if (args.size >= 3 && args[1] is Executor) 2 else 1
                    if (cbIndex < args.size) {
                        val origCb = args[cbIndex] as? CameraCaptureSession.CaptureCallback
                        args[cbIndex] = VirtualCaptureCallback(origCb, state, pendingList)
                        if (cbIndex == 1 && origCb == null && args.size >= 3 && args[2] == null) {
                            args[2] = dummyDrainHandler
                        }
                        state.scheduleCaptureFallback(pendingList, delayMs = 600L)
                    } else {
                        for (entry in pendingList) {
                            if (entry.delivered.compareAndSet(false, true)) {
                                state.pushSingleCapture(
                                    entry.targets,
                                    entry.jpegOrientation,
                                    SystemClock.elapsedRealtimeNanos(),
                                    delayMs = 35L
                                )
                            }
                        }
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitDepth(captureHookDepth, param)
                }
            }
            for (m in captureMethods) {
                try {
                    XposedBridge.hookAllMethods(cls, m, captureHook)
                } catch (_: Throwable) {
                }
            }

            // Deferred surfaces (CameraX PreviewView)
            try {
                XposedBridge.hookAllMethods(cls, "finalizeOutputConfigurations", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        val state = findDeviceState(session) ?: return
                        if (!state.virtualActive) return

                        val ocs = (param.args.firstOrNull() as? List<*>)
                            ?.filterIsInstance<OutputConfiguration>()
                            .orEmpty()
                        val surfaces = extractSurfacesFromOutputConfigs(ocs)
                        state.addDeferredSurfaces(surfaces)
                        VCamLog.i("Intercepted finalizeOutputConfigurations: added ${surfaces.size} deferred surface(s)")
                        param.result = null
                    }
                })
            } catch (_: Throwable) {
            }

            // Shared surface updates (CameraX / MIUI dynamic surfaces, incl. Android 16/17 plural overload)
            try {
                XposedBridge.hookAllMethods(cls, "updateOutputConfiguration", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        val state = findDeviceState(session) ?: return
                        if (!state.virtualActive) return

                        val oc = param.args.firstOrNull() as? OutputConfiguration
                        if (oc != null) {
                            val surfaces = extractSurfacesFromOutputConfigs(listOf(oc))
                            state.addDeferredSurfaces(surfaces)
                        }
                        param.result = null
                    }
                })
            } catch (_: Throwable) {
            }
            try {
                XposedBridge.hookAllMethods(cls, "updateOutputConfigurations", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        val state = findDeviceState(session) ?: return
                        if (!state.virtualActive) return

                        val ocs = (param.args.firstOrNull() as? List<*>)
                            ?.filterIsInstance<OutputConfiguration>()
                            .orEmpty()
                        if (ocs.isNotEmpty()) {
                            val surfaces = extractSurfacesFromOutputConfigs(ocs)
                            state.addDeferredSurfaces(surfaces)
                        }
                        param.result = null
                    }
                })
            } catch (_: Throwable) {
            }

            // Surface pre-allocation prepare() — prevents "Surface was not part of this session" crash
            try {
                XposedBridge.hookAllMethods(cls, "prepare", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        val state = findDeviceState(session) ?: return
                        if (!state.virtualActive) return

                        val surface = param.args.firstOrNull() as? Surface
                        if (surface != null) {
                            state.recordRealSurface(surface)
                            notifySurfacePrepared(session, surface)
                        }
                        param.result = null
                    }
                })
            } catch (_: Throwable) {
            }

            try {
                XposedBridge.hookAllMethods(cls, "stopRepeating", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        findDeviceState(session)?.pauseRepeating()
                    }
                })
            } catch (_: Throwable) {
            }

            try {
                XposedBridge.hookAllMethods(cls, "close", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? CameraCaptureSession ?: return
                        findDeviceState(session)?.pauseRepeating()
                    }
                })
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifySurfacePrepared(session: CameraCaptureSession, surface: Surface) {
        try {
            val cb = XposedHelpers.getObjectField(session, "mStateCallback") as? CameraCaptureSession.StateCallback
                ?: return
            val exec = try {
                XposedHelpers.getObjectField(session, "mStateExecutor") as? Executor
            } catch (_: Throwable) {
                null
            }
            if (exec != null) {
                exec.execute {
                    try {
                        cb.onSurfacePrepared(session, surface)
                    } catch (_: Throwable) {
                    }
                }
            } else {
                cb.onSurfacePrepared(session, surface)
            }
        } catch (_: Throwable) {
        }
    }

    private fun extractRequests(arg: Any?): List<CaptureRequest> {
        return when (arg) {
            is CaptureRequest -> listOf(arg)
            is List<*> -> arg.filterIsInstance<CaptureRequest>()
            else -> emptyList()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun restoreRequestRealTargetsIfDummy(request: CaptureRequest, dummySurface: Surface) {
        try {
            val surfaceSet = XposedHelpers.getObjectField(request, "mSurfaceSet") as? MutableCollection<Surface>
                ?: return
            if (!surfaceSet.any { it === dummySurface }) return
            val realTargets = synchronized(lock) { requestRealTargets[request] }
            if (realTargets.isNullOrEmpty()) return
            surfaceSet.clear()
            surfaceSet.addAll(realTargets)
        } catch (_: Throwable) {
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun ensureRequestTargetsDummy(request: CaptureRequest, dummySurface: Surface) {
        try {
            val surfaceSet = XposedHelpers.getObjectField(request, "mSurfaceSet") as? MutableCollection<Surface>
                ?: return
            if (surfaceSet.size == 1 && surfaceSet.firstOrNull() === dummySurface) {
                return
            }
            val captured = newIdentitySurfaceSet()
            for (s in surfaceSet) {
                if (s !== dummySurface) captured.add(s)
            }
            surfaceSet.clear()
            surfaceSet.add(dummySurface)
            if (captured.isNotEmpty()) {
                synchronized(lock) {
                    val existing = requestRealTargets[request]
                    if (existing.isNullOrEmpty()) {
                        requestRealTargets[request] = captured
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun findDeviceState(session: CameraCaptureSession): DeviceSessionState? {
        val device = try {
            session.device
        } catch (_: Throwable) {
            null
        } ?: return null
        synchronized(lock) {
            return deviceStates[device]
        }
    }

    private fun getOrCreateDeviceState(device: CameraDevice): DeviceSessionState {
        synchronized(lock) {
            deviceStates[device]?.let { return it }
            val camId = try {
                device.id
            } catch (_: Throwable) {
                "0"
            }
            val info = cameraInfoById[camId] ?: if (camId == "1") {
                CameraInfo(
                    cameraId = camId,
                    sensorOrientation = 270,
                    lensFacing = CameraCharacteristics.LENS_FACING_FRONT
                )
            } else {
                CameraInfo(cameraId = camId)
            }
            val created = DeviceSessionState(info)
            deviceStates[device] = created
            return created
        }
    }

    private fun newIdentitySurfaceSet(): MutableSet<Surface> =
        Collections.newSetFromMap(IdentityHashMap())

    /**
     * Per-CameraDevice virtual camera state and drift-free background render pump.
     */
    private class DeviceSessionState(val cameraInfo: CameraInfo) {

        @Volatile
        var virtualActive: Boolean = false

        @Volatile
        var sessionConfigured: Boolean = false

        @Volatile
        var dummySurface: Surface? = null
            private set

        private var dummyReader: ImageReader? = null
        private val knownRealSurfaces = Collections.newSetFromMap(IdentityHashMap<Surface, Boolean>())
        private val repeatingSurfaces = Collections.newSetFromMap(IdentityHashMap<Surface, Boolean>())

        private var pumpThread: HandlerThread? = null
        private var pumpHandler: Handler? = null
        private var eglRenderer: EglSurfaceRenderer? = null
        private val frameCache = VirtualFrameCache()
        private val imageWriters = IdentityHashMap<Surface, ImageWriter>()
        private val failedWriters = IdentityHashMap<Surface, Boolean>()
        private val videoEncoderCache = IdentityHashMap<Surface, Boolean>()
        private val probedSurfaceMeta = IdentityHashMap<Surface, ImageReaderMeta>()
        private val probedNonReaderSurfaces = IdentityHashMap<Surface, Boolean>()
        private val lastLoggedReaderSpec = IdentityHashMap<Surface, String>()

        @Volatile
        private var pumpRunning = false

        @Volatile
        private var released = false

        private val pumpRunnable = object : Runnable {
            override fun run() {
                if (!pumpRunning || released || !virtualActive) return
                val tickStartMs = SystemClock.uptimeMillis()
                val config = HookConfigReader.getConfig(forceReload = false)
                val bitmap = HookConfigReader.getSourceBitmap(config)
                if (bitmap != null) {
                    val targets: List<Surface> = synchronized(repeatingSurfaces) {
                        repeatingSurfaces.toList()
                    }
                    for (surface in targets) {
                        if (!pumpRunning || released) break
                        renderRepeatingTarget(surface, bitmap, config)
                    }
                }
                val intervalMs = VideoFrameSource.intervalMs(config.videoRevision, config.fps)
                val elapsedMs = SystemClock.uptimeMillis() - tickStartMs
                val nextDelayMs = (intervalMs - elapsedMs).coerceAtLeast(8L)
                pumpHandler?.postDelayed(this, nextDelayMs)
            }
        }

        fun evaluateVirtualActive(forceReload: Boolean): Boolean {
            if (released) return false
            val config = HookConfigReader.getConfig(forceReload)
            val active = config.enabled &&
                config.hasPhoto &&
                config.lensFilter.matchesLensFacing(cameraInfo.lensFacing) &&
                HookConfigReader.getSourceBitmap(config) != null
            virtualActive = active
            return active
        }

        @Synchronized
        fun ensureDummySurface(): Surface? {
            if (released) return null
            dummySurface?.takeIf { it.isValid }?.let { return it }

            return try {
                val reader = ImageReaderTracker.runAsInternal {
                    ImageReader.newInstance(
                        cameraInfo.dummyWidth,
                        cameraInfo.dummyHeight,
                        ImageFormat.YUV_420_888,
                        3
                    )
                }
                reader.setOnImageAvailableListener({ r ->
                    try {
                        r.acquireLatestImage()?.close()
                    } catch (_: Throwable) {
                    }
                }, dummyDrainHandler)
                dummyReader = reader
                dummySurface = reader.surface
                dummySurface
            } catch (t: Throwable) {
                VCamLog.e("Failed to create dummy drain ImageReader", t)
                null
            }
        }

        fun recordRealSurface(surface: Surface) {
            if (surface === dummySurface) return
            synchronized(knownRealSurfaces) {
                knownRealSurfaces.add(surface)
            }
        }

        private fun resolveSurfaceMeta(surface: Surface): ImageReaderMeta? {
            ImageReaderTracker.getMeta(surface)?.let { return it }
            synchronized(probedSurfaceMeta) {
                probedSurfaceMeta[surface]?.let { return it }
                if (probedNonReaderSurfaces.containsKey(surface)) return null
            }
            // Never misclassify tracked SurfaceView, TextureView, SurfaceTexture, or MediaCodec/MediaRecorder
            // surfaces as untracked RGBA_8888 ImageReaders (which would bypass EGL preview orientation).
            if (SurfaceOriginTracker.isKnownDisplayOrEncoder(surface) ||
                SurfaceInspector.isPreviewSurface(surface) ||
                SurfaceInspector.isHwVideoEncoder(surface)
            ) {
                synchronized(probedSurfaceMeta) {
                    probedNonReaderSurfaces[surface] = true
                }
                return null
            }
            val nativeFmt = SurfaceInspector.getSurfaceFormat(surface)
            val isExplicitReaderFormat = nativeFmt != null && (
                nativeFmt == ImageFormat.YUV_420_888 ||
                    nativeFmt == ImageFormat.YV12 ||
                    nativeFmt == ImageFormat.NV21 ||
                    isStillOnlyFormat(nativeFmt)
                )
            val isCpuRgbaReader = nativeFmt != null &&
                (nativeFmt == PixelFormat.RGBA_8888 || nativeFmt == ImageFormat.FLEX_RGBA_8888) &&
                SurfaceInspector.hasCpuReadUsage(surface)

            if (isExplicitReaderFormat || isCpuRgbaReader) {
                val sz = SurfaceInspector.getDefaultBufferSize(surface)
                val synthesized = ImageReaderMeta(
                    width = sz?.first ?: 640,
                    height = sz?.second ?: 480,
                    format = nativeFmt!!,
                    maxImages = 2
                )
                synchronized(probedSurfaceMeta) {
                    probedSurfaceMeta[surface] = synthesized
                }
                VCamLog.i("Probed untracked reader Surface: ${synthesized.width}x${synthesized.height} fmt=0x${Integer.toHexString(nativeFmt)}")
                return synthesized
            }
            synchronized(probedSurfaceMeta) {
                probedNonReaderSurfaces[surface] = true
            }
            return null
        }

        fun snapshotNonJpegSurfaces(): List<Surface> {
            synchronized(knownRealSurfaces) {
                return knownRealSurfaces.filter { s ->
                    if (!s.isValid) return@filter false
                    val meta = resolveSurfaceMeta(s)
                    meta == null || !isStillOnlyFormat(meta.format)
                }
            }
        }

        fun onRealSessionStarted() {
            sessionConfigured = true
            virtualActive = false
            stopPumpOnly()
            synchronized(knownRealSurfaces) { knownRealSurfaces.clear() }
            synchronized(repeatingSurfaces) { repeatingSurfaces.clear() }
            synchronized(probedSurfaceMeta) {
                probedSurfaceMeta.clear()
                probedNonReaderSurfaces.clear()
            }
        }

        fun onSessionStarted(realSurfaces: List<Surface>) {
            sessionConfigured = true
            virtualActive = true
            stopPumpOnly()
            synchronized(probedSurfaceMeta) {
                probedSurfaceMeta.clear()
                probedNonReaderSurfaces.clear()
            }
            synchronized(knownRealSurfaces) {
                knownRealSurfaces.clear()
                for (s in realSurfaces) {
                    if (s !== dummySurface) knownRealSurfaces.add(s)
                }
            }
            val previewTargets = snapshotNonJpegSurfaces()
            if (previewTargets.isNotEmpty()) {
                setRepeatingSurfaces(previewTargets)
            }
        }

        fun addDeferredSurfaces(surfaces: List<Surface>) {
            if (surfaces.isEmpty()) return
            synchronized(knownRealSurfaces) {
                for (s in surfaces) {
                    if (s !== dummySurface) knownRealSurfaces.add(s)
                }
            }
            val nonJpeg = surfaces.filter { s ->
                val meta = resolveSurfaceMeta(s)
                meta == null || !isStillOnlyFormat(meta.format)
            }
            if (nonJpeg.isNotEmpty()) {
                synchronized(repeatingSurfaces) {
                    repeatingSurfaces.addAll(nonJpeg)
                }
                ensurePumpRunning()
            }
        }

        fun setRepeatingSurfaces(targets: Collection<Surface>) {
            val filtered = targets.filter { s ->
                if (s === dummySurface || !s.isValid) return@filter false
                val meta = resolveSurfaceMeta(s)
                meta == null || !isStillOnlyFormat(meta.format)
            }
            synchronized(repeatingSurfaces) {
                repeatingSurfaces.clear()
                repeatingSurfaces.addAll(filtered)
            }
            if (filtered.isNotEmpty()) {
                ensurePumpRunning()
            }
        }

        fun pushSingleCapture(
            targets: Collection<Surface>,
            jpegOrientation: Int?,
            timestampNs: Long,
            delayMs: Long = 0L
        ) {
            val list = targets.filter { it !== dummySurface && it.isValid }
            if (list.isEmpty()) return
            ensurePumpThread()
            val task = Runnable {
                if (released || !virtualActive) return@Runnable
                val config = HookConfigReader.getConfig(forceReload = true)
                val bitmap = HookConfigReader.getSourceBitmap(config) ?: return@Runnable
                for (surface in list) {
                    renderSingleCaptureTarget(surface, bitmap, config, jpegOrientation, timestampNs)
                }
            }
            if (delayMs > 0L) {
                pumpHandler?.postDelayed(task, delayMs)
            } else {
                // Prioritize still photo shutter delivery ahead of repeating preview ticks
                pumpHandler?.postAtFrontOfQueue(task)
            }
        }

        fun scheduleCaptureFallback(pending: List<PendingCapture>, delayMs: Long) {
            ensurePumpThread()
            pumpHandler?.postDelayed({
                if (released || !virtualActive) return@postDelayed
                for (entry in pending) {
                    if (entry.delivered.compareAndSet(false, true)) {
                        val startedTs = entry.startedTimestamp.get()
                        val ts = if (startedTs > 0L) startedTs else SystemClock.elapsedRealtimeNanos()
                        VCamLog.d("Still capture fallback timer triggered (ts=$ts)")
                        pushSingleCapture(entry.targets, entry.jpegOrientation, ts, delayMs = 0L)
                    }
                }
            }, delayMs)
        }

        @Synchronized
        private fun ensurePumpThread() {
            if (released) return
            if (pumpThread == null) {
                val thread = HandlerThread(
                    "MirageCam-Pump-${cameraInfo.cameraId}",
                    Process.THREAD_PRIORITY_DISPLAY
                ).apply { start() }
                pumpThread = thread
                pumpHandler = Handler(thread.looper)
            }
        }

        @Synchronized
        private fun ensurePumpRunning() {
            if (released) return
            ensurePumpThread()
            if (!pumpRunning) {
                pumpRunning = true
                pumpHandler?.removeCallbacks(pumpRunnable)
                pumpHandler?.post(pumpRunnable)
            }
        }

        fun pauseRepeating() {
            pumpRunning = false
            pumpHandler?.removeCallbacks(pumpRunnable)
        }

        fun stopPumpOnly() {
            pumpRunning = false
            val h = pumpHandler
            if (h != null) {
                h.removeCallbacksAndMessages(null)
                h.post {
                    closeAllRenderResourcesOnPumpThread()
                }
            }
        }

        fun releaseAll() {
            released = true
            virtualActive = false
            sessionConfigured = false
            pumpRunning = false
            val h = pumpHandler
            val t = pumpThread
            pumpHandler = null
            pumpThread = null
            if (h != null && t != null) {
                h.removeCallbacksAndMessages(null)
                h.post {
                    closeAllRenderResourcesOnPumpThread()
                    t.quitSafely()
                }
            }
            synchronized(this) {
                try {
                    dummyReader?.close()
                } catch (_: Throwable) {
                }
                dummyReader = null
                dummySurface = null
            }
            synchronized(knownRealSurfaces) { knownRealSurfaces.clear() }
            synchronized(repeatingSurfaces) { repeatingSurfaces.clear() }
            synchronized(probedSurfaceMeta) {
                probedSurfaceMeta.clear()
                probedNonReaderSurfaces.clear()
            }
        }

        private fun closeAllRenderResourcesOnPumpThread() {
            for (writer in imageWriters.values) {
                try {
                    writer.close()
                } catch (_: Throwable) {
                }
            }
            imageWriters.clear()
            failedWriters.clear()
            videoEncoderCache.clear()
            lastLoggedReaderSpec.clear()
            try {
                eglRenderer?.releaseAll()
            } catch (_: Throwable) {
            }
            eglRenderer = null
            frameCache.clear()
        }

        private fun isFrontCamera(): Boolean = cameraInfo.lensFacing == CameraCharacteristics.LENS_FACING_FRONT

        private fun renderRepeatingTarget(
            surface: Surface,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            timestampNs: Long = SystemClock.elapsedRealtimeNanos()
        ) {
            if (!surface.isValid) return
            val meta = resolveSurfaceMeta(surface)
            val mirrorFront = config.autoMirrorFront && isFrontCamera()

            if (meta != null && meta.format != ImageFormat.PRIVATE) {
                when {
                    meta.format == ImageFormat.YUV_420_888 ||
                        meta.format == ImageFormat.YV12 ||
                        meta.format == ImageFormat.NV21 -> {
                        val extraRot = if (config.autoSensorOrientation) {
                            FrameTransform.sensorPreRotation(cameraInfo.sensorOrientation)
                        } else 0
                        pushYuvToImageReaderSurface(surface, meta, sourceBitmap, config, extraRot, mirrorFront, timestampNs)
                    }
                    meta.format == PixelFormat.RGBA_8888 || meta.format == ImageFormat.FLEX_RGBA_8888 -> {
                        val extraRot = if (config.autoSensorOrientation) {
                            FrameTransform.sensorPreRotation(cameraInfo.sensorOrientation)
                        } else 0
                        pushRgbaToImageReaderSurface(surface, meta, sourceBitmap, config, extraRot, mirrorFront, timestampNs)
                    }
                    isStillOnlyFormat(meta.format) -> {
                        // Do not spam JPEG/HEIC still readers on repeating loop
                    }
                    else -> {
                        renderDisplaySurface(surface, sourceBitmap, config, mirrorFront)
                    }
                }
            } else {
                renderDisplaySurface(surface, sourceBitmap, config, mirrorFront)
            }
        }

        private fun renderSingleCaptureTarget(
            surface: Surface,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            jpegOrientation: Int?,
            timestampNs: Long
        ) {
            if (!surface.isValid) return
            val meta = resolveSurfaceMeta(surface)
            val mirrorFront = config.autoMirrorFront && isFrontCamera()

            if (meta != null && isJpegFormat(meta.format)) {
                pushJpegToImageReaderSurface(surface, meta, sourceBitmap, config, jpegOrientation, mirrorFront, timestampNs)
            } else {
                renderRepeatingTarget(surface, sourceBitmap, config, timestampNs)
            }
        }

        private fun isDeviceLandscape(): Boolean {
            return try {
                Resources.getSystem()?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
            } catch (_: Throwable) {
                false
            }
        }

        private fun renderDisplaySurface(
            surface: Surface,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            mirrorFront: Boolean
        ) {
            val renderer = eglRenderer ?: EglSurfaceRenderer().also { eglRenderer = it }
            val tracked = SurfaceOriginTracker.inspectDisplayGeometry(surface)
            val effectiveKind = when {
                tracked.kind == SurfaceKind.VIDEO_ENCODER -> SurfaceKind.VIDEO_ENCODER
                tracked.kind == SurfaceKind.UNKNOWN && videoEncoderCache.getOrPut(surface) {
                    SurfaceInspector.isHwVideoEncoder(surface)
                } -> SurfaceKind.VIDEO_ENCODER
                else -> tracked.kind
            }
            val plan = DisplayOrientationResolver.resolve(
                surfaceKind = effectiveKind,
                sensorOrientation = cameraInfo.sensorOrientation,
                viewWidth = tracked.viewWidth,
                viewHeight = tracked.viewHeight,
                viewTransformRotationDeg = tracked.viewTransformRotationDeg,
                isDeviceLandscape = isDeviceLandscape(),
                config = config
            )
            val debugMeta = "kind=$effectiveKind,cam=${cameraInfo.cameraId},sensorOri=${cameraInfo.sensorOrientation}," +
                "view=${tracked.viewWidth.toInt()}x${tracked.viewHeight.toInt()},vRot=${tracked.viewTransformRotationDeg}," +
                "prevRot=${config.previewSensorRotation},autoAsp=${config.autoPreviewAspect}"

            renderer.renderFrame(
                surface = surface,
                sourceBitmap = sourceBitmap,
                config = config,
                frameCache = frameCache,
                extraRotationDegrees = plan.extraRotationDegrees,
                extraMirrorH = mirrorFront,
                swapDisplayAspect = plan.swapDisplayAspect,
                debugMeta = debugMeta
            )
        }

        private fun getOrCreateImageWriter(surface: Surface, meta: ImageReaderMeta): ImageWriter? {
            if (failedWriters.containsKey(surface)) return null
            imageWriters[surface]?.let { return it }

            val maxImgs = meta.maxImages.coerceIn(1, 3)
            val isJpegBlob = isJpegFormat(meta.format)
            val writer = if (isJpegBlob) {
                createJpegBlobImageWriter(surface, meta, maxImgs)
            } else {
                createNonBlobImageWriter(surface, meta, maxImgs)
            }
            if (writer != null) {
                imageWriters[surface] = writer
                val writerDims = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "${writer.width}x${writer.height}"
                } else {
                    "${meta.width}x${meta.height}"
                }
                VCamLog.i(
                    "Attached ImageWriter $writerDims " +
                        "(reader=${meta.width}x${meta.height} fmt=0x${Integer.toHexString(meta.format)})"
                )
            }
            return writer
        }

        private fun createNonBlobImageWriter(
            surface: Surface,
            meta: ImageReaderMeta,
            maxImgs: Int
        ): ImageWriter? {
            try {
                return ImageWriter.newInstance(surface, maxImgs)
            } catch (_: Throwable) {
            }
            try {
                return ImageWriter.newInstance(surface, maxImgs, meta.format)
            } catch (_: Throwable) {
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    return ImageWriter.Builder(surface)
                        .setMaxImages(maxImgs)
                        .setImageFormat(meta.format)
                        .setWidthAndHeight(meta.width, meta.height)
                        .build()
                } catch (_: Throwable) {
                }
                try {
                    return ImageWriter.Builder(surface)
                        .setMaxImages(maxImgs)
                        .setImageFormat(meta.format)
                        .setWidthAndHeight(meta.width, meta.height)
                        .setUsage(HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                        .build()
                } catch (t: Throwable) {
                    VCamLog.e(
                        "Failed to create ImageWriter for ${meta.width}x${meta.height} fmt=0x${Integer.toHexString(meta.format)}",
                        t
                    )
                }
            }
            failedWriters[surface] = true
            return null
        }

        /**
         * HAL_PIXEL_FORMAT_BLOB (JPEG / JPEG_R) requires a 1D buffer with height == 1 and
         * width == buffer capacity in bytes; inheriting ImageReader's 2D pixel dimensions triggers
         * a native SIGABRT ("BLOB format buffer should have height value 1") in getPlanes().
         *
         * On API 33+, uses ImageWriter.Builder with DeviceProfile-tuned BLOB sizes (starting at 2 MB
         * for POCO M5s/X5 RAM efficiency) and CPU_WRITE_OFTEN usage fallback for strict Gralloc4.
         * On API 31-32 (Android 12), returns null so pushJpegToImageReaderSurface uses the safe
         * 1D shadow ImageReader pipeline instead.
         */
        private fun createJpegBlobImageWriter(
            surface: Surface,
            meta: ImageReaderMeta,
            maxImgs: Int
        ): ImageWriter? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                return null
            }

            val candidateFormats = if (meta.format == FORMAT_JPEG_R && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                intArrayOf(FORMAT_JPEG_R, ImageFormat.JPEG)
            } else {
                intArrayOf(ImageFormat.JPEG)
            }
            val candidateSizes = DeviceProfile.current.jpegBlobCandidateSizes
            var lastError: Throwable? = null

            for (fmt in candidateFormats) {
                for (blobBytes in candidateSizes) {
                    try {
                        return ImageWriter.Builder(surface)
                            .setMaxImages(maxImgs)
                            .setImageFormat(fmt)
                            .setWidthAndHeight(blobBytes, 1)
                            .build()
                    } catch (t: Throwable) {
                        lastError = t
                    }
                    try {
                        return ImageWriter.Builder(surface)
                            .setMaxImages(maxImgs)
                            .setImageFormat(fmt)
                            .setWidthAndHeight(blobBytes, 1)
                            .setUsage(HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                            .build()
                    } catch (t: Throwable) {
                        lastError = t
                    }
                }
            }
            VCamLog.d(
                "Direct JPEG BLOB ImageWriter unavailable for ${meta.width}x${meta.height} " +
                    "fmt=0x${Integer.toHexString(meta.format)}: ${lastError?.message}"
            )
            failedWriters[surface] = true
            return null
        }

        private fun pushYuvToImageReaderSurface(
            surface: Surface,
            meta: ImageReaderMeta,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            extraRot: Int,
            mirrorFront: Boolean,
            timestampNs: Long
        ) {
            val writer = getOrCreateImageWriter(surface, meta) ?: return
            val image = try {
                writer.dequeueInputImage()
            } catch (_: IllegalStateException) {
                return
            } catch (t: Throwable) {
                VCamLog.d("YUV dequeueInputImage error: ${t.message}")
                dropImageWriter(surface)
                return
            }

            try {
                val spec = "YUV:${image.width}x${image.height}:rot=$extraRot:sensor=${cameraInfo.sensorOrientation}:auto=${config.autoSensorOrientation}"
                if (lastLoggedReaderSpec[surface] != spec) {
                    lastLoggedReaderSpec[surface] = spec
                    VCamLog.i("ImageWriter render spec: $spec")
                }
                val planes = frameCache.getYuvPlanes(
                    source = sourceBitmap,
                    width = image.width,
                    height = image.height,
                    config = config,
                    extraRotationDegrees = extraRot,
                    extraMirrorH = mirrorFront
                )
                YuvConverter.writeYuvPlanesToImage(planes, image)
                image.timestamp = timestampNs
                writer.queueInputImage(image)
            } catch (t: Throwable) {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
                VCamLog.d("YUV queueInputImage error: ${t.message}")
            }
        }

        private fun pushRgbaToImageReaderSurface(
            surface: Surface,
            meta: ImageReaderMeta,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            extraRot: Int,
            mirrorFront: Boolean,
            timestampNs: Long
        ) {
            val writer = getOrCreateImageWriter(surface, meta) ?: return
            val image = try {
                writer.dequeueInputImage()
            } catch (_: IllegalStateException) {
                return
            } catch (t: Throwable) {
                VCamLog.d("RGBA dequeueInputImage error: ${t.message}")
                dropImageWriter(surface)
                return
            }

            try {
                val spec = "RGBA:${image.width}x${image.height}:rot=$extraRot:sensor=${cameraInfo.sensorOrientation}:auto=${config.autoSensorOrientation}"
                if (lastLoggedReaderSpec[surface] != spec) {
                    lastLoggedReaderSpec[surface] = spec
                    VCamLog.i("ImageWriter render spec: $spec")
                }
                val (_, bmp) = frameCache.getBitmap(
                    source = sourceBitmap,
                    width = image.width,
                    height = image.height,
                    config = config,
                    extraRotationDegrees = extraRot,
                    extraMirrorH = mirrorFront
                )
                YuvConverter.writeBitmapRgbaToImage(bmp, image)
                image.timestamp = timestampNs
                writer.queueInputImage(image)
            } catch (t: Throwable) {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
                VCamLog.d("RGBA queueInputImage error: ${t.message}")
            }
        }

        private fun pushJpegToImageReaderSurface(
            surface: Surface,
            meta: ImageReaderMeta,
            sourceBitmap: Bitmap,
            config: VCamConfig,
            jpegOrientation: Int?,
            mirrorFront: Boolean,
            timestampNs: Long
        ) {
            // Compute logical upright dimensions capped by DeviceProfile (2048px M5s / 2560px X5)
            // so 48MP/64MP sensors never trigger 50 MB upscaled bitmaps or slow shutter pauses.
            val maxEdge = DeviceProfile.current.maxJpegEdgePx
            val normJpegRot = (((jpegOrientation ?: 0) % 360) + 360) % 360
            val swapDims = (normJpegRot == 90 || normJpegRot == 270)
            val rawW = if (swapDims) meta.height else meta.width
            val rawH = if (swapDims) meta.width else meta.height
            val longest = max(rawW, rawH).coerceAtLeast(2)
            val scale = if (longest > maxEdge) maxEdge.toFloat() / longest.toFloat() else 1f
            val outW = ((rawW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            val outH = ((rawH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)

            val writer = getOrCreateImageWriter(surface, meta)
            if (writer == null) {
                val jpegBytes = frameCache.getJpeg(
                    source = sourceBitmap,
                    width = outW,
                    height = outH,
                    config = config,
                    extraRotationDegrees = 0,
                    extraMirrorH = mirrorFront,
                    maxBytes = 2 * 1024 * 1024 - JPEG_BLOB_TRAILER_SIZE
                )
                if (!ImageReaderTracker.deliverShadowJpegImage(surface, jpegBytes, outW, outH, timestampNs)) {
                    VCamLog.e("JPEG delivery failed: neither direct ImageWriter nor shadow ImageReader available")
                }
                return
            }

            val image = try {
                writer.dequeueInputImage()
            } catch (t: Throwable) {
                VCamLog.e("JPEG dequeueInputImage failed; trying shadow fallback", t)
                dropImageWriter(surface)
                val jpegBytes = frameCache.getJpeg(
                    source = sourceBitmap,
                    width = outW,
                    height = outH,
                    config = config,
                    extraRotationDegrees = 0,
                    extraMirrorH = mirrorFront,
                    maxBytes = 2 * 1024 * 1024 - JPEG_BLOB_TRAILER_SIZE
                )
                ImageReaderTracker.deliverShadowJpegImage(surface, jpegBytes, outW, outH, timestampNs)
                return
            }

            try {
                if (image.height != 1) {
                    VCamLog.d(
                        "JPEG ImageWriter dequeued ${image.width}x${image.height} (expected height=1); switching to shadow 1D JPEG pipe"
                    )
                    image.close()
                    dropImageWriter(surface)
                    failedWriters[surface] = true
                    val jpegBytes = frameCache.getJpeg(
                        source = sourceBitmap,
                        width = outW,
                        height = outH,
                        config = config,
                        extraRotationDegrees = 0,
                        extraMirrorH = mirrorFront,
                        maxBytes = 2 * 1024 * 1024 - JPEG_BLOB_TRAILER_SIZE
                    )
                    ImageReaderTracker.deliverShadowJpegImage(surface, jpegBytes, outW, outH, timestampNs)
                    return
                }
                val plane = image.planes.firstOrNull()
                if (plane == null) {
                    image.close()
                    return
                }
                val buf = plane.buffer
                val blobTotalSize = minOf(image.width, buf.capacity())
                val writeTrailer = meta.format == ImageFormat.JPEG && blobTotalSize > JPEG_BLOB_TRAILER_SIZE
                val maxPayload = if (writeTrailer) {
                    blobTotalSize - JPEG_BLOB_TRAILER_SIZE
                } else {
                    blobTotalSize
                }.coerceAtLeast(1024)

                val jpegBytes = frameCache.getJpeg(
                    source = sourceBitmap,
                    width = outW,
                    height = outH,
                    config = config,
                    extraRotationDegrees = 0,
                    extraMirrorH = mirrorFront,
                    maxBytes = maxPayload
                )

                buf.clear()
                val toWrite = minOf(jpegBytes.size, maxPayload)
                buf.put(jpegBytes, 0, toWrite)
                if (writeTrailer) {
                    val trailerOffset = blobTotalSize - JPEG_BLOB_TRAILER_SIZE
                    buf.order(ByteOrder.LITTLE_ENDIAN)
                    buf.putShort(trailerOffset, CAMERA3_JPEG_BLOB_ID.toShort())
                    buf.putShort(trailerOffset + 2, 0)
                    buf.putInt(trailerOffset + 4, toWrite)
                }
                buf.rewind()
                image.timestamp = timestampNs
                writer.queueInputImage(image)
                VCamLog.i(
                    "Delivered virtual JPEG still capture ${outW}x${outH} " +
                        "(${toWrite / 1024} KB / blob=${blobTotalSize / 1024} KB, jpegOri=$jpegOrientation, ts=$timestampNs)"
                )
            } catch (t: Throwable) {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
                VCamLog.e("Failed to queue virtual JPEG image", t)
            }
        }

        private fun dropImageWriter(surface: Surface) {
            imageWriters.remove(surface)?.let {
                try {
                    it.close()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
