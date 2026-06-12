package com.vitals.app.camera

import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetector
import com.vitals.app.model.SignalQuality
import com.vitals.app.processing.SignalProcessor
import kotlin.math.sqrt

@ExperimentalGetImage
class RppgAnalyzer(
    private val processor: SignalProcessor,
    private val faceDetector: FaceDetector,
    private val isFrontCamera: Boolean = true,
    private val onFrameResult: (
        quality: SignalQuality,
        faceBounds: Rect?,
        signalStd: Double,
        sample: FrameSample?,
        rois: FaceRoiSet?,
        mapper: CameraCoordinateMapper?,
        debugInfo: String
    ) -> Unit
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "RppgAnalyzer"
        private const val FACE_DETECT_EVERY = 3
        const val MIN_PULSE_STD = 0.003
        const val MAX_PULSE_STD = 0.50
        const val PULSE_WARMUP_FRAMES = 30
        private const val MOTION_THRESHOLD_PX = 28f
        private const val SIGMA_EMA_ALPHA = 0.08
        private const val GOOD_ENTER_STD = 0.003
        private const val GOOD_EXIT_STD = 0.0018
        private const val FLAT_STD = 0.0012
        private const val STABLE_GOOD_FRAMES = 8
        private const val LATCH_EXIT_BAD_FRAMES = 35
        private const val FACE_MISS_GRACE = 20
    }

    private var frameCount = 0
    private var lastKnownFace: Face? = null
    private var faceMissDetects = 0
    private val greenHistory = ArrayDeque<Double>(90)
    private val motionHistory = ArrayDeque<Float>(30)
    private var lastFaceCx = -1f
    private var lastFaceCy = -1f
    private val roiExtractor = FaceRoiExtractor()

    private var smoothedPulseStd = 0.0
    private var signalLatchedGood = false
    private var consecutiveGoodFrames = 0
    private var consecutiveBadFrames = 0

    /** Full reset — only on stopScan / prolonged face loss. */
    fun resetTracking() {
        roiExtractor.reset()
        greenHistory.clear()
        motionHistory.clear()
        lastFaceCx = -1f
        lastFaceCy = -1f
        faceMissDetects = 0
        smoothedPulseStd = 0.0
        signalLatchedGood = false
        consecutiveGoodFrames = 0
        consecutiveBadFrames = 0
    }

    override fun analyze(imageProxy: ImageProxy) {
        frameCount++
        if (frameCount % FACE_DETECT_EVERY == 0) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                faceDetector.process(inputImage)
                    .addOnSuccessListener { faces ->
                        if (faces.isNotEmpty()) {
                            lastKnownFace = faces.first()
                            faceMissDetects = 0
                        } else {
                            faceMissDetects++
                            if (faceMissDetects >= FACE_MISS_GRACE) {
                                lastKnownFace = null
                                greenHistory.clear()
                                smoothedPulseStd = 0.0
                                signalLatchedGood = false
                                consecutiveGoodFrames = 0
                            }
                        }
                    }
                    .addOnCompleteListener { processAndClose(imageProxy) }
            } else {
                imageProxy.close()
            }
        } else {
            processAndClose(imageProxy)
        }
    }

    private fun processAndClose(imageProxy: ImageProxy) {
        try { process(imageProxy) } finally { imageProxy.close() }
    }

    private fun process(imageProxy: ImageProxy) {
        val rotation = imageProxy.imageInfo.rotationDegrees
        val mapper = CameraCoordinateMapper(
            imageProxy.width, imageProxy.height, rotation, isFrontCamera
        )

        val face = lastKnownFace
        val rawBounds = face?.boundingBox

        if (face == null || rawBounds == null) {
            onFrameResult(
                SignalQuality(0f, 0f, 0f, 0f), null, 0.0, null, null, mapper,
                "No face detected"
            )
            return
        }

        val smoothed = roiExtractor.smoothFaceBox(rawBounds)
        val rois = roiExtractor.buildRois(face, smoothed, mapper.analysisW, mapper.analysisH)

        val hrLBuf = mapper.analysisToBuffer(rois.hrLeft)
        val hrRBuf = mapper.analysisToBuffer(rois.hrRight)
        val fhBuf  = mapper.analysisToBuffer(rois.forehead)
        val lCkBuf = mapper.analysisToBuffer(rois.leftCheek)
        val rCkBuf = mapper.analysisToBuffer(rois.rightCheek)

        val (rL, gL, bL) = YuvRoiSampler.meanRgb(imageProxy, hrLBuf)
        val (rR, gR, bR) = YuvRoiSampler.meanRgb(imageProxy, hrRBuf)
        val rMean = (rL + rR) / 2.0
        val gMean = (gL + gR) / 2.0
        val bMean = (bL + bR) / 2.0

        val foreheadG = YuvRoiSampler.meanG(imageProxy, fhBuf)
        val leftG     = YuvRoiSampler.meanG(imageProxy, lCkBuf)
        val rightG    = YuvRoiSampler.meanG(imageProxy, rCkBuf)
        val cheekG    = (leftG + rightG) / 2.0

        greenHistory.addLast(gMean)
        if (greenHistory.size > 90) greenHistory.removeFirst()
        val warmingUp = greenHistory.size < PULSE_WARMUP_FRAMES
        val rawPulseStd = if (warmingUp) 0.0 else detrendedPulseStd(greenHistory)

        if (!warmingUp && rawPulseStd > 0) {
            smoothedPulseStd = if (smoothedPulseStd <= 0) rawPulseStd
            else SIGMA_EMA_ALPHA * rawPulseStd + (1.0 - SIGMA_EMA_ALPHA) * smoothedPulseStd
        } else if (warmingUp) {
            smoothedPulseStd = 0.0
            signalLatchedGood = false
            consecutiveGoodFrames = 0
        }

        updateSignalLatch(smoothedPulseStd, warmingUp)
        val signalStable = signalLatchedGood && consecutiveGoodFrames >= STABLE_GOOD_FRAMES

        val cx = smoothed.centerX().toFloat()
        val cy = smoothed.centerY().toFloat()
        val motion = if (lastFaceCx >= 0) {
            sqrt((cx - lastFaceCx) * (cx - lastFaceCx) + (cy - lastFaceCy) * (cy - lastFaceCy))
        } else 0f
        lastFaceCx = cx
        lastFaceCy = cy
        motionHistory.addLast(motion)
        if (motionHistory.size > 30) motionHistory.removeFirst()
        val avgMotion = motionHistory.average().toFloat()

        if (frameCount % 30 == 0) {
            Log.d(TAG, "HR G=$gMean σ=${"%.4f".format(smoothedPulseStd)} " +
                "(raw=${"%.4f".format(rawPulseStd)}) motion=$avgMotion latch=$signalLatchedGood")
        }

        val lightingScore = when {
            gMean < 30 || gMean > 230 -> 0.2f
            gMean < 60 || gMean > 200 -> 0.6f
            else -> 1.0f
        }
        val motionScore = (1f - avgMotion / MOTION_THRESHOLD_PX).coerceIn(0f, 1f)
        val signalScore = when {
            warmingUp -> 0.55f
            signalStable -> 1.0f
            signalLatchedGood -> 0.7f
            smoothedPulseStd < FLAT_STD -> 0.1f
            else -> 0.4f
        }
        val faceScore = if (rois.valid) 1.0f else 0.3f
        val quality = SignalQuality(motionScore, lightingScore, faceScore, signalScore)

        val roiTag = if (rois.valid) "ROIs OK" else "ROIs overlap"
        val statusText = when {
            warmingUp -> "⏳ Warming up ${greenHistory.size}/$PULSE_WARMUP_FRAMES"
            smoothedPulseStd < FLAT_STD -> "❌ FLAT σ=${"%.3f".format(smoothedPulseStd)}"
            smoothedPulseStd > MAX_PULSE_STD -> "⚠ Unstable σ=${"%.3f".format(smoothedPulseStd)}"
            !signalLatchedGood -> "⚠ Weak σ=${"%.3f".format(smoothedPulseStd)}"
            else -> "✅ Signal σ=${"%.3f".format(smoothedPulseStd)}"
        }
        val debug = "R:${rMean.toInt()} G:${gMean.toInt()} B:${bMean.toInt()}\n" +
            "$statusText | $roiTag | buf:${processor.getFrameCount()}\n" +
            "BP fh:${foreheadG.toInt()} ck:${cheekG.toInt()}"

        val sample = FrameSample(
            rMean, gMean, bMean, foreheadG, cheekG, rois.valid, warmingUp,
            smoothedPulseStd, signalLatchedGood, signalStable
        )
        onFrameResult(quality, smoothed, smoothedPulseStd, sample, rois, mapper, debug)
    }

    private fun updateSignalLatch(sigma: Double, warmingUp: Boolean) {
        if (warmingUp) return
        if (signalLatchedGood) {
            if (sigma < GOOD_EXIT_STD || sigma > MAX_PULSE_STD) {
                consecutiveBadFrames++
                if (consecutiveBadFrames >= LATCH_EXIT_BAD_FRAMES) {
                    signalLatchedGood = false
                    consecutiveGoodFrames = 0
                    consecutiveBadFrames = 0
                }
            } else {
                consecutiveBadFrames = 0
                consecutiveGoodFrames++
            }
        } else {
            consecutiveBadFrames = 0
            if (sigma >= GOOD_ENTER_STD && sigma <= MAX_PULSE_STD) {
                signalLatchedGood = true
                consecutiveGoodFrames = 1
            } else {
                consecutiveGoodFrames = 0
            }
        }
    }

    private fun detrendedPulseStd(data: Collection<Double>): Double {
        if (data.size < PULSE_WARMUP_FRAMES) return 0.0
        val arr = data.toList()
        val dc = arr.average().coerceAtLeast(1.0)
        val window = 15
        val detrended = arr.mapIndexed { i, v ->
            val start = (i - window / 2).coerceAtLeast(0)
            val end = (i + window / 2 + 1).coerceAtMost(arr.size)
            v - arr.subList(start, end).average()
        }
        val mean = detrended.average()
        val acStd = sqrt(detrended.sumOf { (it - mean) * (it - mean) } / detrended.size)
        return acStd / dc
    }
}
