package com.vitals.app.camera

import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark

/**
 * ROI layout:
 *  - FH: forehead (BP)
 *  - HR left/right: cheek band below glasses (CHROM heart rate)
 *  - L/R: small patches inside HR band, flanking nose just below it (BP PTT)
 */
data class FaceRoiSet(
    val hrLeft: Rect,
    val hrRight: Rect,
    val forehead: Rect,
    val leftCheek: Rect,
    val rightCheek: Rect,
    val valid: Boolean
) {
    val hrTop: Int get() = minOf(hrLeft.top, hrRight.top)
    val hrBottom: Int get() = maxOf(hrLeft.bottom, hrRight.bottom)
}

data class FrameSample(
    val rMean: Double,
    val gMean: Double,
    val bMean: Double,
    val foreheadG: Double,
    val cheekG: Double,
    val roisValid: Boolean,
    val pulseWarmingUp: Boolean = false,
    val smoothedPulseStd: Double = 0.0,
    val signalLatchedGood: Boolean = false,
    val signalStable: Boolean = false
)

class FaceRoiExtractor {

    companion object {
        private const val EMA_ALPHA = 0.28f
        private const val PATCH_FRAC = 0.20f
        private const val FOREHEAD_LIFT = 0.20f
        private const val BELOW_EYE_FRAC = 0.14f   // HR starts below glasses
        private const val BELOW_NOSE_FRAC = 0.05f  // L/R centre just under nose
        private const val NOSE_SIDE_FRAC = 0.20f   // L/R horizontal offset from nose
        private const val NOSE_CLEARANCE = 0.10f
        private const val BP_PATCH_W_FRAC = 0.14f
        private const val BP_PATCH_H_FRAC = 0.11f
    }

    private var smoothL = -1f
    private var smoothT = -1f
    private var smoothR = -1f
    private var smoothB = -1f

    fun reset() {
        smoothL = -1f; smoothT = -1f; smoothR = -1f; smoothB = -1f
    }

    fun smoothFaceBox(raw: Rect): Rect {
        if (smoothL < 0) {
            smoothL = raw.left.toFloat(); smoothT = raw.top.toFloat()
            smoothR = raw.right.toFloat(); smoothB = raw.bottom.toFloat()
        } else {
            smoothL += EMA_ALPHA * (raw.left - smoothL)
            smoothT += EMA_ALPHA * (raw.top - smoothT)
            smoothR += EMA_ALPHA * (raw.right - smoothR)
            smoothB += EMA_ALPHA * (raw.bottom - smoothB)
        }
        return Rect(smoothL.toInt(), smoothT.toInt(), smoothR.toInt(), smoothB.toInt())
    }

    fun buildRois(face: Face, smoothed: Rect, analysisW: Int, analysisH: Int): FaceRoiSet {
        val fw = smoothed.width().toFloat().coerceAtLeast(1f)
        val fh = smoothed.height().toFloat().coerceAtLeast(1f)

        val (hrTop, hrBottom) = hrBandVertical(face, smoothed, fh)
        val hrLeft  = hrStrip(smoothed, face, hrTop, hrBottom, leftSide = true,  analysisW, analysisH)
        val hrRight = hrStrip(smoothed, face, hrTop, hrBottom, leftSide = false, analysisW, analysisH)

        val forehead = foreheadFromEyes(face, fw, fh, analysisW, analysisH)
            ?: rectFromFrac(smoothed, 0.05f, 0.22f, 0.32f, 0.68f, analysisW, analysisH)

        val leftCheek  = bpPatchInsideHr(smoothed, fw, fh, hrTop, hrBottom, leftSide = true,  face, analysisW, analysisH)
        val rightCheek = bpPatchInsideHr(smoothed, fw, fh, hrTop, hrBottom, leftSide = false, face, analysisW, analysisH)

        val valid = roisSeparated(forehead, leftCheek, rightCheek, hrLeft, hrRight, hrTop, hrBottom, smoothed)
        return FaceRoiSet(hrLeft, hrRight, forehead, leftCheek, rightCheek, valid)
    }

    /** HR band vertical extent: below eye/glasses line, down through upper-mid cheek. */
    private fun hrBandVertical(face: Face, smoothed: Rect, fh: Float): Pair<Int, Int> {
        val leftEye  = face.getLandmark(FaceLandmark.LEFT_EYE)
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)
        val nose     = face.getLandmark(FaceLandmark.NOSE_BASE)

        var hrTop = (smoothed.top + fh * 0.50f).toInt()
        if (leftEye != null && rightEye != null) {
            val eyeLine = (leftEye.position.y + rightEye.position.y) / 2f
            hrTop = maxOf(hrTop, (eyeLine + fh * BELOW_EYE_FRAC).toInt())
        }

        var hrBottom = (smoothed.top + fh * 0.70f).toInt()
        if (nose != null) {
            hrBottom = maxOf(hrBottom, (nose.position.y + fh * 0.12f).toInt())
        }

        hrBottom = maxOf(hrBottom, hrTop + (fh * 0.12f).toInt().coerceAtLeast(8))
        return hrTop to hrBottom
    }

    private fun hrStrip(
        smoothed: Rect, face: Face, hrTop: Int, hrBottom: Int,
        leftSide: Boolean, imgW: Int, imgH: Int
    ): Rect {
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)
        val fw = smoothed.width().toFloat()

        val base = if (leftSide) {
            Rect(
                smoothed.left + (fw * 0.05f).toInt(),
                hrTop,
                smoothed.left + (fw * 0.40f).toInt(),
                hrBottom
            )
        } else {
            Rect(
                smoothed.left + (fw * 0.60f).toInt(),
                hrTop,
                smoothed.left + (fw * 0.95f).toInt(),
                hrBottom
            )
        }

        if (nose == null) return clampRect(base, imgW, imgH)

        val noseX = nose.position.x
        return if (leftSide) {
            val inner = (noseX - fw * NOSE_CLEARANCE).toInt()
            clampRect(Rect(base.left, base.top, minOf(base.right, inner), base.bottom), imgW, imgH)
        } else {
            val inner = (noseX + fw * NOSE_CLEARANCE).toInt()
            clampRect(Rect(maxOf(base.left, inner), base.top, base.right, base.bottom), imgW, imgH)
        }
    }

    /** L/R BP patch inside HR band, centred just below nose, flanking nose bridge. */
    private fun bpPatchInsideHr(
        smoothed: Rect, fw: Float, fh: Float, hrTop: Int, hrBottom: Int,
        leftSide: Boolean, face: Face, imgW: Int, imgH: Int
    ): Rect {
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)

        val patchW = (fw * BP_PATCH_W_FRAC).toInt().coerceAtLeast(8)
        val patchH = (fh * BP_PATCH_H_FRAC).toInt().coerceAtLeast(8)

        val centerY = if (nose != null) {
            (nose.position.y + fh * BELOW_NOSE_FRAC).coerceIn(
                hrTop + patchH / 2f,
                hrBottom - patchH / 2f
            )
        } else {
            (hrTop + hrBottom) / 2f
        }

        val centerX = if (nose != null) {
            if (leftSide) nose.position.x - fw * NOSE_SIDE_FRAC
            else nose.position.x + fw * NOSE_SIDE_FRAC
        } else if (leftSide) {
            smoothed.left + fw * 0.30f
        } else {
            smoothed.left + fw * 0.70f
        }

        return clampRect(
            Rect(
                (centerX - patchW / 2f).toInt(),
                (centerY - patchH / 2f).toInt(),
                (centerX + patchW / 2f).toInt(),
                (centerY + patchH / 2f).toInt()
            ),
            imgW, imgH
        )
    }

    private fun foreheadFromEyes(
        face: Face, fw: Float, fh: Float, imgW: Int, imgH: Int
    ): Rect? {
        val leftEye  = face.getLandmark(FaceLandmark.LEFT_EYE)  ?: return null
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE) ?: return null

        val midX = (leftEye.position.x + rightEye.position.x) / 2f
        val midY = (leftEye.position.y + rightEye.position.y) / 2f - fh * FOREHEAD_LIFT

        val patchW = (fw * PATCH_FRAC).toInt().coerceAtLeast(8)
        val patchH = (fh * PATCH_FRAC * 0.75f).toInt().coerceAtLeast(8)

        return clampRect(
            Rect(
                (midX - patchW / 2).toInt(),
                (midY - patchH / 2).toInt(),
                (midX + patchW / 2).toInt(),
                (midY + patchH / 2).toInt()
            ),
            imgW, imgH
        )
    }

    private fun rectFromFrac(
        face: Rect, topF: Float, botF: Float, leftF: Float, rightF: Float,
        imgW: Int, imgH: Int
    ): Rect {
        val l = face.left + (face.width() * leftF).toInt()
        val r = face.left + (face.width() * rightF).toInt()
        val t = face.top + (face.height() * topF).toInt()
        val b = face.top + (face.height() * botF).toInt()
        return clampRect(Rect(l, t, r, b), imgW, imgH)
    }

    private fun clampRect(r: Rect, imgW: Int, imgH: Int): Rect {
        if (imgW <= 0 || imgH <= 0) return Rect(0, 0, 1, 1)
        val left = r.left.coerceIn(0, imgW - 1)
        val top = r.top.coerceIn(0, imgH - 1)
        val right = r.right.coerceIn((left + 1).coerceAtMost(imgW), imgW)
        val bottom = r.bottom.coerceIn((top + 1).coerceAtMost(imgH), imgH)
        return Rect(left, top, right, bottom)
    }

    private fun roisSeparated(
        forehead: Rect, left: Rect, right: Rect,
        hrLeft: Rect, hrRight: Rect, hrTop: Int, hrBottom: Int, face: Rect
    ): Boolean {
        if (forehead.width() < 4 || left.width() < 4 || right.width() < 4) return false
        if (hrLeft.width() < 4 || hrRight.width() < 4) return false
        if (left.right > right.left - 4) return false
        if (Rect.intersects(forehead, left) || Rect.intersects(forehead, right)) return false
        if (Rect.intersects(forehead, hrLeft) || Rect.intersects(forehead, hrRight)) return false

        // L/R must sit inside HR band (not below it)
        if (left.top < hrTop - 2 || left.bottom > hrBottom + 2) return false
        if (right.top < hrTop - 2 || right.bottom > hrBottom + 2) return false

        // HR must start below forehead
        if (hrTop < forehead.bottom + 2) return false

        val fh = face.height().toFloat().coerceAtLeast(1f)
        if (forehead.bottom > face.top + fh * 0.30f) return false
        return true
    }
}
