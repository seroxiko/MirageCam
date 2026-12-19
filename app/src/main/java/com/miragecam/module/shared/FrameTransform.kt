package com.miragecam.module.shared

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.max
import kotlin.math.min

/**
 * Unified frame transform math shared by the UI preview, EGL surface renderer,
 * YUV_420_888 ImageWriter, NV21 Camera1 callback, and JPEG still capture.
 */
object FrameTransform {

    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * Computes the Matrix that maps [srcWidth]x[srcHeight] into [targetWidth]x[targetHeight].
     *
     * @param extraRotationDegrees Additional CW rotation applied in viewport space after user
     *   framing (e.g., (360 - sensorOrientation) % 360 for sensor-oriented YUV/Camera1 buffers).
     * @param extraMirrorH Additional horizontal mirror applied in logical upright space
     *   (e.g., front camera mirror compensation).
     */
    fun computeMatrix(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false
    ): Matrix {
        val matrix = Matrix()
        if (srcWidth <= 0 || srcHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return matrix
        }

        val normExtraRot = ((extraRotationDegrees % 360) + 360) % 360
        val swapsViewportAxes = (normExtraRot == 90 || normExtraRot == 270)
        val viewW = if (swapsViewportAxes) targetHeight.toFloat() else targetWidth.toFloat()
        val viewH = if (swapsViewportAxes) targetWidth.toFloat() else targetHeight.toFloat()

        val swapsUserAxes = (config.rotationQuarter == 90 || config.rotationQuarter == 270)
        val effSrcW = if (swapsUserAxes) srcHeight.toFloat() else srcWidth.toFloat()
        val effSrcH = if (swapsUserAxes) srcWidth.toFloat() else srcHeight.toFloat()

        val scaleX = viewW / effSrcW
        val scaleY = viewH / effSrcH
        val baseScale = when (config.scaleMode) {
            ScaleMode.CENTER_CROP -> max(scaleX, scaleY)
            ScaleMode.FIT_CENTER -> min(scaleX, scaleY)
        }

        val finalMirrorH = config.mirrorH xor extraMirrorH
        val totalScale = baseScale * config.zoom

        matrix.postTranslate(-srcWidth / 2f, -srcHeight / 2f)
        if (config.totalUserRotationDegrees != 0f) {
            matrix.postRotate(config.totalUserRotationDegrees)
        }
        matrix.postScale(
            if (finalMirrorH) -totalScale else totalScale,
            if (config.mirrorV) -totalScale else totalScale
        )
        matrix.postTranslate(
            config.panX * viewW * 0.5f,
            config.panY * viewH * 0.5f
        )
        if (normExtraRot != 0) {
            matrix.postRotate(normExtraRot.toFloat())
        }
        matrix.postTranslate(targetWidth / 2f, targetHeight / 2f)
        return matrix
    }

    /**
     * Renders [source] into a fresh ARGB_8888 Bitmap of size [targetWidth]x[targetHeight].
     */
    fun renderToBitmap(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        config: VCamConfig,
        extraRotationDegrees: Int = 0,
        extraMirrorH: Boolean = false,
        backgroundColor: Int = Color.BLACK
    ): Bitmap {
        val safeW = targetWidth.coerceAtLeast(2)
        val safeH = targetHeight.coerceAtLeast(2)
        val out = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(backgroundColor)
        val matrix = computeMatrix(
            srcWidth = source.width,
            srcHeight = source.height,
            targetWidth = safeW,
            targetHeight = safeH,
            config = config,
            extraRotationDegrees = extraRotationDegrees,
            extraMirrorH = extraMirrorH
        )
        canvas.drawBitmap(source, matrix, drawPaint)
        return out
    }

    /**
     * Computes sensor pre-rotation in degrees so that when the target app rotates
     * a sensor-space buffer by [sensorOrientation] CW, the result appears upright.
     */
    fun sensorPreRotation(sensorOrientation: Int): Int {
        val norm = ((sensorOrientation % 360) + 360) % 360
        return (360 - norm) % 360
    }
}
