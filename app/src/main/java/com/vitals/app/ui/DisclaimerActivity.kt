package com.vitals.app.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import androidx.appcompat.app.AppCompatActivity
import com.vitals.app.R
import com.vitals.app.utils.PrefsManager

class DisclaimerActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_disclaimer)

        val checkBox = findViewById<CheckBox>(R.id.cbUnderstood)
        val btnContinue = findViewById<Button>(R.id.btnContinue)

        btnContinue.isEnabled = false

        checkBox.setOnCheckedChangeListener { _, isChecked ->
            btnContinue.isEnabled = isChecked
        }

        btnContinue.setOnClickListener {
            PrefsManager(this).setDisclaimerAccepted()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }
}
