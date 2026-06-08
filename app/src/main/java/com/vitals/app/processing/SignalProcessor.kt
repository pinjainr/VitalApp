package com.vitals.app.processing

import android.util.Log
import com.vitals.app.model.ScanFrame
import com.vitals.app.model.SignalQuality
import kotlin.math.*

class SignalProcessor(private val targetFps: Int = 30) {

    companion object {
        private const val TAG = "SignalProcessor"
        const val MIN_SCAN_SECONDS  = 15
        const val IDEAL_SCAN_SECONDS = 30
        const val MAX_BUFFER_SECONDS = 60
        const val HR_LOW_HZ  = 0.75   // 45 BPM
        const val HR_HIGH_HZ = 3.0    // 180 BPM
        const val MOTION_THRESHOLD_PX = 40f
    }

    private val maxBufferSize = MAX_BUFFER_SECONDS * targetFps
    private val frameBuffer   = ArrayDeque<ScanFrame>(maxBufferSize)
    private val filterG       = ButterworthFilter(targetFps.toDouble(), HR_LOW_HZ, HR_HIGH_HZ)
    private val filterR       = ButterworthFilter(targetFps.toDouble(), HR_LOW_HZ, HR_HIGH_HZ)

    private var lastFaceX = -1f
    private var lastFaceY = -1f
    private val motionSamples = mutableListOf<Float>()

    fun addFrame(frame: ScanFrame, faceCenterX: Float, faceCenterY: Float): SignalQuality {
        val motion = if (lastFaceX >= 0) {
            val dx = faceCenterX - lastFaceX
            val dy = faceCenterY - lastFaceY
            sqrt(dx * dx + dy * dy)
        } else 0f

        lastFaceX = faceCenterX
        lastFaceY = faceCenterY
        motionSamples.add(motion)
        if (motionSamples.size > 30) motionSamples.removeAt(0)

        val avgMotion     = motionSamples.average().toFloat()
        val motionScore   = (1f - (avgMotion / MOTION_THRESHOLD_PX)).coerceIn(0f, 1f)
        val lightingScore = assessLighting(frame.gMean)

        frameBuffer.addLast(frame)
        if (frameBuffer.size > maxBufferSize) frameBuffer.removeFirst()

        return SignalQuality(
            motionScore   = motionScore,
            lightingScore = lightingScore,
            faceScore     = 1.0f
        )
    }

    /**
     * CHROM rPPG method (de Haan & Jeanne 2013).
     * Combines R/G/B channels to cancel illumination & motion artifacts.
     */
    fun estimateHeartRateWithConfidence(): Pair<Double, Float>? {
        val minFrames = MIN_SCAN_SECONDS * targetFps
        if (frameBuffer.size < minFrames) {
            Log.d(TAG, "Not enough frames: ${frameBuffer.size}/$minFrames")
            return null
        }

        val frames = frameBuffer.toList()
        val rRaw = frames.map { it.rMean }.toDoubleArray()
        val gRaw = frames.map { it.gMean }.toDoubleArray()
        val bRaw = frames.map { it.bMean }.toDoubleArray()

        // Sanity check: if all channels are flat (128), pixel extraction isn't working
        val gVariance = variance(gRaw)
        Log.d(TAG, "G channel variance: $gVariance  (need > 0.5 for real signal)")
        if (gVariance < 0.01) {
            Log.w(TAG, "Signal too flat — likely still getting placeholder pixel values")
            return null
        }

        // Step 1: Normalise each channel by its own mean (remove DC)
        val rNorm = normalisedChannel(rRaw)
        val gNorm = normalisedChannel(gRaw)
        val bNorm = normalisedChannel(bRaw)

        // Step 2: CHROM projection
        //   Xs = 3R - 2G
        //   Ys = 1.5R + G - 1.5B
        //   signal = Xs - (std(Xs)/std(Ys)) * Ys
        val xs = DoubleArray(rNorm.size) { 3.0 * rNorm[it] - 2.0 * gNorm[it] }
        val ys = DoubleArray(rNorm.size) { 1.5 * rNorm[it] + gNorm[it] - 1.5 * bNorm[it] }

        val stdXs = std(xs)
        val stdYs = std(ys)
        val alpha = if (stdYs > 0.0) stdXs / stdYs else 1.0
        val chromSignal = DoubleArray(xs.size) { xs[it] - alpha * ys[it] }

        // Step 3: Detrend → bandpass filter → FFT
        val detrended = Detrending.detrend(chromSignal)
        val filtered  = filterG.filterSignal(detrended)

        val spectrum   = FftAnalyzer.powerSpectrum(filtered, targetFps.toDouble())
        val hrBand     = spectrum.filter { it.first in HR_LOW_HZ..HR_HIGH_HZ }
        if (hrBand.isEmpty()) return null

        val peak       = hrBand.maxByOrNull { it.second } ?: return null
        val totalPower = hrBand.sumOf { it.second }
        val confidence = if (totalPower > 0) (peak.second / totalPower).toFloat().coerceIn(0f, 1f) else 0f

        val bpm = peak.first * 60.0
        Log.d(TAG, "CHROM result: ${bpm.toInt()} BPM | confidence: ${(confidence * 100).toInt()}% | alpha=${"%.3f".format(alpha)}")

        return if (bpm in 40.0..200.0) Pair(bpm, confidence) else null
    }

    fun estimateHeartRate(): Double? = estimateHeartRateWithConfidence()?.first

    fun estimateBloodPressure(): Pair<Int, Int>? {
        if (frameBuffer.size < IDEAL_SCAN_SECONDS * targetFps) return null
        val rRaw = frameBuffer.map { it.rMean }.toDoubleArray()
        val gRaw = frameBuffer.map { it.gMean }.toDoubleArray()
        val ptt  = estimatePTT(Detrending.detrend(rRaw), Detrending.detrend(gRaw)) ?: return null
        val sys  = (90.0 + 1200.0 / ptt).coerceIn(70.0, 200.0).toInt()
        val dia  = (sys * 0.65).coerceIn(40.0, 120.0).toInt()
        return Pair(sys, dia)
    }

    fun getWaveformForDisplay(seconds: Int = 10): FloatArray {
        val count  = minOf(seconds * targetFps, frameBuffer.size)
        val recent = frameBuffer.toList().takeLast(count)
        if (recent.isEmpty()) return floatArrayOf()
        val signal    = recent.map { it.gMean }.toDoubleArray()
        val detrended = Detrending.detrend(signal, windowSize = 32)
        return FloatArray(detrended.size) { detrended[it].toFloat() }
    }

    fun getFrameCount()      = frameBuffer.size
    fun getBufferedSeconds() = frameBuffer.size / targetFps
    fun hasEnoughData()      = frameBuffer.size >= MIN_SCAN_SECONDS * targetFps
    fun isReadyForBP()       = frameBuffer.size >= IDEAL_SCAN_SECONDS * targetFps

    fun reset() {
        frameBuffer.clear()
        filterG.reset(); filterR.reset()
        motionSamples.clear()
        lastFaceX = -1f; lastFaceY = -1f
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun normalisedChannel(ch: DoubleArray): DoubleArray {
        val mean = ch.average().coerceAtLeast(1.0)
        return DoubleArray(ch.size) { ch[it] / mean - 1.0 }
    }

    private fun std(arr: DoubleArray): Double {
        val m = arr.average()
        return sqrt(arr.map { (it - m).pow(2) }.average())
    }

    private fun variance(arr: DoubleArray): Double {
        val m = arr.average()
        return arr.map { (it - m).pow(2) }.average()
    }

    private fun assessLighting(greenMean: Double): Float = when {
        greenMean < 30  -> 0.2f
        greenMean < 60  -> 0.6f
        greenMean < 200 -> 1.0f
        greenMean < 230 -> 0.6f
        else            -> 0.2f
    }

    private fun estimatePTT(sigA: DoubleArray, sigB: DoubleArray): Double? {
        if (sigA.size < 60) return null
        val n      = minOf(sigA.size, sigB.size)
        val maxLag = targetFps / 2
        var maxCorr = Double.MIN_VALUE; var bestLag = 0
        for (lag in 1..maxLag) {
            var corr = 0.0
            for (i in 0 until (n - lag)) corr += sigA[i] * sigB[i + lag]
            if (corr > maxCorr) { maxCorr = corr; bestLag = lag }
        }
        return if (bestLag == 0) null else bestLag.toDouble() / targetFps * 1000.0
    }
}
