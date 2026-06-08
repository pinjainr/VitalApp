package com.vitals.app.processing

import kotlin.math.*

/**
 * 2nd-order Butterworth bandpass IIR filter (bilinear transform).
 * Two cascaded biquad sections for better roll-off.
 */
class ButterworthFilter(
    private val sampleRate: Double,
    private val lowCutHz: Double,
    private val highCutHz: Double
) {
    // Biquad section 1 (highpass)
    private var b0h = 0.0; private var b1h = 0.0; private var b2h = 0.0
    private var a1h = 0.0; private var a2h = 0.0
    private var x1h = 0.0; private var x2h = 0.0
    private var y1h = 0.0; private var y2h = 0.0

    // Biquad section 2 (lowpass)
    private var b0l = 0.0; private var b1l = 0.0; private var b2l = 0.0
    private var a1l = 0.0; private var a2l = 0.0
    private var x1l = 0.0; private var x2l = 0.0
    private var y1l = 0.0; private var y2l = 0.0

    init { design() }

    private fun design() {
        val nyq = sampleRate / 2.0

        // ── Highpass at lowCutHz ──────────────────────────────────────
        val wh = tan(PI * lowCutHz / sampleRate)
        val norm1 = 1.0 / (1.0 + sqrt(2.0) * wh + wh * wh)
        b0h = norm1;          b1h = -2.0 * norm1;      b2h = norm1
        a1h = 2.0 * (wh * wh - 1.0) * norm1
        a2h = (1.0 - sqrt(2.0) * wh + wh * wh) * norm1

        // ── Lowpass at highCutHz ──────────────────────────────────────
        val wl = tan(PI * highCutHz / sampleRate)
        val norm2 = 1.0 / (1.0 + sqrt(2.0) * wl + wl * wl)
        b0l = wl * wl * norm2; b1l = 2.0 * wl * wl * norm2; b2l = b0l
        a1l = 2.0 * (wl * wl - 1.0) * norm2
        a2l = (1.0 - sqrt(2.0) * wl + wl * wl) * norm2
    }

    fun filter(input: Double): Double {
        // Highpass stage
        val hp = b0h * input + b1h * x1h + b2h * x2h - a1h * y1h - a2h * y2h
        x2h = x1h; x1h = input; y2h = y1h; y1h = hp
        // Lowpass stage
        val lp = b0l * hp + b1l * x1l + b2l * x2l - a1l * y1l - a2l * y2l
        x2l = x1l; x1l = hp; y2l = y1l; y1l = lp
        return lp
    }

    fun filterSignal(signal: DoubleArray): DoubleArray {
        reset()
        // Forward pass
        val fwd = DoubleArray(signal.size) { filter(signal[it]) }
        // Reverse pass (zero-phase, equivalent to filtfilt)
        reset()
        val rev = DoubleArray(signal.size) { filter(fwd[signal.size - 1 - it]) }
        return DoubleArray(signal.size) { rev[signal.size - 1 - it] }
    }

    fun reset() {
        x1h=0.0;x2h=0.0;y1h=0.0;y2h=0.0
        x1l=0.0;x2l=0.0;y1l=0.0;y2l=0.0
    }
}

object Detrending {
    fun detrend(signal: DoubleArray, windowSize: Int = 64): DoubleArray {
        val trend = DoubleArray(signal.size)
        for (i in signal.indices) {
            val start = maxOf(0, i - windowSize / 2)
            val end   = minOf(signal.size, i + windowSize / 2)
            trend[i]  = signal.slice(start until end).average()
        }
        return DoubleArray(signal.size) { signal[it] - trend[it] }
    }

    fun normalize(signal: DoubleArray): DoubleArray {
        val mean = signal.average()
        val std  = sqrt(signal.map { (it - mean).pow(2) }.average())
        return if (std == 0.0) signal else DoubleArray(signal.size) { (signal[it] - mean) / std }
    }
}

object FftAnalyzer {
    fun dominantFrequency(signal: DoubleArray, sampleRate: Double, minHz: Double, maxHz: Double): Double {
        val pairs = powerSpectrum(signal, sampleRate)
        return pairs.filter { it.first in minHz..maxHz }.maxByOrNull { it.second }?.first ?: 0.0
    }

    fun powerSpectrum(signal: DoubleArray, sampleRate: Double): List<Pair<Double, Double>> {
        val n      = nextPow2(signal.size)
        val padded = DoubleArray(n) { if (it < signal.size) signal[it] * hamming(it, signal.size) else 0.0 }
        val real   = padded.copyOf()
        val imag   = DoubleArray(n)
        fft(real, imag)
        return (0 until n / 2).map { k ->
            Pair(k * sampleRate / n, sqrt(real[k].pow(2) + imag[k].pow(2)))
        }
    }

    private fun hamming(i: Int, n: Int) = 0.54 - 0.46 * cos(2 * PI * i / (n - 1))
    private fun nextPow2(n: Int): Int { var p = 1; while (p < n) p = p shl 1; return p }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len; val wRe = cos(ang); val wIm = sin(ang)
            var i = 0
            while (i < n) {
                var cRe = 1.0; var cIm = 0.0
                for (k in 0 until len / 2) {
                    val uR = re[i+k]; val uI = im[i+k]
                    val vR = re[i+k+len/2]*cRe - im[i+k+len/2]*cIm
                    val vI = re[i+k+len/2]*cIm + im[i+k+len/2]*cRe
                    re[i+k]=uR+vR; im[i+k]=uI+vI; re[i+k+len/2]=uR-vR; im[i+k+len/2]=uI-vI
                    val t = cRe*wRe - cIm*wIm; cIm = cRe*wIm + cIm*wRe; cRe = t
                }
                i += len
            }
            len = len shl 1
        }
    }
}
