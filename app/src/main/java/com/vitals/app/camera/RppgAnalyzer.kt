package com.vitals.app.camera

import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetector
import com.vitals.app.model.ScanFrame
import com.vitals.app.model.SignalQuality
import com.vitals.app.processing.SignalProcessor
import kotlin.math.sqrt

@ExperimentalGetImage
class RppgAnalyzer(
    private val processor: SignalProcessor,
    private val faceDetector: FaceDetector,
    private val onFrameResult: (
        bpm: Double?,
        confidence: Float,
        quality: SignalQuality,
        faceBounds: Rect?,
        signalStd: Double,      // raw stddev — ViewModel uses this directly
        debugInfo: String
    ) -> Unit
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "RppgAnalyzer"
        private const val FACE_DETECT_EVERY = 3
    }

    private var frameCount    = 0
    private var lastKnownFace: Face? = null
    private val greenHistory  = ArrayDeque<Double>(90)

    override fun analyze(imageProxy: ImageProxy) {
        frameCount++
        if (frameCount % FACE_DETECT_EVERY == 0) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                faceDetector.process(inputImage)
                    .addOnSuccessListener { faces -> lastKnownFace = faces.firstOrNull() }
                    .addOnCompleteListener { processAndClose(imageProxy) }
            } else { imageProxy.close() }
        } else {
            processAndClose(imageProxy)
        }
    }

    private fun processAndClose(imageProxy: ImageProxy) {
        try { process(imageProxy) } finally { imageProxy.close() }
    }

    private fun process(imageProxy: ImageProxy) {
        val face       = lastKnownFace
        val faceBounds = face?.boundingBox

        if (face == null || faceBounds == null) {
            greenHistory.clear()   // reset signal history when face lost
            onFrameResult(null, 0f, SignalQuality(0f, 0f, 0f), null, 0.0, "No face detected")
            return
        }

        val (rMean, gMean, bMean) = extractRoi(imageProxy, faceBounds)

        greenHistory.addLast(gMean)
        if (greenHistory.size > 90) greenHistory.removeFirst()

        val gStd = if (greenHistory.size >= 10) sqrt(variance(greenHistory)) else 0.0

        if (frameCount % 30 == 0) {
            Log.d(TAG, "R=${rMean.toInt()} G=${gMean.toInt()} B=${bMean.toInt()} σ=${"%.3f".format(gStd)} buf=${processor.getFrameCount()}")
        }

        // Quality — used for UI indicators only; ViewModel decides whether to accept frame
        val motionScore   = 1.0f  // motion handled by ViewModel via stability window
        val lightingScore = when {
            gMean < 30 || gMean > 230 -> 0.2f
            gMean < 60 || gMean > 200 -> 0.6f
            else -> 1.0f
        }
        val quality = SignalQuality(motionScore, lightingScore, 1.0f)

        val statusText = when {
            gStd < 0.05 -> "❌ FLAT — pixel extraction broken"
            gStd < 0.3  -> "⚠ Weak (σ=${"%.2f".format(gStd)})"
            gStd < 1.0  -> "✅ Fair (σ=${"%.2f".format(gStd)})"
            else        -> "✅ Strong (σ=${"%.2f".format(gStd)})"
        }
        val debug = "R:${rMean.toInt()} G:${gMean.toInt()} B:${bMean.toInt()}\n$statusText | buf:${processor.getFrameCount()}"

        // NOTE: We do NOT call processor.addFrame() here anymore.
        // ViewModel decides when to accept frames based on stability window.
        // Pass the raw pixel means and let ViewModel call addFrame when stable.

        onFrameResult(
            null,    // BPM computed by ViewModel on demand, not here
            0f,
            quality,
            faceBounds,
            gStd,
            debug
        )
    }

    // Called by ViewModel when it decides the signal is stable enough
    fun acceptFrame(rMean: Double, gMean: Double, bMean: Double, cx: Float, cy: Float): SignalQuality {
        return processor.addFrame(ScanFrame(rMean, gMean, bMean), cx, cy)
    }

    // Expose last pixel values so ViewModel can call acceptFrame
    var lastR = 128.0; var lastG = 128.0; var lastB = 128.0

    private fun extractRoi(imageProxy: ImageProxy, face: Rect): Triple<Double, Double, Double> {
        return try {
            val iw = imageProxy.width; val ih = imageProxy.height
            val roiL = face.left.coerceIn(0, iw - 1)
            val roiR = face.right.coerceIn(0, iw - 1)
            val roiT = (face.top + face.height() * 0.20).toInt().coerceIn(0, ih - 1)
            val roiB = (face.top + face.height() * 0.70).toInt().coerceIn(0, ih - 1)
            if (roiR <= roiL || roiB <= roiT) return Triple(128.0, 128.0, 128.0)

            val yBuf = imageProxy.planes[0].buffer.also { it.rewind() }
            val uBuf = imageProxy.planes[1].buffer.also { it.rewind() }
            val vBuf = imageProxy.planes[2].buffer.also { it.rewind() }
            val yRS = imageProxy.planes[0].rowStride
            val uvRS = imageProxy.planes[1].rowStride
            val uvPS = imageProxy.planes[1].pixelStride

            var rA = 0.0; var gA = 0.0; var bA = 0.0; var n = 0
            var row = roiT
            while (row < roiB) {
                var col = roiL
                while (col < roiR) {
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
            val r = if (n == 0) 128.0 else rA / n
            val g = if (n == 0) 128.0 else gA / n
            val b = if (n == 0) 128.0 else bA / n
            lastR = r; lastG = g; lastB = b
            Triple(r, g, b)
        } catch (e: Exception) {
            Log.e(TAG, "extractRoi: ${e.message}")
            Triple(128.0, 128.0, 128.0)
        }
    }

    private fun variance(data: Collection<Double>): Double {
        if (data.size < 2) return 0.0
        val mean = data.average()
        return data.sumOf { (it - mean) * (it - mean) } / data.size
    }
}
