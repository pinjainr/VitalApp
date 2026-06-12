package com.vitals.app.camera

import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.max

/**
 * Maps ML Kit face/ROI coordinates (upright analysis space) to YUV buffer pixels
 * and to [PreviewView] screen coordinates (mirror + FILL_CENTER letterboxing).
 */
class CameraCoordinateMapper(
    val bufferW: Int,
    val bufferH: Int,
    val rotationDegrees: Int,
    val isFrontCamera: Boolean
) {
    val analysisW: Int = if (rotationDegrees % 180 == 0) bufferW else bufferH
    val analysisH: Int = if (rotationDegrees % 180 == 0) bufferH else bufferW

    /** Convert upright analysis rect → raw ImageProxy buffer rect for YUV sampling. */
    fun analysisToBuffer(rect: Rect): Rect {
        val corners = listOf(
            mapPoint(rect.left.toFloat(), rect.top.toFloat()),
            mapPoint(rect.right.toFloat(), rect.top.toFloat()),
            mapPoint(rect.left.toFloat(), rect.bottom.toFloat()),
            mapPoint(rect.right.toFloat(), rect.bottom.toFloat())
        )
        val xs = corners.map { it.x }
        val ys = corners.map { it.y }
        return clampBuffer(
            Rect(
                xs.min().toInt(), ys.min().toInt(),
                xs.max().toInt(), ys.max().toInt()
            )
        )
    }

    /** Convert upright analysis rect → view coordinates matching front-camera preview. */
    fun analysisToView(rect: Rect, viewW: Int, viewH: Int): RectF {
        if (viewW <= 0 || viewH <= 0) return RectF()

        val mirrored = if (isFrontCamera) mirrorAnalysis(rect) else rect
        val scale = max(viewW.toFloat() / analysisW, viewH.toFloat() / analysisH)
        val offsetX = (viewW - analysisW * scale) / 2f
        val offsetY = (viewH - analysisH * scale) / 2f

        return RectF(
            mirrored.left * scale + offsetX,
            mirrored.top * scale + offsetY,
            mirrored.right * scale + offsetX,
            mirrored.bottom * scale + offsetY
        )
    }

    private fun mapPoint(x: Float, y: Float): PointF {
        return when (rotationDegrees) {
            0   -> PointF(x, y)
            90  -> PointF(y, bufferH - x)
            180 -> PointF(bufferW - x, bufferH - y)
            270 -> PointF(bufferW - y, x)
            else -> PointF(x, y)
        }
    }

    private fun mirrorAnalysis(rect: Rect): Rect =
        Rect(analysisW - rect.right, rect.top, analysisW - rect.left, rect.bottom)

    private fun clampBuffer(r: Rect): Rect {
        val left = r.left.coerceIn(0, bufferW - 1)
        val top = r.top.coerceIn(0, bufferH - 1)
        val right = r.right.coerceIn((left + 1).coerceAtMost(bufferW), bufferW)
        val bottom = r.bottom.coerceIn((top + 1).coerceAtMost(bufferH), bufferH)
        return Rect(left, top, right, bottom)
    }
}
