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
    object Idle : ScanState()
    object WaitingForFace : ScanState()
    data class Scanning(val secondsElapsed: Int, val secondsRequired: Int) : ScanState()
    // Phase 2: HR done, now collecting BP data
    data class CollectingBP(val heartRate: Int, val secondsElapsed: Int, val secondsRequired: Int) : ScanState()
    object Processing : ScanState()
    data class Complete(val vitals: VitalSigns) : ScanState()
    data class Error(val message: String) : ScanState()
}

@ExperimentalGetImage
class ScanViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ScanViewModel"
    }

    private val processor = SignalProcessor(targetFps = 30)

    private val _scanState     = MutableLiveData<ScanState>(ScanState.Idle)
    val scanState: LiveData<ScanState> = _scanState

    private val _heartRate     = MutableLiveData<Double?>()
    val heartRate: LiveData<Double?> = _heartRate

    private val _signalQuality = MutableLiveData<SignalQuality>()
    val signalQuality: LiveData<SignalQuality> = _signalQuality

    private val _waveform      = MutableLiveData<FloatArray>()
    val waveform: LiveData<FloatArray> = _waveform

    private val _scanProgress  = MutableLiveData(0)
    val scanProgress: LiveData<Int> = _scanProgress

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var timerJob: Job? = null
    private var isScanning = false
    private var autoStopTriggered = false   // prevent calling finalizeResults() twice

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.15f)
            .build()
    )

    fun startScan() {
        processor.reset()
        isScanning = true
        autoStopTriggered = false
        _scanState.value = ScanState.WaitingForFace
        // Auto-stop safety net: kill scan after 65 seconds no matter what
        startAutoStopTimer(65)
    }

    fun stopScan() {
        isScanning = false
        timerJob?.cancel()
        _scanState.value = ScanState.Idle
    }

    private fun finalizeResults() {
        if (autoStopTriggered) return
        autoStopTriggered = true
        isScanning = false
        timerJob?.cancel()

        viewModelScope.launch {
            _scanState.postValue(ScanState.Processing)
            delay(600)

            val hrResult = processor.estimateHeartRateWithConfidence()
            if (hrResult == null) {
                Log.w(TAG, "finalizeResults: no HR result")
                _scanState.postValue(ScanState.Error("Could not detect heart rate. Try again in better lighting."))
                return@launch
            }

            val (bpm, hrConfidence) = hrResult
            val bpResult = processor.estimateBloodPressure()
            Log.d(TAG, "Final: ${bpm.toInt()} BPM | BP: $bpResult")

            val vitals = VitalSigns(
                heartRateBpm        = bpm.toInt(),
                heartRateConfidence = hrConfidence,
                systolicBp          = bpResult?.first,
                diastolicBp         = bpResult?.second,
                bpConfidence        = if (bpResult != null) 0.4f else null,
                scanDurationSeconds = processor.getBufferedSeconds()
            )
            _scanState.postValue(ScanState.Complete(vitals))
        }
    }

    fun bindCamera(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: androidx.lifecycle.LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider
    ) {
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(surfaceProvider)
        }

        val analyzer = RppgAnalyzer(processor, faceDetector) { bpm, confidence, quality, faceBounds ->
            if (!isScanning) return@RppgAnalyzer

            _heartRate.postValue(bpm)
            _signalQuality.postValue(quality)

            if (processor.getFrameCount() % 15 == 0) {
                _waveform.postValue(processor.getWaveformForDisplay(8))
            }

            val elapsed = processor.getBufferedSeconds()

            when {
                faceBounds == null -> {
                    _scanState.postValue(ScanState.WaitingForFace)
                }

                // Phase 1: collecting minimum data for HR (0 → MIN_SCAN_SECONDS)
                !processor.hasEnoughData() -> {
                    val progress = ((elapsed.toFloat() / SignalProcessor.MIN_SCAN_SECONDS) * 100)
                        .toInt().coerceIn(0, 100)
                    _scanProgress.postValue(progress)
                    _scanState.postValue(ScanState.Scanning(elapsed, SignalProcessor.MIN_SCAN_SECONDS))
                }

                // Phase 2: HR ready, collecting extra data for BP (MIN → IDEAL_SCAN_SECONDS)
                !processor.isReadyForBP() -> {
                    val bpElapsed  = elapsed - SignalProcessor.MIN_SCAN_SECONDS
                    val bpRequired = SignalProcessor.IDEAL_SCAN_SECONDS - SignalProcessor.MIN_SCAN_SECONDS
                    val progress   = 50 + ((bpElapsed.toFloat() / bpRequired) * 50).toInt().coerceIn(0, 50)
                    _scanProgress.postValue(progress)
                    val hrBpm = bpm?.toInt() ?: 0
                    _scanState.postValue(ScanState.CollectingBP(hrBpm, bpElapsed, bpRequired))
                }

                // Phase 3: enough data for both HR + BP → auto-stop and show results
                else -> {
                    if (!autoStopTriggered) {
                        Log.d(TAG, "Auto-stop triggered: ${elapsed}s buffered, BP data ready")
                        _scanProgress.postValue(100)
                        finalizeResults()
                    }
                }
            }
        }

        val imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(cameraExecutor, analyzer) }

        try {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_FRONT_CAMERA,
                preview,
                imageAnalysis
            )
        } catch (e: Exception) {
            _scanState.postValue(ScanState.Error("Camera error: ${e.message}"))
        }
    }

    /** Safety-net timer — force-finalize after [seconds] even if BP never completes */
    private fun startAutoStopTimer(seconds: Int) {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            delay(seconds * 1000L)
            if (isScanning && !autoStopTriggered) {
                Log.d(TAG, "Auto-stop safety timer fired after ${seconds}s")
                finalizeResults()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        cameraExecutor.shutdown()
        faceDetector.close()
    }
}
