package com.vitals.app.ui

import android.graphics.Color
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
import com.vitals.app.utils.FaceOverlayView

@ExperimentalGetImage
class ScanFragment : Fragment() {

    private val viewModel: ScanViewModel by viewModels()

    private lateinit var previewView:     PreviewView
    private lateinit var faceOverlayView: FaceOverlayView
    private lateinit var waveformChart:   LineChart
    private lateinit var tvStatus:        TextView
    private lateinit var tvDebug:         TextView
    private lateinit var progressBar:     ProgressBar
    private lateinit var btnStartStop:    Button
    private lateinit var ivQualityMotion: ImageView
    private lateinit var ivQualityLight:  ImageView
    private lateinit var ivQualityFace:   ImageView
    private lateinit var cardReadings:    MaterialCardView
    private lateinit var tvHeartRate:     TextView
    private lateinit var tvBP:            TextView
    private lateinit var tvBPLabel:       TextView
    private lateinit var tvHeartRateLabel: TextView

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? =
        inflater.inflate(R.layout.fragment_scan, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        previewView      = view.findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        faceOverlayView  = view.findViewById(R.id.faceOverlayView)
        waveformChart    = view.findViewById(R.id.waveformChart)
        tvStatus         = view.findViewById(R.id.tvStatus)
        tvDebug          = view.findViewById(R.id.tvDebug)
        progressBar      = view.findViewById(R.id.progressBar)
        btnStartStop     = view.findViewById(R.id.btnStartStop)
        ivQualityMotion  = view.findViewById(R.id.ivQualityMotion)
        ivQualityLight   = view.findViewById(R.id.ivQualityLight)
        ivQualityFace    = view.findViewById(R.id.ivQualityFace)
        cardReadings     = view.findViewById(R.id.cardResult)
        tvHeartRate      = view.findViewById(R.id.tvHeartRate)
        tvHeartRateLabel = view.findViewById(R.id.tvHeartRateLabel)
        tvBP             = view.findViewById(R.id.tvBP)
        tvBPLabel        = view.findViewById(R.id.tvBPLabel)

        setupChart()
        startCamera()
        observeViewModel()

        // Button is ALWAYS visible — only text/enabled state changes
        showButton(scanning = false)

        btnStartStop.setOnClickListener {
            if (btnStartStop.tag == "scanning") viewModel.stopScan()
            else viewModel.startScan()
        }
    }

    private fun startCamera() {
        ProcessCameraProvider.getInstance(requireContext()).also { f ->
            f.addListener({
                viewModel.bindCamera(f.get(), viewLifecycleOwner, previewView.surfaceProvider)
            }, ContextCompat.getMainExecutor(requireContext()))
        }
    }

    private fun setupChart() {
        waveformChart.apply {
            description.isEnabled = false; legend.isEnabled = false
            setTouchEnabled(false); setDrawGridBackground(false)
            xAxis.isEnabled = false; axisLeft.isEnabled = false; axisRight.isEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun updateChart(data: FloatArray) {
        if (data.isEmpty()) return
        val ds = LineDataSet(data.mapIndexed { i, v -> Entry(i.toFloat(), v) }, "PPG").apply {
            color = ContextCompat.getColor(requireContext(), R.color.colorPrimary)
            lineWidth = 2f; setDrawCircles(false); setDrawValues(false)
            mode = LineDataSet.Mode.CUBIC_BEZIER
        }
        waveformChart.data = LineData(ds)
        waveformChart.notifyDataSetChanged()
        waveformChart.invalidate()
    }

    /**
     * Single function that controls the button.
     * Button is ALWAYS visible — this is the ONLY place that sets its state.
     */
    private fun showButton(scanning: Boolean, enabled: Boolean = true, label: String? = null) {
        btnStartStop.visibility = View.VISIBLE
        btnStartStop.isEnabled  = enabled
        btnStartStop.text       = label ?: if (scanning) "Stop" else "Start Scan"
        btnStartStop.tag        = if (scanning) "scanning" else "idle"
    }

    private fun observeViewModel() {

        viewModel.scanState.observe(viewLifecycleOwner) { state ->
            when (state) {

                is ScanState.Ready -> {
                    showButton(scanning = false)
                    progressBar.visibility  = View.INVISIBLE
                    progressBar.progress    = 0
                    cardReadings.visibility = View.GONE
                    waveformChart.clear(); waveformChart.invalidate()
                    tvStatus.text = "Tap Start Scan to begin"
                }

                is ScanState.WaitingForFace -> {
                    showButton(scanning = true)
                    progressBar.visibility = View.VISIBLE
                    tvStatus.text = "📷  Position your face in the frame…"
                }

                is ScanState.Stabilizing -> {
                    showButton(scanning = true)
                    progressBar.visibility = View.VISIBLE
                    val secs = (state.stableFrames / 30) + 1
                    val needed = (state.requiredFrames / 30) + 1
                    tvStatus.text = "⏳  Hold still…  ${secs}s / ${needed}s"
                    // Show stabilisation progress in first half of bar
                    val pct = ((state.stableFrames.toFloat() / state.requiredFrames) * 30).toInt()
                    progressBar.progress = pct
                }

                is ScanState.SignalLost -> {
                    showButton(scanning = true)
                    progressBar.progress = 0
                    cardReadings.visibility = View.GONE
                    tvStatus.text = "⚠️  Signal lost — hold still to restart"
                }

                is ScanState.Paused -> {
                    showButton(scanning = true)
                    tvStatus.text = "⏸  Signal dip — hold still (buffer preserved)"
                }

                is ScanState.Phase1 -> {
                    showButton(scanning = true)
                    progressBar.visibility = View.VISIBLE
                    tvStatus.text = "❤️  Measuring heart rate…  ${state.elapsed}s / ${state.total}s"
                    if (state.liveHr != null && state.liveHr > 0) {
                        tvHeartRate.text        = "${state.liveHr} BPM"
                        cardReadings.visibility = View.VISIBLE
                        tvBP.visibility         = View.GONE
                        tvBPLabel.visibility    = View.GONE
                    }
                }

                is ScanState.Phase1Done -> {
                    showButton(scanning = true)
                    progressBar.progress = 50
                    tvStatus.text = "✅  Heart rate: ${state.hr} BPM — Starting BP measurement…"
                    tvHeartRate.text        = "${state.hr} BPM"
                    cardReadings.visibility = View.VISIBLE
                }

                is ScanState.Phase2 -> {
                    showButton(scanning = true)
                    progressBar.visibility = View.VISIBLE
                    tvStatus.text = "🩸  Measuring blood pressure…  ${state.elapsed}s / ${state.total}s"
                    tvHeartRate.text        = "${state.hr} BPM"
                    cardReadings.visibility = View.VISIBLE
                    if (state.sys != null && state.dia != null) {
                        tvBP.text            = "${state.sys} / ${state.dia} mmHg"
                        tvBP.visibility      = View.VISIBLE
                        tvBPLabel.visibility = View.VISIBLE
                    }
                }

                is ScanState.Phase2Done -> {
                    showButton(scanning = false)
                    progressBar.progress    = 100
                    tvStatus.text           = "✅  Scan complete!"
                    tvHeartRate.text        = "${state.hr} BPM"
                    tvBP.text               = "${state.sys} / ${state.dia} mmHg"
                    tvBP.visibility         = View.VISIBLE
                    tvBPLabel.visibility    = View.VISIBLE
                    cardReadings.visibility = View.VISIBLE
                }

                is ScanState.Processing -> {
                    showButton(scanning = false, enabled = false, label = "Analyzing…")
                    tvStatus.text = "Analyzing results…"
                }

                is ScanState.Complete -> {
                    showButton(scanning = false)
                    progressBar.visibility  = View.INVISIBLE
                    cardReadings.visibility = View.GONE
                    navigateToResults(state.vitals)
                }

                is ScanState.Error -> {
                    showButton(scanning = false)
                    progressBar.visibility  = View.INVISIBLE
                    progressBar.progress    = 0
                    cardReadings.visibility = View.GONE
                    tvStatus.text           = state.message
                }
            }
        }

        viewModel.waveform.observe(viewLifecycleOwner)      { updateChart(it) }
        viewModel.scanProgress.observe(viewLifecycleOwner)  { progressBar.progress = it }

        viewModel.signalQuality.observe(viewLifecycleOwner) { q ->
            fun icon(s: Float) = if (s > 0.5f) R.drawable.ic_check_circle else R.drawable.ic_warning
            ivQualityMotion.setImageResource(icon(q.motionScore))
            ivQualityLight.setImageResource(icon(q.lightingScore))
            ivQualityFace.setImageResource(icon(minOf(q.faceScore, q.signalScore)))
        }

        viewModel.roiOverlay.observe(viewLifecycleOwner) { overlay ->
            if (overlay == null) {
                faceOverlayView.updateOverlay(null, null, null, FaceOverlayState.BAD)
            } else {
                faceOverlayView.updateOverlay(
                    overlay.faceBounds, overlay.rois, overlay.mapper, overlay.state
                )
            }
        }

        viewModel.debugInfo.observe(viewLifecycleOwner) { info ->
            tvDebug.text = info
            tvDebug.setTextColor(when {
                info.contains("FLAT") || info.contains("Unstable") -> Color.parseColor("#FF5252")
                info.contains("Warming") || info.contains("Stabilising") || info.contains("Locking") -> Color.parseColor("#FFD54F")
                info.contains("Weak", ignoreCase = true)         -> Color.parseColor("#FFA726")
                else                                             -> Color.parseColor("#66BB6A")
            })
        }
    }

    private fun navigateToResults(vitals: com.vitals.app.model.VitalSigns) {
        parentFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, ResultsFragment.newInstance(vitals))
            .addToBackStack(null)
            .commit()
    }
}
