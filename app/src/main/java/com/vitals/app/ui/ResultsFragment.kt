package com.vitals.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.card.MaterialCardView
import com.vitals.app.R
import com.vitals.app.model.HrCategory
import com.vitals.app.model.VitalSigns
import java.text.SimpleDateFormat
import java.util.*

class ResultsFragment : Fragment() {

    companion object {
        private const val ARG_VITALS = "vitals_data"

        fun newInstance(vitals: VitalSigns): ResultsFragment {
            return ResultsFragment().apply {
                arguments = Bundle().apply {
                    putInt("hr_bpm", vitals.heartRateBpm)
                    putFloat("hr_conf", vitals.heartRateConfidence)
                    putInt("sys_bp", vitals.systolicBp ?: -1)
                    putInt("dia_bp", vitals.diastolicBp ?: -1)
                    putInt("scan_dur", vitals.scanDurationSeconds)
                    putLong("timestamp", vitals.timestamp)
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_results, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val hrBpm   = arguments?.getInt("hr_bpm", 0) ?: 0
        val hrConf  = arguments?.getFloat("hr_conf", 0f) ?: 0f
        val sysBpRaw = arguments?.getInt("sys_bp", -1) ?: -1
        val diaBpRaw = arguments?.getInt("dia_bp", -1) ?: -1
        val sysBp   = if (sysBpRaw == -1) null else sysBpRaw
        val diaBp   = if (diaBpRaw == -1) null else diaBpRaw
        val scanDur = arguments?.getInt("scan_dur", 0) ?: 0
        val ts      = arguments?.getLong("timestamp", System.currentTimeMillis()) ?: System.currentTimeMillis()

        val vitals = VitalSigns(
            heartRateBpm = hrBpm,
            heartRateConfidence = hrConf,
            systolicBp = sysBp,
            diastolicBp = diaBp,
            bpConfidence = if (sysBp != null) 0.4f else null,
            scanDurationSeconds = scanDur,
            timestamp = ts
        )

        bindViews(view, vitals)
    }

    private fun bindViews(view: View, vitals: VitalSigns) {
        // Heart rate
        view.findViewById<TextView>(R.id.tvHrValue).text = "${vitals.heartRateBpm}"
        view.findViewById<TextView>(R.id.tvHrCategory).apply {
            text = vitals.heartRateCategory.label
            setTextColor(ContextCompat.getColor(requireContext(), vitals.heartRateCategory.colorRes))
        }
        view.findViewById<TextView>(R.id.tvHrConfidence).text =
            "Confidence: ${(vitals.heartRateConfidence * 100).toInt()}%"

        // Blood pressure
        val cardBp = view.findViewById<MaterialCardView>(R.id.cardBp)
        if (vitals.systolicBp != null && vitals.diastolicBp != null) {
            cardBp.visibility = View.VISIBLE
            view.findViewById<TextView>(R.id.tvBpValue).text =
                "${vitals.systolicBp} / ${vitals.diastolicBp}"
            view.findViewById<TextView>(R.id.tvBpCategory).text =
                vitals.bpCategory?.label ?: "—"
            view.findViewById<TextView>(R.id.tvBpDisclaimer).text =
                "⚠ Experimental estimate — not medically validated. Not a substitute for a blood pressure cuff."
        } else {
            cardBp.visibility = View.GONE
        }

        // Scan info
        val sdf = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
        view.findViewById<TextView>(R.id.tvScanTime).text = sdf.format(Date(vitals.timestamp))
        view.findViewById<TextView>(R.id.tvScanDuration).text = "Scan duration: ${vitals.scanDurationSeconds}s"

        // Actions
        view.findViewById<Button>(R.id.btnScanAgain).setOnClickListener {
            parentFragmentManager.popBackStack()
        }

        view.findViewById<Button>(R.id.btnDone).setOnClickListener {
            parentFragmentManager.popBackStack()
            (activity as? MainActivity)?.let {
                it.supportFragmentManager.beginTransaction()
                    .replace(R.id.fragmentContainer, HomeFragment())
                    .commit()
            }
        }
    }
}
