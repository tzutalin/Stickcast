package com.tzuta.firetvmirror.ui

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
        assertEquals("Laura FireTV AirScreen", field.text.toString())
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
        assertEquals("Laura FireTV AirScreen", AppSettings.from(h.context).receiverName)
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
}
