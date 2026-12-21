package com.miragecam.module.shared

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

enum class SurfaceKind {
    UNKNOWN,
    SURFACE_VIEW,
    TEXTURE_VIEW,
    SURFACE_TEXTURE,
    VIDEO_ENCODER
}

data class DisplayRenderPlan(
    val extraRotationDegrees: Int,
    val swapDisplayAspect: Boolean
)

/**
 * Pure, testable orientation and aspect-ratio decision engine shared by Camera2Hook and Camera1Hook.
 *
 * Determines the exact pre-rotation and logical aspect swap for a display or video-encoder Surface
 * from its tracked origin (SurfaceView, TextureView, raw SurfaceTexture, or MediaCodec/MediaRecorder),
 * view geometry/transform, camera sensor orientation, and user overrides.
 */
object DisplayOrientationResolver {

    /**
     * Extracts the clockwise quarter-turn rotation (0, 90, 180, 270) applied by a 3x3 Android
     * android.graphics.Matrix (row-major 9 floats) plus optional View.getRotation() degrees.
     *
     * Uses the transformed up-vector (0, -1) -> (-v[1], -v[4]) so horizontal mirroring (scaleX = -1)
     * does not invert or distort the detected rotation angle.
     */
    fun extractQuarterRotationDegrees(matrixValues: FloatArray?, viewRotationDegrees: Float = 0f): Int {
        var matrixDeg = 0f
        if (matrixValues != null && matrixValues.size >= 6) {
            val ux = -matrixValues[1] // -MSKEW_X
            val uy = -matrixValues[4] // -MSCALE_Y
            if (abs(ux) > 1e-4f || abs(uy) > 1e-4f) {
                // Up vector in Android screen space is (0, -1); clockwise angle from (0, -1) is atan2(ux, -uy).
                matrixDeg = Math.toDegrees(atan2(ux.toDouble(), (-uy).toDouble())).toFloat()
            }
        }
        val total = matrixDeg + viewRotationDegrees
        val snapped = ((total / 90f).roundToInt() * 90)
        return ((snapped % 360) + 360) % 360
    }

    /**
     * Computes [DisplayRenderPlan] for a Camera2 or Camera1 EGL/Canvas target surface.
     *
     * @param surfaceKind Tracked consumer origin of the target Surface.
     * @param sensorOrientation CameraCharacteristics.SENSOR_ORIENTATION (or Camera1 info.orientation).
     * @param displayOrientationOverride Camera1 setDisplayOrientation() angle in degrees, or -1 if unused.
     * @param viewWidth Effective visual width of the SurfaceView/TextureView on screen (<= 0 if unknown).
     * @param viewHeight Effective visual height of the SurfaceView/TextureView on screen (<= 0 if unknown).
     * @param viewTransformRotationDeg Quarter-turn CW rotation (0/90/180/270) applied by TextureView/View.
     * @param isDeviceLandscape Fallback device orientation when view dimensions are unavailable.
     * @param config Active MirageCam user configuration.
     */
    fun resolve(
        surfaceKind: SurfaceKind,
        sensorOrientation: Int,
        displayOrientationOverride: Int = -1,
        viewWidth: Float = 0f,
        viewHeight: Float = 0f,
        viewTransformRotationDeg: Int = 0,
        isDeviceLandscape: Boolean = false,
        config: VCamConfig
    ): DisplayRenderPlan {
        if (surfaceKind == SurfaceKind.VIDEO_ENCODER) {
            val rot = if (config.autoSensorOrientation) {
                FrameTransform.sensorPreRotation(sensorOrientation)
            } else {
                0
            }
            return DisplayRenderPlan(extraRotationDegrees = rot, swapDisplayAspect = false)
        }

        if (config.previewSensorRotation) {
            return DisplayRenderPlan(
                extraRotationDegrees = FrameTransform.sensorPreRotation(sensorOrientation),
                swapDisplayAspect = false
            )
        }

        val normViewRot = ((viewTransformRotationDeg % 360) + 360) % 360
        if (normViewRot == 90 || normViewRot == 270) {
            // The target app's TextureView/View explicitly rotates the buffer by 90/270 degrees.
            // Pre-rotate inversely so it lands upright without squashing.
            return DisplayRenderPlan(
                extraRotationDegrees = (360 - normViewRot) % 360,
                swapDisplayAspect = false
            )
        }

        val effectiveSensorOri = if (displayOrientationOverride >= 0) {
            ((displayOrientationOverride % 360) + 360) % 360
        } else {
            ((sensorOrientation % 360) + 360) % 360
        }
        val sensorSwapsAxes = effectiveSensorOri == 90 || effectiveSensorOri == 270

        val targetIsPortrait = if (viewWidth > 1f && viewHeight > 1f) {
            viewWidth < viewHeight
        } else {
            !isDeviceLandscape && sensorSwapsAxes
        }

        val extraRot = if (normViewRot == 180) 180 else 0
        val swapAspect = config.autoPreviewAspect && targetIsPortrait
        return DisplayRenderPlan(extraRotationDegrees = extraRot, swapDisplayAspect = swapAspect)
    }

    /**
     * Returns true if a SurfaceTexture 4x4 column-major transform matrix already contains
     * a 90- or 270-degree rotation (used to prevent double-rotation in HardwareVideoDecoder
     * when a vendor MediaCodec ignores MediaFormat.KEY_ROTATION = 0).
     */
    fun hasQuarterRotationInGlMatrix(matrix4x4: FloatArray): Boolean {
        if (matrix4x4.size < 16) return false
        val m00 = abs(matrix4x4[0])
        val m11 = abs(matrix4x4[5])
        val m01 = abs(matrix4x4[4])
        val m10 = abs(matrix4x4[1])
        return m00 < 0.05f && m11 < 0.05f && m01 > 0.5f && m10 > 0.5f
    }

    /**
     * Returns true if a SurfaceTexture 4x4 column-major transform matrix already contains
     * a 180-degree rotation (standard unrotated Y-flip has m00 > 0 and m11 < 0; 180-degree
     * rotation flips both signs to m00 < 0 and m11 > 0).
     */
    fun has180RotationInGlMatrix(matrix4x4: FloatArray): Boolean {
        if (matrix4x4.size < 16) return false
        return matrix4x4[0] < -0.5f && matrix4x4[5] > 0.5f && abs(matrix4x4[1]) < 0.05f && abs(matrix4x4[4]) < 0.05f
    }
}
