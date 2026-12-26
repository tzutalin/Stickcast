package com.tzuta.firetvmirror.settings

import android.content.Context
import android.content.SharedPreferences
import com.tzuta.firetvmirror.R

/** Minimal settings store (Task 9 adds name sanitizing and the settings UI). */
class AppSettings(private val prefs: SharedPreferences, private val defaultName: String) {
    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()

    var receiverName: String
        get() = prefs.getString(KEY_RECEIVER_NAME, null) ?: defaultName
        set(value) = prefs.edit().putString(KEY_RECEIVER_NAME, value).apply()

    companion object {
        const val PREFS_NAME = "settings"
        const val KEY_START_ON_BOOT = "start_on_boot"
        const val KEY_RECEIVER_NAME = "receiver_name"

        fun from(context: Context) = AppSettings(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            context.getString(R.string.app_name),
        )
    }
}
