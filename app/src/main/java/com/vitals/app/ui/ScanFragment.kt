package com.vitals.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.google.android.material.card.MaterialCardView
import com.vitals.app.R
import com.vitals.app.model.SignalQuality

@ExperimentalGetImage
class ScanFragment : Fragment() {

    private val viewModel: ScanViewModel by viewModels()

    private lateinit var previewView: PreviewView
    private lateinit var waveformChart: LineChart
    private lateinit var tvHeartRate: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTimer: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnStartStop: Button
    private lateinit var ivQualityMotion: ImageView
    private lateinit var ivQualityLight: ImageView
    private lateinit var ivQualityFace: ImageView
    private lateinit var cardResult: MaterialCardView

    private var isScanning = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_scan, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        previewView     = view.findViewById(R.id.previewView)
        waveformChart   = view.findViewById(R.id.waveformChart)
        tvHeartRate     = view.findViewById(R.id.tvHeartRate)
        tvStatus        = view.findViewById(R.id.tvStatus)
        tvTimer         = view.findViewById(R.id.tvTimer)
        progressBar     = view.findViewById(R.id.progressBar)
        btnStartStop    = view.findViewById(R.id.btnStartStop)
        ivQualityMotion = view.findViewById(R.id.ivQualityMotion)
        ivQualityLight  = view.findViewById(R.id.ivQualityLight)
        ivQualityFace   = view.findViewById(R.id.ivQualityFace)
        cardResult      = view.findViewById(R.id.cardResult)

        setupChart()
        setupCamera()
        observeViewModel()

        btnStartStop.setOnClickListener {
            if (isScanning) {
                viewModel.stopScan()
                resetScanUI()
            } else {
                viewModel.startScan()
                isScanning = true
                btnStartStop.text = "Stop"
                progressBar.visibility = View.VISIBLE
            }
        }
    }

    private fun setupCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            viewModel.bindCamera(future.get(), viewLifecycleOwner, previewView.surfaceProvider)
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun setupChart() {
        waveformChart.apply {
            description.isEnabled = false
            legend.isEnabled = false
            setTouchEnabled(false)
            setDrawGridBackground(false)
            xAxis.isEnabled = false
            axisLeft.isEnabled = false
            axisRight.isEnabled = false
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
    }

    private fun observeViewModel() {
        viewModel.heartRate.observe(viewLifecycleOwner) { bpm ->
            if (bpm != null) {
                tvHeartRate.text = "${bpm.toInt()}"
                cardResult.visibility = View.VISIBLE
            }
        }

        viewModel.signalQuality.observe(viewLifecycleOwner) { quality ->
            updateQualityIndicators(quality)
        }

        viewModel.waveform.observe(viewLifecycleOwner) { data ->
            updateWaveformChart(data)
        }

        viewModel.scanProgress.observe(viewLifecycleOwner) { progress ->
            progressBar.progress = progress
        }

        viewModel.scanState.observe(viewLifecycleOwner) { state ->
            when (state) {
                is ScanState.Idle -> {
                    resetScanUI()
                }
                is ScanState.WaitingForFace -> {
                    tvStatus.text = "Position your face in the frame"
                    progressBar.visibility = View.INVISIBLE
                }
                is ScanState.Scanning -> {
                    tvStatus.text = "Phase 1/2 — measuring heart rate…  ${state.secondsElapsed}s / ${state.secondsRequired}s"
                    progressBar.visibility = View.VISIBLE
                }
                is ScanState.CollectingBP -> {
                    // HR is done, now collecting extra data for BP estimate
                    tvStatus.text = "Phase 2/2 — measuring blood pressure…  ${state.secondsElapsed}s / ${state.secondsRequired}s"
                    progressBar.visibility = View.VISIBLE
                }
                is ScanState.Processing -> {
                    tvStatus.text = "Analyzing results…"
                    btnStartStop.isEnabled = false
                    progressBar.visibility = View.VISIBLE
                }
                is ScanState.Complete -> {
                    // Auto-stopped — reset button and navigate
                    resetScanUI()
                    navigateToResults(state.vitals)
                }
                is ScanState.Error -> {
                    tvStatus.text = state.message
                    resetScanUI()
                }
            }
        }
    }

    private fun resetScanUI() {
        isScanning = false
        btnStartStop.text = "Start Scan"
        btnStartStop.isEnabled = true
        progressBar.visibility = View.INVISIBLE
        progressBar.progress = 0
        tvStatus.text = "Tap Start Scan to begin"
    }

    private fun updateQualityIndicators(quality: SignalQuality) {
        fun iconFor(score: Float) =
            if (score > 0.5f) R.drawable.ic_check_circle else R.drawable.ic_warning
        ivQualityMotion.setImageResource(iconFor(quality.motionScore))
        ivQualityLight.setImageResource(iconFor(quality.lightingScore))
        ivQualityFace.setImageResource(iconFor(quality.faceScore))
    }

    private fun updateWaveformChart(data: FloatArray) {
        if (data.isEmpty()) return
        val entries = data.mapIndexed { i, v -> Entry(i.toFloat(), v) }
        val dataSet = LineDataSet(entries, "PPG").apply {
            color = ContextCompat.getColor(requireContext(), R.color.colorPrimary)
            lineWidth = 2f
            setDrawCircles(false)
            setDrawValues(false)
            mode = LineDataSet.Mode.CUBIC_BEZIER
        }
        waveformChart.data = LineData(dataSet)
        waveformChart.invalidate()
    }

    private fun navigateToResults(vitals: com.vitals.app.model.VitalSigns) {
        val fragment = ResultsFragment.newInstance(vitals)
        parentFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .addToBackStack(null)
            .commit()
    }
}
