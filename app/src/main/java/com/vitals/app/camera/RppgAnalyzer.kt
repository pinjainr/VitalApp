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
import java.nio.ByteBuffer

@ExperimentalGetImage
class RppgAnalyzer(
    private val processor: SignalProcessor,
    private val faceDetector: FaceDetector,
    private val onFrameResult: (bpm: Double?, confidence: Float, quality: SignalQuality, faceBounds: Rect?) -> Unit
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "RppgAnalyzer"
        private const val FACE_DETECT_EVERY = 3
    }

    private var frameCount = 0
    private var lastBpm: Double? = null
    private var lastConfidence: Float = 0f
    private var lastKnownFace: Face? = null

    override fun analyze(imageProxy: ImageProxy) {
        frameCount++

        if (frameCount % FACE_DETECT_EVERY == 0) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val inputImage = InputImage.fromMediaImage(
                    mediaImage, imageProxy.imageInfo.rotationDegrees
                )
                faceDetector.process(inputImage)
                    .addOnSuccessListener { faces ->
                        lastKnownFace = faces.firstOrNull()
                        if (faces.isEmpty()) Log.d(TAG, "No face detected")
                        processFrame(imageProxy)
                    }
                    .addOnFailureListener { e ->
                        Log.e(TAG, "Face detection failed: ${e.message}")
                        processFrame(imageProxy)
                    }
                    .addOnCompleteListener {
                        imageProxy.close()
                    }
            } else {
                imageProxy.close()
            }
        } else {
            processFrame(imageProxy)
            imageProxy.close()
        }
    }

    private fun processFrame(imageProxy: ImageProxy) {
        val face = lastKnownFace
        val faceBounds = face?.boundingBox

        if (face != null && faceBounds != null) {
            val (rMean, gMean, bMean) = extractRoiChannelMeans(imageProxy, faceBounds)

            // DEBUG: log every 30 frames so you can see real pixel values in Logcat
            if (frameCount % 30 == 0) {
                Log.d(TAG, "Frame $frameCount | R=${rMean.toInt()} G=${gMean.toInt()} B=${bMean.toInt()} | face=${faceBounds.width()}x${faceBounds.height()}")
            }

            val frame = ScanFrame(rMean, gMean, bMean)
            val cx = faceBounds.centerX().toFloat()
            val cy = faceBounds.centerY().toFloat()
            val quality = processor.addFrame(frame, cx, cy)

            if (frameCount % 90 == 0) {
                val result = processor.estimateHeartRateWithConfidence()
                if (result != null) {
                    lastBpm = result.first
                    lastConfidence = result.second
                    Log.d(TAG, "BPM estimate: ${result.first.toInt()} | confidence: ${(result.second * 100).toInt()}% | frames: ${processor.getFrameCount()}")
                } else {
                    Log.d(TAG, "No BPM yet — frames buffered: ${processor.getFrameCount()}")
                }
            }

            onFrameResult(lastBpm, lastConfidence, quality, faceBounds)
        } else {
            val noFaceQuality = SignalQuality(motionScore = 0f, lightingScore = 0f, faceScore = 0f)
            onFrameResult(null, 0f, noFaceQuality, null)
        }
    }

    /**
     * Extract mean R, G, B from the cheek band (20%-70% of face height).
     * YUV_420_888 → RGB conversion using BT.601 coefficients.
     */
    private fun extractRoiChannelMeans(imageProxy: ImageProxy, faceBounds: Rect): Triple<Double, Double, Double> {
        return try {
            val imgWidth  = imageProxy.width
            val imgHeight = imageProxy.height

            // Cheek band: 20%–70% of face height, full face width
            val roiLeft   = faceBounds.left.coerceIn(0, imgWidth - 1)
            val roiRight  = faceBounds.right.coerceIn(0, imgWidth - 1)
            val roiTop    = (faceBounds.top + faceBounds.height() * 0.20).toInt().coerceIn(0, imgHeight - 1)
            val roiBottom = (faceBounds.top + faceBounds.height() * 0.70).toInt().coerceIn(0, imgHeight - 1)

            if (roiRight <= roiLeft || roiBottom <= roiTop) {
                Log.w(TAG, "Invalid ROI bounds — returning neutral")
                return Triple(128.0, 128.0, 128.0)
            }

            val yPlane = imageProxy.planes[0]
            val uPlane = imageProxy.planes[1]
            val vPlane = imageProxy.planes[2]

            val yBuf: ByteBuffer = yPlane.buffer.asReadOnlyBuffer()
            val uBuf: ByteBuffer = uPlane.buffer.asReadOnlyBuffer()
            val vBuf: ByteBuffer = vPlane.buffer.asReadOnlyBuffer()

            val yRowStride  = yPlane.rowStride
            val uvRowStride = uPlane.rowStride
            val uvPixStride = uPlane.pixelStride

            var rSum = 0.0; var gSum = 0.0; var bSum = 0.0
            var count = 0

            // Sample every 3rd pixel — enough for rPPG, fast on device
            var row = roiTop
            while (row < roiBottom) {
                var col = roiLeft
                while (col < roiRight) {
                    val yIdx  = row * yRowStride + col
                    val uvRow = row / 2
                    val uvCol = col / 2
                    val uvIdx = uvRow * uvRowStride + uvCol * uvPixStride

                    if (yIdx < yBuf.capacity() && uvIdx < uBuf.capacity() && uvIdx < vBuf.capacity()) {
                        val yVal = (yBuf.get(yIdx).toInt() and 0xFF).toDouble()
                        val uVal = (uBuf.get(uvIdx).toInt() and 0xFF) - 128.0
                        val vVal = (vBuf.get(uvIdx).toInt() and 0xFF) - 128.0

                        rSum += (yVal + 1.13983 * vVal).coerceIn(0.0, 255.0)
                        gSum += (yVal - 0.39465 * uVal - 0.58060 * vVal).coerceIn(0.0, 255.0)
                        bSum += (yVal + 2.03211 * uVal).coerceIn(0.0, 255.0)
                        count++
                    }
                    col += 3
                }
                row += 3
            }

            if (count == 0) Triple(128.0, 128.0, 128.0)
            else Triple(rSum / count, gSum / count, bSum / count)

        } catch (e: Exception) {
            Log.e(TAG, "extractRoiChannelMeans error: ${e.message}")
            Triple(128.0, 128.0, 128.0)
        }
    }
}
