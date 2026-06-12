package com.vitals.app.camera

import android.graphics.Rect
import androidx.camera.core.ImageProxy

/** Samples mean R/G/B from a rectangular ROI in YUV_420_888 frames. */
object YuvRoiSampler {

    fun meanRgb(imageProxy: ImageProxy, roi: Rect): Triple<Double, Double, Double> {
        return try {
            val iw = imageProxy.width
            val ih = imageProxy.height
            val l = roi.left.coerceIn(0, iw - 1)
            val r = roi.right.coerceIn(0, iw - 1)
            val t = roi.top.coerceIn(0, ih - 1)
            val b = roi.bottom.coerceIn(0, ih - 1)
            if (r <= l || b <= t) return Triple(128.0, 128.0, 128.0)

            val yBuf = imageProxy.planes[0].buffer.also { it.rewind() }
            val uBuf = imageProxy.planes[1].buffer.also { it.rewind() }
            val vBuf = imageProxy.planes[2].buffer.also { it.rewind() }
            val yRS = imageProxy.planes[0].rowStride
            val uvRS = imageProxy.planes[1].rowStride
            val uvPS = imageProxy.planes[1].pixelStride

            var rA = 0.0; var gA = 0.0; var bA = 0.0; var n = 0
            var row = t
            while (row < b) {
                var col = l
                while (col < r) {
                    val yi = row * yRS + col
                    val uvi = (row / 2) * uvRS + (col / 2) * uvPS
                    if (yi < yBuf.limit() && uvi < uBuf.limit() && uvi < vBuf.limit()) {
                        val Y = (yBuf.get(yi).toInt() and 0xFF).toDouble()
                        val U = (uBuf.get(uvi).toInt() and 0xFF) - 128.0
                        val V = (vBuf.get(uvi).toInt() and 0xFF) - 128.0
                        rA += (Y + 1.13983 * V).coerceIn(0.0, 255.0)
                        gA += (Y - 0.39465 * U - 0.58060 * V).coerceIn(0.0, 255.0)
                        bA += (Y + 2.03211 * U).coerceIn(0.0, 255.0)
                        n++
                    }
                    col += 3
                }
                row += 3
            }
            if (n == 0) Triple(128.0, 128.0, 128.0)
            else Triple(rA / n, gA / n, bA / n)
        } catch (_: Exception) {
            Triple(128.0, 128.0, 128.0)
        }
    }

    fun meanG(imageProxy: ImageProxy, roi: Rect): Double = meanRgb(imageProxy, roi).second
}
