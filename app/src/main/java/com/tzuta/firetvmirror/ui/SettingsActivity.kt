package com.tzuta.firetvmirror.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.settings.AppSettings

/** Receiver name, start-on-boot and licenses. Fully operable with a D-pad. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var settings: AppSettings
    private lateinit var nameField: EditText
    private lateinit var savedLabel: View
    private val binding = ServiceBinding(this, onConnected = {})

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = AppSettings.from(this)
        nameField = findViewById(R.id.settings_name)
        savedLabel = findViewById(R.id.settings_saved)
        nameField.setText(settings.receiverName)
        nameField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                // Leave the keyboard; focus moves on so the next D-pad press reaches Save.
                nameField.focusSearch(View.FOCUS_DOWN)?.requestFocus()
                true
            } else false
        }
        findViewById<Button>(R.id.settings_save).setOnClickListener { save() }
        findViewById<CompoundButton>(R.id.settings_boot).apply {
            isChecked = settings.startOnBoot
            setOnCheckedChangeListener { _, checked -> settings.startOnBoot = checked }
        }
        findViewById<Button>(R.id.settings_licenses).setOnClickListener {
            startActivity(Intent(this, LicensesActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onStop() {
        binding.unbind()
        super.onStop()
    }

    private fun save() {
        val service = binding.service
        val raw = nameField.text.toString()
        // Without a bound service the name is still stored; the service reads it on its next start.
        if (service != null) service.rename(raw) else settings.receiverName = raw
        nameField.setText(settings.receiverName)
        savedLabel.visibility = View.VISIBLE
    }
}
