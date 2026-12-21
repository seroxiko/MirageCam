package com.miragecam.module.hook

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaRecorder
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import com.miragecam.module.shared.DisplayOrientationResolver
import com.miragecam.module.shared.SurfaceKind
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class TrackedDisplayGeometry(
    val kind: SurfaceKind,
    val viewWidth: Float = 0f,
    val viewHeight: Float = 0f,
    val viewTransformRotationDeg: Int = 0
)

/**
 * Tracks the public-API origin of target-app Surfaces (SurfaceView, TextureView, raw SurfaceTexture,
 * MediaCodec/MediaRecorder video encoders) across Android 12–17 without depending on hidden APIs.
 *
 * Uses IdentityWeakMap for all object keys so custom app implementations of SurfaceHolder or
 * SurfaceTextureListener with overridden equals()/hashCode() never collide or leak.
 */
object SurfaceOriginTracker {

    private val lock = Any()
    private val surfaceKindMap = IdentityWeakMap<Surface, SurfaceKind>()
    private val surfaceToTexture = IdentityWeakMap<Surface, WeakReference<SurfaceTexture>>()
    private val surfaceToSurfaceView = IdentityWeakMap<Surface, WeakReference<SurfaceView>>()
    private val holderToSurfaceView = IdentityWeakMap<SurfaceHolder, WeakReference<SurfaceView>>()
    private val textureToTextureView = IdentityWeakMap<SurfaceTexture, WeakReference<TextureView>>()
    private val listenerToTextureView = IdentityWeakMap<TextureView.SurfaceTextureListener, WeakReference<TextureView>>()
    private val textureViewMatrixMap = IdentityWeakMap<TextureView, FloatArray>()

    private val hookedHolderClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedTextureListenerClasses = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true

        hookSurfaceFromSurfaceTexture()
        hookTextureView()
        hookSurfaceView()
        hookVideoEncoders()
    }

    private fun hookSurfaceFromSurfaceTexture() {
        try {
            XposedBridge.hookAllConstructors(Surface::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val surface = param.thisObject as? Surface ?: return
                    val st = param.args.firstOrNull() as? SurfaceTexture ?: return
                    synchronized(lock) {
                        val isTextureView = textureToTextureView[st]?.get() != null
                        surfaceKindMap[surface] = if (isTextureView) {
                            SurfaceKind.TEXTURE_VIEW
                        } else {
                            SurfaceKind.SURFACE_TEXTURE
                        }
                        surfaceToTexture[surface] = WeakReference(st)
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.d("Surface(SurfaceTexture) hook skipped: ${t.message}")
        }
    }

    private fun hookTextureView() {
        try {
            XposedBridge.hookAllMethods(TextureView::class.java, "getSurfaceTexture", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val tv = param.thisObject as? TextureView ?: return
                    val st = param.result as? SurfaceTexture ?: return
                    linkTextureView(tv, st)
                }
            })
            XposedBridge.hookAllMethods(TextureView::class.java, "setSurfaceTexture", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val tv = param.thisObject as? TextureView ?: return
                    val st = param.args.firstOrNull() as? SurfaceTexture ?: return
                    linkTextureView(tv, st)
                }
            })
            XposedBridge.hookAllMethods(TextureView::class.java, "setSurfaceTextureListener", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val tv = param.thisObject as? TextureView ?: return
                    val listener = param.args.firstOrNull() as? TextureView.SurfaceTextureListener ?: return
                    synchronized(lock) {
                        listenerToTextureView[listener] = WeakReference(tv)
                    }
                    hookTextureListenerClass(listener.javaClass)
                }
            })
            XposedBridge.hookAllMethods(TextureView::class.java, "setTransform", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val tv = param.thisObject as? TextureView ?: return
                    val matrix = param.args.firstOrNull() as? Matrix
                    val values = FloatArray(9)
                    if (matrix != null) {
                        matrix.getValues(values)
                    } else {
                        values[0] = 1f
                        values[4] = 1f
                        values[8] = 1f
                    }
                    val st = try {
                        XposedHelpers.getObjectField(tv, "mSurface") as? SurfaceTexture
                    } catch (_: Throwable) {
                        null
                    }
                    synchronized(lock) {
                        textureViewMatrixMap[tv] = values
                        if (st != null) {
                            textureToTextureView[st] = WeakReference(tv)
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.d("TextureView hooks skipped: ${t.message}")
        }
    }

    private fun hookTextureListenerClass(cls: Class<*>) {
        if (!hookedTextureListenerClasses.add(cls.name)) return
        try {
            XposedBridge.hookAllMethods(cls, "onSurfaceTextureAvailable", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val listener = param.thisObject as? TextureView.SurfaceTextureListener ?: return
                    val st = param.args.firstOrNull() as? SurfaceTexture ?: return
                    val tv = synchronized(lock) { listenerToTextureView[listener]?.get() } ?: return
                    linkTextureView(tv, st)
                }
            })
        } catch (_: Throwable) {
        }
    }

    private fun linkTextureView(tv: TextureView, st: SurfaceTexture) {
        synchronized(lock) {
            textureToTextureView[st] = WeakReference(tv)
        }
    }

    private fun hookSurfaceView() {
        try {
            XposedBridge.hookAllMethods(SurfaceView::class.java, "getHolder", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val sv = param.thisObject as? SurfaceView ?: return
                    val holder = param.result as? SurfaceHolder ?: return
                    val firstSeen: Boolean
                    synchronized(lock) {
                        firstSeen = holderToSurfaceView[holder]?.get() !== sv
                        holderToSurfaceView[holder] = WeakReference(sv)
                    }
                    hookHolderClass(holder.javaClass)
                    if (firstSeen) {
                        try {
                            holder.surface?.let { s ->
                                synchronized(lock) {
                                    surfaceKindMap[s] = SurfaceKind.SURFACE_VIEW
                                    surfaceToSurfaceView[s] = WeakReference(sv)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            VCamLog.d("SurfaceView hook skipped: ${t.message}")
        }
    }

    private fun hookHolderClass(cls: Class<*>) {
        if (!hookedHolderClasses.add(cls.name)) return
        try {
            XposedBridge.hookAllMethods(cls, "getSurface", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val holder = param.thisObject as? SurfaceHolder ?: return
                    val surface = param.result as? Surface ?: return
                    synchronized(lock) {
                        val sv = holderToSurfaceView[holder]?.get()
                        if (sv != null) {
                            surfaceKindMap[surface] = SurfaceKind.SURFACE_VIEW
                            surfaceToSurfaceView[surface] = WeakReference(sv)
                        }
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    private fun hookVideoEncoders() {
        val encoderHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val surface = param.result as? Surface ?: return
                synchronized(lock) {
                    surfaceKindMap[surface] = SurfaceKind.VIDEO_ENCODER
                }
            }
        }
        try {
            XposedBridge.hookAllMethods(MediaCodec::class.java, "createInputSurface", encoderHook)
            XposedBridge.hookAllMethods(MediaCodec::class.java, "createPersistentInputSurface", encoderHook)
        } catch (t: Throwable) {
            VCamLog.d("MediaCodec input surface hook skipped: ${t.message}")
        }
        try {
            XposedBridge.hookAllMethods(MediaRecorder::class.java, "getSurface", encoderHook)
        } catch (t: Throwable) {
            VCamLog.d("MediaRecorder.getSurface hook skipped: ${t.message}")
        }
    }

    fun getKind(surface: Surface?): SurfaceKind {
        if (surface == null) return SurfaceKind.UNKNOWN
        synchronized(lock) {
            val direct = surfaceKindMap[surface]
            if (direct == SurfaceKind.SURFACE_TEXTURE) {
                val st = surfaceToTexture[surface]?.get()
                if (st != null && textureToTextureView[st]?.get() != null) {
                    surfaceKindMap[surface] = SurfaceKind.TEXTURE_VIEW
                    return SurfaceKind.TEXTURE_VIEW
                }
            }
            return direct ?: SurfaceKind.UNKNOWN
        }
    }

    fun isKnownDisplayOrEncoder(surface: Surface?): Boolean {
        return getKind(surface) != SurfaceKind.UNKNOWN
    }

    fun isVideoEncoder(surface: Surface?): Boolean {
        return getKind(surface) == SurfaceKind.VIDEO_ENCODER
    }

    fun inspectDisplayGeometry(surface: Surface): TrackedDisplayGeometry {
        var kind: SurfaceKind
        var sv: SurfaceView? = null
        var tv: TextureView? = null
        var matrixValues: FloatArray? = null

        synchronized(lock) {
            kind = surfaceKindMap[surface] ?: SurfaceKind.UNKNOWN
            sv = surfaceToSurfaceView[surface]?.get()
            val st = surfaceToTexture[surface]?.get()
            if (st != null) {
                tv = textureToTextureView[st]?.get()
                if (tv != null) {
                    kind = SurfaceKind.TEXTURE_VIEW
                    surfaceKindMap[surface] = kind
                    matrixValues = textureViewMatrixMap[tv]?.copyOf()
                }
            }
        }

        if (tv != null) {
            return try {
                val view = tv!!
                val scaleX = abs(view.scaleX).let { if (it > 0.01f) it else 1f }
                val scaleY = abs(view.scaleY).let { if (it > 0.01f) it else 1f }
                val effW = view.width * scaleX
                val effH = view.height * scaleY
                val rotDeg = DisplayOrientationResolver.extractQuarterRotationDegrees(matrixValues, view.rotation)
                TrackedDisplayGeometry(
                    kind = SurfaceKind.TEXTURE_VIEW,
                    viewWidth = effW,
                    viewHeight = effH,
                    viewTransformRotationDeg = rotDeg
                )
            } catch (_: Throwable) {
                TrackedDisplayGeometry(kind = SurfaceKind.TEXTURE_VIEW)
            }
        }

        if (sv != null) {
            return try {
                val view = sv!!
                val scaleX = abs(view.scaleX).let { if (it > 0.01f) it else 1f }
                val scaleY = abs(view.scaleY).let { if (it > 0.01f) it else 1f }
                val effW = view.width * scaleX
                val effH = view.height * scaleY
                val rotDeg = DisplayOrientationResolver.extractQuarterRotationDegrees(null, view.rotation)
                TrackedDisplayGeometry(
                    kind = SurfaceKind.SURFACE_VIEW,
                    viewWidth = effW,
                    viewHeight = effH,
                    viewTransformRotationDeg = rotDeg
                )
            } catch (_: Throwable) {
                TrackedDisplayGeometry(kind = SurfaceKind.SURFACE_VIEW)
            }
        }

        return TrackedDisplayGeometry(kind = kind)
    }
}
