package com.tzuta.firetvmirror.settings

import android.content.Context
import android.content.SharedPreferences
import com.tzuta.firetvmirror.R

/** Persisted user settings. The receiver name is always stored and returned sanitized. */
class AppSettings(private val prefs: SharedPreferences, private val defaultName: String) {
    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()

    var receiverName: String
        get() = sanitizeName(prefs.getString(KEY_RECEIVER_NAME, null) ?: defaultName, defaultName)
        set(value) = prefs.edit().putString(KEY_RECEIVER_NAME, sanitizeName(value, defaultName)).apply()

    companion object {
        const val PREFS_NAME = "settings"
        const val KEY_START_ON_BOOT = "start_on_boot"
        const val KEY_RECEIVER_NAME = "receiver_name"

        private const val LAST_RESORT_NAME = "Fire TV"
        private const val MAX_NAME_BYTES = 63
        private val WHITESPACE = Regex("\\s+")

        /**
         * Makes [raw] safe as an mDNS/AirPlay name: no control characters or dots, whitespace collapsed,
         * at most 63 UTF-8 bytes (never splitting a code point). Empty results become [fallback]
         * (sanitized the same way; never empty).
         */
        fun sanitizeName(raw: String, fallback: String): String =
            clean(raw).ifEmpty { clean(fallback) }.ifEmpty { LAST_RESORT_NAME }

        private fun clean(raw: String): String {
            val kept = raw.filter { it != '.' && !it.isISOControl() }
            val collapsed = kept.replace(WHITESPACE, " ").trim()
            return truncateUtf8(collapsed, MAX_NAME_BYTES).trim()
        }

        private fun truncateUtf8(s: String, maxBytes: Int): String {
            var bytes = 0
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                val n = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + n > maxBytes) break
                bytes += n
                i += Character.charCount(cp)
            }
            return s.substring(0, i)
        }

        fun from(context: Context) = AppSettings(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            context.getString(R.string.app_name),
        )
    }
}
