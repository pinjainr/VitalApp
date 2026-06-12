package com.vitals.app.utils

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import com.vitals.app.camera.CameraCoordinateMapper
import com.vitals.app.camera.FaceRoiSet
import com.vitals.app.ui.FaceOverlayState

class FaceOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var faceBounds: RectF? = null
    private var roiSet: FaceRoiSet? = null
    private var mapper: CameraCoordinateMapper? = null
    private var overlayState = FaceOverlayState.BAD

    private val facePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(16f, 8f), 0f)
    }

    private val hrPaint = Paint().apply {
        color = Color.argb(180, 0, 200, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val foreheadPaint = Paint().apply {
        color = Color.argb(200, 255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val cheekPaint = Paint().apply {
        color = Color.argb(200, 76, 175, 80)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    fun updateOverlay(
        bounds: android.graphics.Rect?,
        rois: FaceRoiSet?,
        coordinateMapper: CameraCoordinateMapper?,
        state: FaceOverlayState
    ) {
        mapper = coordinateMapper
        overlayState = state
        roiSet = rois

        val m = mapper
        if (bounds != null && m != null && width > 0 && height > 0) {
            faceBounds = m.analysisToView(bounds, width, height)
        } else {
            faceBounds = null
        }
        invalidate()
    }

    private fun mapRoi(r: android.graphics.Rect): RectF? {
        val m = mapper ?: return null
        if (width <= 0 || height <= 0) return null
        return m.analysisToView(r, width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        facePaint.color = when (overlayState) {
            FaceOverlayState.GOOD    -> Color.argb(160, 0, 230, 100)
            FaceOverlayState.WARMING -> Color.argb(160, 255, 193, 7)
            FaceOverlayState.BAD     -> Color.argb(160, 255, 80, 80)
        }

        roiSet?.let { rois ->
            mapRoi(rois.forehead)?.let { r ->
                canvas.drawRect(r, foreheadPaint)
                canvas.drawText("FH", r.left + 4, r.top + 20, labelPaint)
            }
            mapRoi(rois.leftCheek)?.let { r ->
                canvas.drawRect(r, cheekPaint)
                canvas.drawText("L", r.left + 4, r.top + 20, labelPaint)
            }
            mapRoi(rois.rightCheek)?.let { r ->
                canvas.drawRect(r, cheekPaint)
                canvas.drawText("R", r.left + 4, r.top + 20, labelPaint)
            }
            mapRoi(rois.hrLeft)?.let { r ->
                canvas.drawRect(r, hrPaint)
                canvas.drawText("HR", r.left + 4, r.top + 20, labelPaint)
            }
            mapRoi(rois.hrRight)?.let { r ->
                canvas.drawRect(r, hrPaint)
                canvas.drawText("HR", r.left + 4, r.top + 20, labelPaint)
            }
        }

        faceBounds?.let { canvas.drawRoundRect(it, 8f, 8f, facePaint) }
    }
}
