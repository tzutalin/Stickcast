package com.tzuta.firetvmirror.ui

import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.ReceiverState
import com.tzuta.firetvmirror.settings.AppSettings
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class SettingsActivityTest {
    private lateinit var h: ServiceHarness
    private val appName get() = h.context.getString(R.string.app_name)

    @Before
    fun setUp() {
        ReceiverService.restartDebounceMs = 1000L
        h = ServiceHarness()
        h.makeReady()
        assertEquals(ReceiverState.Ready, h.service.state.value)
        h.fake.calls.clear()
    }

    @After
    fun tearDown() = h.close()

    private fun launch() = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().visible().also { h.idle() }

    @Test
    fun saveRenamesOnceWithSanitizedNameAndPersists() {
        val a = launch().get()
        val field = a.findViewById<EditText>(R.id.settings_name)
        assertEquals(appName, field.text.toString())
        field.setText("  Living.Room\n TV ")
        a.findViewById<Button>(R.id.settings_save).performClick()
        ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)

        assertEquals(listOf("stop", "start:LivingRoom TV"), h.fake.calls)
        assertEquals("LivingRoom TV", AppSettings.from(h.context).receiverName)
        assertEquals("LivingRoom TV", field.text.toString())
    }

    @Test
    fun saveEmptyNameFallsBackToDefault() {
        val a = launch().get()
        a.findViewById<EditText>(R.id.settings_name).setText("   ")
        a.findViewById<Button>(R.id.settings_save).performClick()
        assertEquals(appName, AppSettings.from(h.context).receiverName)
    }

    @Test
    fun startOnBootTogglePersists() {
        val a = launch().get()
        val toggle = a.findViewById<CompoundButton>(R.id.settings_boot)
        assertTrue(toggle.isChecked)
        toggle.performClick()
        assertFalse(AppSettings.from(h.context).startOnBoot)
        toggle.performClick()
        assertTrue(AppSettings.from(h.context).startOnBoot)
    }

    @Test
    fun allControlsFocusableAndLicensesOpens() {
        val c = launch()
        val a = c.get()
        listOf(R.id.settings_name, R.id.settings_save, R.id.settings_boot, R.id.settings_licenses).forEach {
            assertTrue(a.findViewById<android.view.View>(it).isFocusable)
        }
        a.findViewById<Button>(R.id.settings_licenses).performClick()
        assertEquals(LicensesActivity::class.java.name, shadowOf(a).nextStartedActivity.component?.className)
    }

    private fun savedText(a: SettingsActivity) = a.findViewById<TextView>(R.id.settings_saved).text.toString()

    @Test
    fun saveShowsStoredNameWhenSanitizedDiffers() {
        val a = launch().get()
        val field = a.findViewById<EditText>(R.id.settings_name)
        field.setText("a".repeat(80))
        a.findViewById<Button>(R.id.settings_save).performClick()
        assertEquals("a".repeat(50), field.text.toString())
        assertEquals(a.getString(R.string.settings_saved), savedText(a))
    }

    @Test
    fun nameFieldDoesNotCapByChars() {
        // maxLength counts chars, not UTF-8 bytes; the limit is enforced by sanitize on Save.
        val a = launch().get()
        val field = a.findViewById<EditText>(R.id.settings_name)
        field.setText("a".repeat(80)) // setText runs the field's input filters
        assertEquals(80, field.text.length)
    }

    @Test
    fun saveDuringSessionShowsDeferredMessageAndDoesNotRestart() {
        h.fake.listener!!.onVideoFormat(1280, 720)
        h.idle()
        assertTrue(h.service.state.value is ReceiverState.Mirroring)
        h.fake.calls.clear()
        val a = launch().get()
        a.findViewById<EditText>(R.id.settings_name).setText("Later")
        a.findViewById<Button>(R.id.settings_save).performClick()
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        assertEquals(a.getString(R.string.settings_saved_deferred), savedText(a))
        assertTrue(h.fake.calls.isEmpty())
        assertEquals("Later", AppSettings.from(h.context).receiverName)
    }

    @Test
    fun savedLabelIsPoliteLiveRegion() {
        val a = launch().get()
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, a.findViewById<View>(R.id.settings_saved).accessibilityLiveRegion)
    }

    @Test
    fun imeDoneHidesKeyboardAndMovesFocus() {
        val a = launch().get()
        val field = a.findViewById<EditText>(R.id.settings_name)
        field.requestFocus()
        field.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertFalse(field.isFocused)
    }
}
