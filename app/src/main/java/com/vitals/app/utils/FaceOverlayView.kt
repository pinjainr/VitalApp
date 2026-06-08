package com.vitals.app.utils

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

class FaceOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var faceBounds: RectF? = null
    private var isGoodQuality = false

    private val goodPaint = Paint().apply {
        color = Color.argb(200, 0, 230, 100)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(20f, 10f), 0f)
    }

    private val badPaint = Paint().apply {
        color = Color.argb(200, 255, 80, 80)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(20f, 10f), 0f)
    }

    private val cornerPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
    }

    fun updateBounds(bounds: android.graphics.Rect?) {
        if (bounds == null) {
            faceBounds = null
        } else {
            // Scale from image coordinates to view coordinates
            val scaleX = width.toFloat() / 480f   // adjust to your analysis resolution
            val scaleY = height.toFloat() / 640f

            faceBounds = RectF(
                bounds.left * scaleX,
                bounds.top * scaleY,
                bounds.right * scaleX,
                bounds.bottom * scaleY
            )
        }
        invalidate()
    }

    fun setQuality(good: Boolean) {
        isGoodQuality = good
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bounds = faceBounds ?: return

        val paint = if (isGoodQuality) goodPaint else badPaint
        cornerPaint.color = paint.color

        // Draw dashed rectangle
        canvas.drawRoundRect(bounds, 12f, 12f, paint)

        // Draw corner accents
        val len = 30f
        val l = bounds.left; val t = bounds.top
        val r = bounds.right; val b = bounds.bottom

        // Top-left
        canvas.drawLine(l, t + len, l, t, cornerPaint)
        canvas.drawLine(l, t, l + len, t, cornerPaint)
        // Top-right
        canvas.drawLine(r - len, t, r, t, cornerPaint)
        canvas.drawLine(r, t, r, t + len, cornerPaint)
        // Bottom-left
        canvas.drawLine(l, b - len, l, b, cornerPaint)
        canvas.drawLine(l, b, l + len, b, cornerPaint)
        // Bottom-right
        canvas.drawLine(r - len, b, r, b, cornerPaint)
        canvas.drawLine(r, b - len, r, b, cornerPaint)
    }
}
