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
            assets.open(LICENSES_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: java.io.IOException) {
            getString(R.string.licenses_load_failed)
        }
    }

    private companion object {
        const val LICENSES_ASSET = "licenses.txt"
    }
}
