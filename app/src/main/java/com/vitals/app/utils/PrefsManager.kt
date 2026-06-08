package com.vitals.app.utils

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vitals_prefs", Context.MODE_PRIVATE)

    fun hasAcceptedDisclaimer() = prefs.getBoolean("disclaimer_accepted", false)

    fun setDisclaimerAccepted() = prefs.edit().putBoolean("disclaimer_accepted", true).apply()
}
