package com.tzuta.firetvmirror.ui

import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** No ReceiverService is registered for bindService here, so the activity stays unbound. */
@RunWith(RobolectricTestRunner::class)
class SettingsActivityUnboundTest {
    @Test
    fun saveWithoutServiceSaysAppliesOnNextStart() {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().visible().get()
        assertNull(a.boundServiceForTest)
        a.findViewById<EditText>(R.id.settings_name).setText("Offline")
        a.findViewById<Button>(R.id.settings_save).performClick()
        assertEquals(a.getString(R.string.settings_saved_next_start), a.findViewById<TextView>(R.id.settings_saved).text.toString())
        assertEquals("Offline", AppSettings.from(a).receiverName)
    }
}
