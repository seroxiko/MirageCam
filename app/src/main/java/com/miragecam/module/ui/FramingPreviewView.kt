package com.miragecam.module.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.miragecam.module.R
import com.miragecam.module.shared.FrameTransform
import com.miragecam.module.shared.VCamConfig

/**
 * Static WYSIWYG framing preview using the exact same FrameTransform math
 * as the Xposed hook renderer, styled with MirageCam's Prism Glass viewport.
 */
class FramingPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var config: VCamConfig = VCamConfig()
    private var aspectWidth = 3f
    private var aspectHeight = 4f

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#080A15")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 241, 243, 255)
        strokeWidth = 1.4f
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 34, 211, 238)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.5f
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val clipPath = Path()
    private val viewportRect = RectF()
    private val borderRect = RectF()
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA2C8")
        textAlign = Paint.Align.CENTER
        textSize = 38f
    }

    fun setAspectRatio(w: Float, h: Float) {
        aspectWidth = w
        aspectHeight = h
        requestLayout()
        invalidate()
    }

    fun updateState(newBitmap: Bitmap?, newConfig: VCamConfig) {
        bitmap = newBitmap
        config = newConfig
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            borderPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                Color.parseColor("#8B5CF6"),
                Color.parseColor("#06B6D4"),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val density = resources.displayMetrics.density
        val maxH = (360f * density).toInt()

        val desiredH = (maxW * (aspectHeight / aspectWidth)).toInt()
        if (desiredH <= maxH) {
            setMeasuredDimension(maxW, desiredH.coerceAtLeast(200))
        } else {
            val scaledW = (maxH * (aspectWidth / aspectHeight)).toInt()
            setMeasuredDimension(scaledW.coerceAtLeast(200), maxH)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val density = resources.displayMetrics.density
        val cornerRadius = 14f * density
        val wf = w.toFloat()
        val hf = h.toFloat()

        viewportRect.set(0f, 0f, wf, hf)
        clipPath.reset()
        clipPath.addRoundRect(viewportRect, cornerRadius, cornerRadius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(viewportRect, bgPaint)

        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            val matrix = FrameTransform.computeMatrix(
                srcWidth = bmp.width,
                srcHeight = bmp.height,
                targetWidth = w,
                targetHeight = h,
                config = config,
                extraRotationDegrees = 0,
                extraMirrorH = false
            )
            canvas.drawBitmap(bmp, matrix, bitmapPaint)

            // Subtle rule-of-thirds grid
            canvas.drawLine(wf / 3f, 0f, wf / 3f, hf, gridPaint)
            canvas.drawLine(2f * wf / 3f, 0f, 2f * wf / 3f, hf, gridPaint)
            canvas.drawLine(0f, hf / 3f, wf, hf / 3f, gridPaint)
            canvas.drawLine(0f, 2f * hf / 3f, wf, 2f * hf / 3f, gridPaint)

            // Subtle prism cyan viewfinder corner brackets
            val pad = 12f * density
            val arm = 14f * density
            canvas.drawLine(pad, pad, pad + arm, pad, cornerPaint)
            canvas.drawLine(pad, pad, pad, pad + arm, cornerPaint)
            canvas.drawLine(wf - pad - arm, pad, wf - pad, pad, cornerPaint)
            canvas.drawLine(wf - pad, pad, wf - pad, pad + arm, cornerPaint)
            canvas.drawLine(pad, hf - pad, pad + arm, hf - pad, cornerPaint)
            canvas.drawLine(pad, hf - pad - arm, pad, hf - pad, cornerPaint)
            canvas.drawLine(wf - pad - arm, hf - pad, wf - pad, hf - pad, cornerPaint)
            canvas.drawLine(wf - pad, hf - pad - arm, wf - pad, hf - pad, cornerPaint)
        } else {
            hintPaint.textSize = 14f * density
            canvas.drawText(context.getString(R.string.preview_empty_hint), wf / 2f, hf / 2f, hintPaint)
        }
        canvas.restore()

        // Neo-gradient prism viewport border
        val inset = borderPaint.strokeWidth / 2f
        borderRect.set(inset, inset, wf - inset, hf - inset)
        canvas.drawRoundRect(borderRect, cornerRadius, cornerRadius, borderPaint)
    }
}
