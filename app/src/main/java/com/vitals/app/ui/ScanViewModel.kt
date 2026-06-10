package com.vitals.app.ui

import android.app.Application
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
import com.vitals.app.camera.RppgAnalyzer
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
    /** Signal present but unstable — shows countdown to stabilise */
    data class Stabilizing(val stableFrames: Int, val requiredFrames: Int) : ScanState()
    /** Signal lost mid-scan — buffer cleared, restarting */
    object SignalLost     : ScanState()
    data class Phase1(val elapsed: Int, val total: Int, val liveHr: Int?) : ScanState()
    data class Phase1Done(val hr: Int) : ScanState()
    data class Phase2(val elapsed: Int, val total: Int, val hr: Int, val sys: Int?, val dia: Int?) : ScanState()
    data class Phase2Done(val hr: Int, val sys: Int, val dia: Int) : ScanState()
    object Processing     : ScanState()
    data class Complete(val vitals: VitalSigns) : ScanState()
    data class Error(val message: String) : ScanState()
}

@ExperimentalGetImage
class ScanViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ScanViewModel"

        // Signal must be above this stddev to be considered stable
        private const val MIN_SIGNAL_STD = 0.5

        // Must have this many consecutive stable frames before we start accepting data
        // 60 frames = 2 seconds at 30fps — ensures face/device is truly steady
        private const val STABLE_FRAMES_REQUIRED = 60

        // If signal drops below threshold for this many frames mid-scan, reset buffer
        private const val UNSTABLE_FRAMES_BEFORE_RESET = 45  // 1.5s
    }

    private val processor = SignalProcessor(targetFps = 30)

    val scanState:     LiveData<ScanState>     get() = _scanState
    val scanProgress:  LiveData<Int>           get() = _scanProgress
    val waveform:      LiveData<FloatArray>    get() = _waveform
    val signalQuality: LiveData<SignalQuality> get() = _signalQuality
    val debugInfo:     LiveData<String>        get() = _debugInfo

    private val _scanState     = MutableLiveData<ScanState>(ScanState.Ready)
    private val _scanProgress  = MutableLiveData(0)
    private val _waveform      = MutableLiveData<FloatArray>()
    private val _signalQuality = MutableLiveData<SignalQuality>()
    private val _debugInfo     = MutableLiveData<String>()

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var safetyJob: Job? = null

    @Volatile private var scanActive      = false
    @Volatile private var phase1Done      = false
    @Volatile private var finalizing      = false
    @Volatile private var confirmedHR     = 0

    // Stability tracking
    @Volatile private var stableFrameCount   = 0   // consecutive frames with good signal
    @Volatile private var unstableFrameCount = 0   // consecutive frames with bad signal mid-scan
    @Volatile private var isStabilized       = false // true once we've hit STABLE_FRAMES_REQUIRED
    @Volatile private var frameCounter       = 0   // for throttling HR estimates

    private var analyzerRef: RppgAnalyzer? = null

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.15f)
            .build()
    )

    // ── Public API ────────────────────────────────────────────────────────────

    fun startScan() {
        safetyJob?.cancel()
        processor.reset()
        scanActive        = true
        phase1Done        = false
        finalizing        = false
        confirmedHR       = 0
        stableFrameCount  = 0
        unstableFrameCount = 0
        isStabilized      = false
        frameCounter      = 0
        _scanProgress.value = 0
        _scanState.value  = ScanState.WaitingForFace

        safetyJob = viewModelScope.launch {
            delay(120_000)
            if (scanActive) finalize()
        }
    }

    fun stopScan() {
        safetyJob?.cancel()
        scanActive         = false
        finalizing         = false
        phase1Done         = false
        isStabilized       = false
        stableFrameCount   = 0
        unstableFrameCount = 0
        processor.reset()
        _scanProgress.value = 0
        _scanState.value   = ScanState.Ready
    }

    // ── Camera binding ────────────────────────────────────────────────────────

    fun bindCamera(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: androidx.lifecycle.LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider
    ) {
        val preview = Preview.Builder().build()
            .also { it.setSurfaceProvider(surfaceProvider) }

        val analyzer = RppgAnalyzer(processor, faceDetector) { _, _, quality, faceBounds, signalStd, debugInfo ->

            _debugInfo.postValue(debugInfo)
            _signalQuality.postValue(quality)

            if (!scanActive) return@RppgAnalyzer

            frameCounter++

            // ── No face ───────────────────────────────────────────────────
            if (faceBounds == null) {
                // Face lost — reset everything, user must stabilise again
                if (isStabilized) {
                    Log.d(TAG, "Face lost mid-scan — resetting buffer")
                    processor.reset()
                    phase1Done         = false
                    isStabilized       = false
                    confirmedHR        = 0
                }
                stableFrameCount   = 0
                unstableFrameCount = 0
                _scanState.postValue(ScanState.WaitingForFace)
                return@RppgAnalyzer
            }

            val signalOk = signalStd >= MIN_SIGNAL_STD

            // ── Not yet stabilised — count stable frames ───────────────────
            if (!isStabilized) {
                if (signalOk) {
                    stableFrameCount++
                    _scanState.postValue(ScanState.Stabilizing(stableFrameCount, STABLE_FRAMES_REQUIRED))
                    Log.d(TAG, "Stabilizing: $stableFrameCount / $STABLE_FRAMES_REQUIRED (σ=${"%.2f".format(signalStd)})")

                    if (stableFrameCount >= STABLE_FRAMES_REQUIRED) {
                        // Stable! Start accepting frames
                        isStabilized       = true
                        unstableFrameCount = 0
                        processor.reset()   // clear any frames collected before stable
                        Log.d(TAG, "✅ Signal stabilised — starting data collection")
                    }
                } else {
                    // Signal not good — reset counter, keep waiting
                    if (stableFrameCount > 0) {
                        Log.d(TAG, "Stability broken (σ=${"%.2f".format(signalStd)}) — resetting counter")
                    }
                    stableFrameCount = 0
                    _scanState.postValue(ScanState.Stabilizing(0, STABLE_FRAMES_REQUIRED))
                }
                return@RppgAnalyzer
            }

            // ── Stabilised — check if signal drops mid-scan ────────────────
            if (!signalOk) {
                unstableFrameCount++
                Log.d(TAG, "Unstable mid-scan: $unstableFrameCount / $UNSTABLE_FRAMES_BEFORE_RESET (σ=${"%.2f".format(signalStd)})")

                if (unstableFrameCount >= UNSTABLE_FRAMES_BEFORE_RESET) {
                    // Signal lost too long — clear buffer, go back to stabilising
                    Log.d(TAG, "❌ Signal lost mid-scan — clearing buffer and re-stabilising")
                    processor.reset()
                    phase1Done         = false
                    confirmedHR        = 0
                    isStabilized       = false
                    stableFrameCount   = 0
                    unstableFrameCount = 0
                    _scanState.postValue(ScanState.SignalLost)
                } else {
                    // Short instability — hold current state, don't add frame
                }
                return@RppgAnalyzer
            }

            // ── Signal is stable and good — accept this frame ──────────────
            unstableFrameCount = 0
            val cx = faceBounds.centerX().toFloat()
            val cy = faceBounds.centerY().toFloat()
            analyzerRef?.acceptFrame(analyzerRef!!.lastR, analyzerRef!!.lastG, analyzerRef!!.lastB, cx, cy)

            // Waveform update
            if (frameCounter % 15 == 0) {
                _waveform.postValue(processor.getWaveformForDisplay(8))
            }

            val elapsed = processor.getBufferedSeconds()

            // ── PHASE 2 ───────────────────────────────────────────────────
            if (phase1Done) {
                if (!processor.isReadyForBP()) {
                    val bpElapsed  = elapsed - SignalProcessor.MIN_SCAN_SECONDS
                    val bpRequired = SignalProcessor.IDEAL_SCAN_SECONDS - SignalProcessor.MIN_SCAN_SECONDS
                    val pct = 50 + ((bpElapsed.toFloat() / bpRequired) * 50).toInt().coerceIn(0, 49)
                    _scanProgress.postValue(pct)
                    _scanState.postValue(ScanState.Phase2(bpElapsed, bpRequired, confirmedHR, null, null))
                } else {
                    if (!finalizing) finalize()
                }
                return@RppgAnalyzer
            }

            // ── PHASE 1 ───────────────────────────────────────────────────
            val pct = ((elapsed.toFloat() / SignalProcessor.MIN_SCAN_SECONDS) * 50)
                .toInt().coerceIn(0, 49)
            _scanProgress.postValue(pct)
            _scanState.postValue(ScanState.Phase1(elapsed, SignalProcessor.MIN_SCAN_SECONDS, null))

            // Try to confirm HR once we have enough frames — check every 3s
            if (processor.hasEnoughData() && !phase1Done && !finalizing && frameCounter % 90 == 0) {
                val hrResult = processor.estimateHeartRateWithConfidence()
                if (hrResult != null && hrResult.first in 40.0..200.0) {
                    confirmedHR = hrResult.first.toInt()
                    phase1Done  = true
                    Log.d(TAG, "✅ Phase 1 confirmed: $confirmedHR BPM")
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
                } else {
                    Log.d(TAG, "HR estimate still null after ${elapsed}s — collecting more frames")
                }
            }
        }

        analyzerRef = analyzer

        val imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(cameraExecutor, analyzer) }

        try {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(
                lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, imageAnalysis
            )
        } catch (e: Exception) {
            _scanState.postValue(ScanState.Error("Camera error: ${e.message}"))
        }
    }

    // ── Finalize ──────────────────────────────────────────────────────────────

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
                heartRateBpm        = bpm.toInt(),
                heartRateConfidence = hrConf,
                systolicBp          = bp?.first,
                diastolicBp         = bp?.second,
                bpConfidence        = if (bp != null) 0.4f else null,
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
