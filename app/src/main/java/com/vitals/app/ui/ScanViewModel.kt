package com.vitals.app.ui

import android.app.Application
import android.graphics.Rect
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.vitals.app.camera.CameraCoordinateMapper
import com.vitals.app.camera.FaceRoiSet
import com.vitals.app.camera.RppgAnalyzer
import com.vitals.app.model.ScanFrame
import com.vitals.app.model.SignalQuality
import com.vitals.app.model.VitalSigns
import com.vitals.app.processing.SignalProcessor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

sealed class ScanState {
    object Ready          : ScanState()
    object WaitingForFace : ScanState()
    data class Stabilizing(val stableFrames: Int, val requiredFrames: Int) : ScanState()
    object SignalLost     : ScanState()
    object Paused         : ScanState()
    data class Phase1(val elapsed: Int, val total: Int, val liveHr: Int?) : ScanState()
    data class Phase1Done(val hr: Int) : ScanState()
    data class Phase2(val elapsed: Int, val total: Int, val hr: Int, val sys: Int?, val dia: Int?) : ScanState()
    data class Phase2Done(val hr: Int, val sys: Int, val dia: Int) : ScanState()
    object Processing     : ScanState()
    data class Complete(val vitals: VitalSigns) : ScanState()
    data class Error(val message: String) : ScanState()
}

enum class FaceOverlayState { BAD, WARMING, GOOD }

/** Overlay data for debug visualization on camera preview */
data class RoiOverlay(
    val faceBounds: Rect?,
    val rois: FaceRoiSet?,
    val mapper: CameraCoordinateMapper?,
    val state: FaceOverlayState
)

@ExperimentalGetImage
class ScanViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ScanViewModel"
        private const val MIN_SIGNAL_STD = RppgAnalyzer.MIN_PULSE_STD
        private const val MAX_SIGNAL_STD = RppgAnalyzer.MAX_PULSE_STD
        private const val STABLE_FRAMES_REQUIRED = 60
        private const val STABLE_BAD_BEFORE_RESET = 30
        private const val UNSTABLE_FRAMES_BEFORE_RESET = 90
        private const val PAUSED_AFTER_FRAMES = 25
    }

    private val processor = SignalProcessor(targetFps = 30)

    val scanState:     LiveData<ScanState>     get() = _scanState
    val scanProgress:  LiveData<Int>           get() = _scanProgress
    val waveform:      LiveData<FloatArray>    get() = _waveform
    val signalQuality: LiveData<SignalQuality> get() = _signalQuality
    val debugInfo:     LiveData<String>        get() = _debugInfo
    val roiOverlay:    LiveData<RoiOverlay?>    get() = _roiOverlay

    private val _scanState     = MutableLiveData<ScanState>(ScanState.Ready)
    private val _scanProgress  = MutableLiveData(0)
    private val _waveform      = MutableLiveData<FloatArray>()
    private val _signalQuality = MutableLiveData<SignalQuality>()
    private val _debugInfo     = MutableLiveData<String>()
    private val _roiOverlay    = MutableLiveData<RoiOverlay?>()

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var safetyJob: Job? = null
    private var analyzer: RppgAnalyzer? = null

    @Volatile private var scanActive = false
    @Volatile private var phase1Done = false
    @Volatile private var finalizing = false
    @Volatile private var confirmedHR = 0
    @Volatile private var stableFrameCount = 0
    @Volatile private var unstableFrameCount = 0
    @Volatile private var isStabilized = false
    @Volatile private var frameCounter = 0
    @Volatile private var badStableFrames = 0

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.15f)
            .build()
    )

    fun startScan() {
        safetyJob?.cancel()
        processor.reset()
        // Keep greenHistory + signal latch from pre-scan — don't resetTracking()
        scanActive = true
        phase1Done = false
        finalizing = false
        confirmedHR = 0
        stableFrameCount = 0
        unstableFrameCount = 0
        badStableFrames = 0
        isStabilized = false
        frameCounter = 0
        _scanProgress.value = 0
        _scanState.value = ScanState.WaitingForFace
        safetyJob = viewModelScope.launch {
            delay(120_000)
            if (scanActive) finalize()
        }
    }

    fun stopScan() {
        safetyJob?.cancel()
        scanActive = false
        finalizing = false
        phase1Done = false
        isStabilized = false
        stableFrameCount = 0
        unstableFrameCount = 0
        processor.reset()
        analyzer?.resetTracking()
        _scanProgress.value = 0
        _roiOverlay.value = null
        _scanState.value = ScanState.Ready
    }

    fun bindCamera(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: androidx.lifecycle.LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider
    ) {
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(surfaceProvider) }

        val rppgAnalyzer = RppgAnalyzer(processor, faceDetector, isFrontCamera = true) {
            quality, faceBounds, signalStd, sample, rois, mapper, debugInfo ->

            _debugInfo.postValue(debugInfo)
            _signalQuality.postValue(quality)

            val roisOk = sample?.roisValid == true
            val signalOk = sample?.signalLatchedGood == true &&
                !sample.pulseWarmingUp &&
                signalStd <= MAX_SIGNAL_STD
            val overlayState = when {
                faceBounds == null || sample == null -> FaceOverlayState.BAD
                !roisOk || quality.lightingScore <= 0.5f -> FaceOverlayState.BAD
                quality.motionScore <= 0.35f -> FaceOverlayState.BAD
                sample.pulseWarmingUp -> FaceOverlayState.WARMING
                sample.signalLatchedGood -> FaceOverlayState.GOOD
                else -> FaceOverlayState.BAD
            }
            _roiOverlay.postValue(RoiOverlay(faceBounds, rois, mapper, overlayState))

            if (!scanActive) return@RppgAnalyzer

            frameCounter++

            if (faceBounds == null || sample == null) {
                if (isStabilized) {
                    processor.reset()
                    phase1Done = false
                    isStabilized = false
                    confirmedHR = 0
                }
                stableFrameCount = 0
                unstableFrameCount = 0
                _scanState.postValue(ScanState.WaitingForFace)
                return@RppgAnalyzer
            }

            if (!isStabilized) {
                if (signalOk && sample.roisValid) {
                    badStableFrames = 0
                    stableFrameCount++
                    _scanState.postValue(ScanState.Stabilizing(stableFrameCount, STABLE_FRAMES_REQUIRED))
                    if (stableFrameCount >= STABLE_FRAMES_REQUIRED) {
                        isStabilized = true
                        unstableFrameCount = 0
                        processor.reset()
                        Log.d(TAG, "✅ Stabilised — collecting with multi-ROI")
                    }
                } else {
                    badStableFrames++
                    if (badStableFrames >= STABLE_BAD_BEFORE_RESET) {
                        stableFrameCount = 0
                        badStableFrames = 0
                    }
                    _scanState.postValue(ScanState.Stabilizing(stableFrameCount, STABLE_FRAMES_REQUIRED))
                }
                return@RppgAnalyzer
            }

            // Mid-scan: pause collection on brief dips — don't reset buffer immediately
            if (!signalOk || !sample.roisValid) {
                unstableFrameCount++
                when {
                    unstableFrameCount >= UNSTABLE_FRAMES_BEFORE_RESET -> {
                        Log.d(TAG, "❌ Signal/ROI lost — re-stabilising")
                        processor.reset()
                        phase1Done = false
                        confirmedHR = 0
                        isStabilized = false
                        stableFrameCount = 0
                        unstableFrameCount = 0
                        badStableFrames = 0
                        _scanState.postValue(ScanState.SignalLost)
                    }
                    unstableFrameCount >= PAUSED_AFTER_FRAMES -> {
                        _scanState.postValue(ScanState.Paused)
                    }
                }
                return@RppgAnalyzer
            }

            unstableFrameCount = 0
            if (_scanState.value is ScanState.Paused) {
                restoreScanPhaseState(processor.getBufferedSeconds())
            }
            val cx = faceBounds.centerX().toFloat()
            val cy = faceBounds.centerY().toFloat()
            processor.addFrame(
                ScanFrame(sample.rMean, sample.gMean, sample.bMean, sample.foreheadG, sample.cheekG),
                cx, cy
            )

            if (frameCounter % 15 == 0) {
                _waveform.postValue(processor.getWaveformForDisplay(8))
            }

            val elapsed = processor.getBufferedSeconds()

            if (phase1Done) {
                if (!processor.isReadyForBP()) {
                    val bpElapsed = elapsed - SignalProcessor.MIN_SCAN_SECONDS
                    val bpRequired = SignalProcessor.IDEAL_SCAN_SECONDS - SignalProcessor.MIN_SCAN_SECONDS
                    val pct = 50 + ((bpElapsed.toFloat() / bpRequired) * 50).toInt().coerceIn(0, 49)
                    _scanProgress.postValue(pct)
                    _scanState.postValue(ScanState.Phase2(bpElapsed, bpRequired, confirmedHR, null, null))
                } else if (!finalizing) {
                    finalize()
                }
                return@RppgAnalyzer
            }

            val pct = ((elapsed.toFloat() / SignalProcessor.MIN_SCAN_SECONDS) * 50).toInt().coerceIn(0, 49)
            _scanProgress.postValue(pct)
            _scanState.postValue(ScanState.Phase1(elapsed, SignalProcessor.MIN_SCAN_SECONDS, null))

            if (processor.hasEnoughData() && !phase1Done && !finalizing && frameCounter % 90 == 0) {
                val hrResult = processor.estimateHeartRateWithConfidence()
                if (hrResult != null && hrResult.first in 40.0..200.0) {
                    confirmedHR = hrResult.first.toInt()
                    phase1Done = true
                    Log.d(TAG, "✅ Phase 1: $confirmedHR BPM")
                    viewModelScope.launch {
                        _scanProgress.postValue(50)
                        _scanState.postValue(ScanState.Phase1Done(confirmedHR))
                        delay(1500)
                        if (scanActive) {
                            _scanState.postValue(ScanState.Phase2(
                                0, SignalProcessor.IDEAL_SCAN_SECONDS - SignalProcessor.MIN_SCAN_SECONDS,
                                confirmedHR, null, null
                            ))
                        }
                    }
                }
            }
        }

        analyzer = rppgAnalyzer

        val imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(cameraExecutor, rppgAnalyzer) }

        try {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(
                lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, imageAnalysis
            )
        } catch (e: Exception) {
            _scanState.postValue(ScanState.Error("Camera error: ${e.message}"))
        }
    }

    private fun restoreScanPhaseState(elapsed: Int) {
        if (phase1Done) {
            val bpElapsed = elapsed - SignalProcessor.MIN_SCAN_SECONDS
            val bpRequired = SignalProcessor.IDEAL_SCAN_SECONDS - SignalProcessor.MIN_SCAN_SECONDS
            _scanState.postValue(ScanState.Phase2(bpElapsed.coerceAtLeast(0), bpRequired, confirmedHR, null, null))
        } else {
            _scanState.postValue(ScanState.Phase1(elapsed, SignalProcessor.MIN_SCAN_SECONDS, null))
        }
    }

    private fun finalize() {
        if (finalizing) return
        finalizing = true
        scanActive = false
        safetyJob?.cancel()

        viewModelScope.launch {
            _scanState.postValue(ScanState.Processing)
            delay(500)

            val hrResult = processor.estimateHeartRateWithConfidence()
            if (hrResult == null) {
                finalizing = false
                _scanState.postValue(ScanState.Error(
                    "Could not measure heart rate.\nEnsure good lighting and hold still."
                ))
                return@launch
            }

            val (bpm, hrConf) = hrResult
            val bp = processor.estimateBloodPressure()

            if (bp != null) {
                _scanState.postValue(ScanState.Phase2Done(bpm.toInt(), bp.first, bp.second))
                delay(2000)
            }

            _scanState.postValue(ScanState.Complete(VitalSigns(
                heartRateBpm = bpm.toInt(),
                heartRateConfidence = hrConf,
                systolicBp = bp?.first,
                diastolicBp = bp?.second,
                bpConfidence = if (bp != null) 0.4f else null,
                scanDurationSeconds = processor.getBufferedSeconds()
            )))
        }
    }

    override fun onCleared() {
        super.onCleared()
        cameraExecutor.shutdown()
        faceDetector.close()
    }
}
