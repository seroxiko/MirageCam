package com.miragecam.module.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayOrientationResolverTest {

    private val defaultConfig = VCamConfig(
        autoSensorOrientation = true,
        previewSensorRotation = false,
        autoPreviewAspect = true
    )

    @Test
    fun extractQuarterRotationHandlesIdentityAndQuarterTurns() {
        val identity = floatArrayOf(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f
        )
        assertEquals(0, DisplayOrientationResolver.extractQuarterRotationDegrees(identity))

        // 90 deg CW: x' = -y, y' = x
        val rot90 = floatArrayOf(
            0f, -1f, 1080f,
            1f, 0f, 0f,
            0f, 0f, 1f
        )
        assertEquals(90, DisplayOrientationResolver.extractQuarterRotationDegrees(rot90))

        // 180 deg: x' = -x, y' = -y
        val rot180 = floatArrayOf(
            -1f, 0f, 1080f,
            0f, -1f, 1920f,
            0f, 0f, 1f
        )
        assertEquals(180, DisplayOrientationResolver.extractQuarterRotationDegrees(rot180))

        // 270 deg CW (90 CCW): x' = y, y' = -x
        val rot270 = floatArrayOf(
            0f, 1f, 0f,
            -1f, 0f, 1920f,
            0f, 0f, 1f
        )
        assertEquals(270, DisplayOrientationResolver.extractQuarterRotationDegrees(rot270))
    }

    @Test
    fun extractQuarterRotationIgnoresHorizontalMirrorBeforeRotate() {
        // Front camera: horizontal mirror (-1, 1) followed by 90 deg CW -> (0, -1) still maps to (+1, 0)
        val mirroredRot90 = floatArrayOf(
            0f, -1f, 1080f,
            -1f, 0f, 1920f,
            0f, 0f, 1f
        )
        assertEquals(90, DisplayOrientationResolver.extractQuarterRotationDegrees(mirroredRot90))
    }

    @Test
    fun extractQuarterRotationCombinesViewRotation() {
        assertEquals(90, DisplayOrientationResolver.extractQuarterRotationDegrees(null, 90f))
        assertEquals(270, DisplayOrientationResolver.extractQuarterRotationDegrees(null, -90f))
    }

    @Test
    fun videoEncoderUsesSensorPreRotationAndNoAspectSwap() {
        val back = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.VIDEO_ENCODER,
            sensorOrientation = 90,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(270, false), back)

        val front = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.VIDEO_ENCODER,
            sensorOrientation = 270,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(90, false), front)

        val disabled = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.VIDEO_ENCODER,
            sensorOrientation = 90,
            config = defaultConfig.copy(autoSensorOrientation = false)
        )
        assertEquals(DisplayRenderPlan(0, false), disabled)
    }

    @Test
    fun explicitPreviewSensorRotationOverridesDisplayAutoLogic() {
        val plan = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.SURFACE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1080f,
            viewHeight = 1920f,
            config = defaultConfig.copy(previewSensorRotation = true)
        )
        assertEquals(DisplayRenderPlan(270, false), plan)
    }

    @Test
    fun textureViewWith90Or270TransformIsCounterRotatedWithoutAspectSwap() {
        val rot90 = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.TEXTURE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1080f,
            viewHeight = 1920f,
            viewTransformRotationDeg = 90,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(270, false), rot90)

        val rot270 = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.TEXTURE_VIEW,
            sensorOrientation = 270,
            viewWidth = 1080f,
            viewHeight = 1920f,
            viewTransformRotationDeg = 270,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(90, false), rot270)
    }

    @Test
    fun portraitViewSwapsAspectWhileLandscapeViewDoesNot() {
        val portrait = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.SURFACE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1080f,
            viewHeight = 1920f,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(0, true), portrait)

        val landscape = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.SURFACE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1920f,
            viewHeight = 1080f,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(0, false), landscape)

        val landscapeFallback = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.UNKNOWN,
            sensorOrientation = 90,
            isDeviceLandscape = true,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(0, false), landscapeFallback)
    }

    @Test
    fun detectsQuarterRotationInGlSurfaceTextureMatrix() {
        // Standard SurfaceTexture Y-flip matrix (no rotation)
        val yFlipOnly = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )
        assertFalse(DisplayOrientationResolver.hasQuarterRotationInGlMatrix(yFlipOnly))

        // 90-degree rotated SurfaceTexture matrix
        val rotated90 = floatArrayOf(
            0f, 1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        assertTrue(DisplayOrientationResolver.hasQuarterRotationInGlMatrix(rotated90))
        assertFalse(DisplayOrientationResolver.has180RotationInGlMatrix(yFlipOnly))
        assertFalse(DisplayOrientationResolver.has180RotationInGlMatrix(rotated90))

        // 180-degree rotated SurfaceTexture matrix (x flipped, y unflipped)
        val rotated180 = floatArrayOf(
            -1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 0f, 0f, 1f
        )
        assertTrue(DisplayOrientationResolver.has180RotationInGlMatrix(rotated180))
        assertFalse(DisplayOrientationResolver.hasQuarterRotationInGlMatrix(rotated180))
    }

    @Test
    fun textureView180TransformPreservesOrientationAndSwapsAspectInPortrait() {
        val portraitPlan = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.TEXTURE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1080f,
            viewHeight = 1920f,
            viewTransformRotationDeg = 180,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(180, true), portraitPlan)

        val landscapePlan = DisplayOrientationResolver.resolve(
            surfaceKind = SurfaceKind.TEXTURE_VIEW,
            sensorOrientation = 90,
            viewWidth = 1920f,
            viewHeight = 1080f,
            viewTransformRotationDeg = 180,
            config = defaultConfig
        )
        assertEquals(DisplayRenderPlan(180, false), landscapePlan)
    }
}
