package com.tzuta.firetvmirror.ui

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R

/** Scrollable (D-pad) view of assets/licenses.txt. */
class LicensesActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_licenses)
        title = getString(R.string.licenses_title)
        findViewById<TextView>(R.id.licenses_text).text = try {
            (listOf(LICENSES_ASSET) + FULL_TEXTS).joinToString(SEPARATOR) { readAsset(it) }
        } catch (e: java.io.IOException) {
            getString(R.string.licenses_load_failed)
        }
    }

    private fun readAsset(name: String): String = assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private companion object {
        const val LICENSES_ASSET = "licenses.txt"

        /** Full license texts shipped with the app; shown after the notices. */
        val FULL_TEXTS = listOf("licenses/GPL-3.0.txt", "licenses/LGPL-2.1.txt", "licenses/Apache-2.0.txt")
        const val SEPARATOR = "\n\n==============================================================================\n\n"
    }
}
