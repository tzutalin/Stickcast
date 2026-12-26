package com.tzuta.firetvmirror.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.RenameResult
import com.tzuta.firetvmirror.settings.AppSettings

/** Receiver name, start-on-boot and licenses. Fully operable with a D-pad. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var settings: AppSettings
    private lateinit var nameField: EditText
    private lateinit var savedLabel: TextView
    private val binding = ServiceBinding(this, onConnected = {})
    internal val boundServiceForTest: ReceiverService? get() = binding.service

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
                getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(nameField.windowToken, 0)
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
        val message = if (service != null) {
            when (service.rename(raw)) {
                RenameResult.Deferred -> R.string.settings_saved_deferred
                else -> R.string.settings_saved
            }
        } else {
            // Not bound: the name is stored and the service reads it on its next start.
            settings.receiverName = raw
            R.string.settings_saved_next_start
        }
        // Show what was really stored (sanitized, at most 50 bytes).
        nameField.setText(settings.receiverName)
        nameField.setSelection(nameField.text.length)
        savedLabel.setText(message)
        savedLabel.visibility = View.VISIBLE
        savedLabel.announceForAccessibility(savedLabel.text)
    }
}
