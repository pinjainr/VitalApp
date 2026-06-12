package com.vitals.app.model

data class VitalSigns(
    val heartRateBpm: Int,
    val heartRateConfidence: Float,   // 0.0 – 1.0
    val systolicBp: Int?,             // null if not available
    val diastolicBp: Int?,
    val bpConfidence: Float?,
    val scanDurationSeconds: Int,
    val timestamp: Long = System.currentTimeMillis()
) {
    val heartRateCategory: HrCategory get() = when {
        heartRateBpm < 50  -> HrCategory.LOW
        heartRateBpm < 60  -> HrCategory.BRADYCARDIA
        heartRateBpm <= 100 -> HrCategory.NORMAL
        heartRateBpm <= 120 -> HrCategory.ELEVATED
        else               -> HrCategory.HIGH
    }

    val bpCategory: BpCategory? get() {
        val sys = systolicBp ?: return null
        val dia = diastolicBp ?: return null
        return when {
            sys < 90  || dia < 60  -> BpCategory.LOW
            sys < 120 && dia < 80  -> BpCategory.NORMAL
            sys < 130 && dia < 80  -> BpCategory.ELEVATED
            sys < 140 || dia < 90  -> BpCategory.HIGH_STAGE1
            else                   -> BpCategory.HIGH_STAGE2
        }
    }
}

enum class HrCategory(val label: String, val colorRes: Int) {
    LOW("Low", android.R.color.holo_blue_light),
    BRADYCARDIA("Bradycardia", android.R.color.holo_orange_light),
    NORMAL("Normal", android.R.color.holo_green_light),
    ELEVATED("Elevated", android.R.color.holo_orange_dark),
    HIGH("High", android.R.color.holo_red_light)
}

enum class BpCategory(val label: String) {
    LOW("Low"),
    NORMAL("Normal"),
    ELEVATED("Elevated"),
    HIGH_STAGE1("High – Stage 1"),
    HIGH_STAGE2("High – Stage 2")
}

data class ScanFrame(
    val rMean: Double,
    val gMean: Double,
    val bMean: Double,
    /** Upper-face green mean — used for BP pulse transit time only */
    val foreheadG: Double = gMean,
    /** Cheek green mean — used for BP pulse transit time only */
    val cheekG: Double = gMean,
    val timestamp: Long = System.currentTimeMillis()
)

data class SignalQuality(
    val motionScore: Float,    // 0=lots of motion, 1=still
    val lightingScore: Float,  // 0=too dark/bright, 1=good
    val faceScore: Float,      // 0=no face / bad ROIs, 1=clear face
    val signalScore: Float = 1.0f, // 0=no pulse, 1=good detrended pulse amplitude
    val overallGood: Boolean = motionScore > 0.4f && lightingScore > 0.5f &&
        faceScore > 0.7f && signalScore > 0.5f
)
