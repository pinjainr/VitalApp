package com.vitals.app.processing

import android.util.Log
import com.vitals.app.model.ScanFrame
import com.vitals.app.model.SignalQuality
import kotlin.math.*

class SignalProcessor(private val targetFps: Int = 30) {

    companion object {
        private const val TAG = "SignalProcessor"
        const val MIN_SCAN_SECONDS   = 30   // need 20s minimum for stable HR
        const val IDEAL_SCAN_SECONDS = 45   // 40s total for HR + BP
        const val MAX_BUFFER_SECONDS = 60
        const val HR_LOW_HZ          = 0.75  // 45 BPM
        const val HR_HIGH_HZ         = 3.0   // 180 BPM
        const val MOTION_THRESHOLD_PX = 40f
    }

    private val maxBufferSize = MAX_BUFFER_SECONDS * targetFps
    private val frameBuffer   = ArrayDeque<ScanFrame>(maxBufferSize)

    // One filter instance — reset before each use (we use filterSignal which does full pass)
    private val filter = ButterworthFilter(targetFps.toDouble(), HR_LOW_HZ, HR_HIGH_HZ)

    private var lastFaceX = -1f
    private var lastFaceY = -1f
    private val motionSamples = mutableListOf<Float>()

    // ── Frame ingestion ───────────────────────────────────────────────────────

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

        val motionScore   = (1f - (motionSamples.average().toFloat() / MOTION_THRESHOLD_PX)).coerceIn(0f, 1f)
        val lightingScore = assessLighting(frame.gMean)

        frameBuffer.addLast(frame)
        if (frameBuffer.size > maxBufferSize) frameBuffer.removeFirst()

        return SignalQuality(motionScore, lightingScore, 1.0f)
    }

    /** Called when not scanning — just compute quality without adding frame to buffer */
    fun peekQuality(faceCenterX: Float, faceCenterY: Float, gMean: Double): SignalQuality {
        val lightingScore = assessLighting(gMean)
        return SignalQuality(1.0f, lightingScore, 1.0f)
    }

    // ── Heart rate estimation ─────────────────────────────────────────────────

    /**
     * CHROM rPPG with multi-window averaging to eliminate harmonic errors.
     *
     * The key fix: instead of running FFT once on the whole buffer,
     * we run it on multiple overlapping 15s windows and AVERAGE the
     * frequency estimates. This kills harmonic jumps (45/90/180 artifacts).
     */
    fun estimateHeartRateWithConfidence(): Pair<Double, Float>? {
        val minFrames = MIN_SCAN_SECONDS * targetFps
        if (frameBuffer.size < minFrames) {
            Log.d(TAG, "Not enough frames: ${frameBuffer.size} / $minFrames")
            return null
        }

        val frames = frameBuffer.toList()

        // Use last 20 seconds only — older data may be from different lighting
        val windowSize = MIN_SCAN_SECONDS * targetFps
        val useFrames  = frames.takeLast(windowSize)

        val rArr = useFrames.map { it.rMean }.toDoubleArray()
        val gArr = useFrames.map { it.gMean }.toDoubleArray()
        val bArr = useFrames.map { it.bMean }.toDoubleArray()

        // Sanity check — flat signal means pixel extraction broken
        val gVar = variance(gArr)
        if (gVar < 0.05) {
            Log.w(TAG, "Signal flat (var=${"%.4f".format(gVar)}) — pixel extraction may be broken")
            return null
        }
        Log.d(TAG, "gVariance=${"%.4f".format(gVar)} frames=${useFrames.size}")

        // Run CHROM on multiple overlapping 10s windows, collect candidate BPMs
        val stepFrames   = 5 * targetFps   // slide by 5s each step
        val windowFrames = 10 * targetFps  // each sub-window is 10s
        val candidates   = mutableListOf<Double>()

        var start = 0
        while (start + windowFrames <= useFrames.size) {
            val end = start + windowFrames
            val bpm = chromBpm(
                rArr.slice(start until end).toDoubleArray(),
                gArr.slice(start until end).toDoubleArray(),
                bArr.slice(start until end).toDoubleArray()
            )
            if (bpm != null) candidates.add(bpm)
            start += stepFrames
        }

        // Also run on full window
        val fullBpm = chromBpm(rArr, gArr, bArr)
        if (fullBpm != null) candidates.add(fullBpm)

        if (candidates.isEmpty()) return null

        Log.d(TAG, "Candidate BPMs: ${candidates.map { it.toInt() }}")

        // Remove outliers using median ± 15 BPM tolerance
        val median = candidates.sorted()[candidates.size / 2]
        val filtered = candidates.filter { abs(it - median) <= 15.0 }
        if (filtered.isEmpty()) return null

        val finalBpm = filtered.average()
        val confidence = (filtered.size.toFloat() / candidates.size).coerceIn(0f, 1f)

        Log.d(TAG, "Final HR: ${finalBpm.toInt()} BPM  confidence: ${(confidence * 100).toInt()}%  median=${"%.1f".format(median)}")

        return if (finalBpm in 40.0..200.0) Pair(finalBpm, confidence) else null
    }

    fun estimateHeartRate() = estimateHeartRateWithConfidence()?.first

    fun estimateBloodPressure(): Pair<Int, Int>? {
        if (frameBuffer.size < IDEAL_SCAN_SECONDS * targetFps) return null

        // Forehead vs cheek pulse transit — spatially separated ROIs (not R vs G same ROI)
        val foreheadG = frameBuffer.map { it.foreheadG }.toDoubleArray()
        val cheekG    = frameBuffer.map { it.cheekG }.toDoubleArray()

        val pttSamples = mutableListOf<Double>()
        val windowFrames = 15 * targetFps
        val stepFrames   = 5 * targetFps
        var start = 0
        while (start + windowFrames <= foreheadG.size) {
            val end = start + windowFrames
            estimatePTT(
                Detrending.detrend(foreheadG.sliceArray(start until end)),
                Detrending.detrend(cheekG.sliceArray(start until end))
            )?.let { pttSamples.add(it) }
            start += stepFrames
        }
        estimatePTT(Detrending.detrend(foreheadG), Detrending.detrend(cheekG))?.let { pttSamples.add(it) }

        if (pttSamples.isEmpty()) return null
        val sorted = pttSamples.sorted()
        val ptt = sorted[sorted.size / 2].coerceIn(15.0, 200.0)

        val sys = (90.0 + 1200.0 / ptt).coerceIn(70.0, 200.0).toInt()
        val dia = (0.35 * sys + 30.0).coerceIn(40.0, 120.0).toInt()
        Log.d(TAG, "BP estimate: $sys/$dia  PTT=${ptt.toInt()}ms  samples=${pttSamples.size}")
        return Pair(sys, dia)
    }

    fun getWaveformForDisplay(seconds: Int = 10): FloatArray {
        val count  = minOf(seconds * targetFps, frameBuffer.size)
        val recent = frameBuffer.toList().takeLast(count)
        if (recent.isEmpty()) return floatArrayOf()
        val sig = Detrending.detrend(recent.map { it.gMean }.toDoubleArray(), windowSize = 32)
        // Normalize for display
        val mx = sig.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        return FloatArray(sig.size) { (sig[it] / mx).toFloat() }
    }

    fun getFrameCount()      = frameBuffer.size
    fun getBufferedSeconds() = frameBuffer.size / targetFps
    fun hasEnoughData()      = frameBuffer.size >= MIN_SCAN_SECONDS * targetFps
    fun isReadyForBP()       = frameBuffer.size >= IDEAL_SCAN_SECONDS * targetFps

    fun reset() {
        frameBuffer.clear()
        filter.reset()
        resetMotionTracking()
    }

    /** Clear motion history without discarding collected frames (used when resuming after pause). */
    fun resetMotionTracking() {
        motionSamples.clear()
        lastFaceX = -1f
        lastFaceY = -1f
    }

    // ── CHROM core ────────────────────────────────────────────────────────────

    /**
     * CHROM method on a fixed-size window of R/G/B samples.
     * Returns dominant frequency in BPM, or null if no clear peak.
     */
    private fun chromBpm(r: DoubleArray, g: DoubleArray, b: DoubleArray): Double? {
        if (r.size < targetFps * 5) return null

        val rN = normChannel(r)
        val gN = normChannel(g)
        val bN = normChannel(b)

        // CHROM projection: Xs = 3R-2G, Ys = 1.5R+G-1.5B
        val xs = DoubleArray(rN.size) { 3.0 * rN[it] - 2.0 * gN[it] }
        val ys = DoubleArray(rN.size) { 1.5 * rN[it] + gN[it] - 1.5 * bN[it] }

        val stdXs = std(xs); val stdYs = std(ys)
        val alpha = if (stdYs > 1e-6) stdXs / stdYs else 1.0
        val chrom = DoubleArray(xs.size) { xs[it] - alpha * ys[it] }

        // Detrend + bandpass filter (zero-phase)
        val detrended = Detrending.detrend(chrom)
        val filtered  = filter.filterSignal(detrended)

        // FFT — find dominant peak in HR band
        val spectrum = FftAnalyzer.powerSpectrum(filtered, targetFps.toDouble())
        val hrBand   = spectrum.filter { it.first in HR_LOW_HZ..HR_HIGH_HZ }
        if (hrBand.isEmpty()) return null

        // Find top 3 peaks, pick the one most consistent with 60-100 BPM resting range
        val sorted = hrBand.sortedByDescending { it.second }
        val top3   = sorted.take(3)

        // Prefer peaks in the 50-110 BPM resting range
        val restingPeak = top3.firstOrNull { it.first * 60 in 50.0..110.0 }
        val chosenFreq  = (restingPeak ?: top3.first()).first

        val bpm = chosenFreq * 60.0
        return if (bpm in 40.0..200.0) bpm else null
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun normChannel(ch: DoubleArray): DoubleArray {
        val mean = ch.average().coerceAtLeast(1.0)
        return DoubleArray(ch.size) { ch[it] / mean - 1.0 }
    }

    private fun std(arr: DoubleArray): Double {
        val m = arr.average()
        return sqrt(arr.sumOf { (it - m).pow(2) } / arr.size)
    }

    private fun variance(arr: DoubleArray): Double {
        val m = arr.average()
        return arr.sumOf { (it - m).pow(2) } / arr.size
    }

    private fun assessLighting(g: Double) = when {
        g < 30  -> 0.2f
        g < 60  -> 0.6f
        g < 200 -> 1.0f
        g < 230 -> 0.6f
        else    -> 0.2f
    }

    private fun estimatePTT(a: DoubleArray, b: DoubleArray): Double? {
        if (a.size < 60) return null
        val n = minOf(a.size, b.size)
        val minLag = 2   // ignore 1-frame artefact when ROIs are still correlated
        val maxLag = (targetFps * 0.4).toInt().coerceAtLeast(minLag + 1)
        var best = Double.MIN_VALUE
        var lag = 0
        for (l in minLag..maxLag) {
            val c = (0 until n - l).sumOf { a[it] * b[it + l] }
            if (c > best) { best = c; lag = l }
        }
        return if (lag < minLag) null else lag.toDouble() / targetFps * 1000.0
    }
}
