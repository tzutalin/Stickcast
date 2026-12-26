package com.tzuta.firetvmirror.ui

import android.widget.Button
import android.widget.TextView
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverState
import com.tzuta.firetvmirror.settings.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class IdleActivityTest {
    private lateinit var h: ServiceHarness
    private val name get() = h.context.getString(R.string.app_name)

    @Before
    fun setUp() {
        h = ServiceHarness()
        IdleActivity.ipv4Provider = { "192.168.1.5" }
    }

    @After
    fun tearDown() {
        IdleActivity.ipv4Provider = IdleActivity.defaultIpv4Provider
        h.close()
    }

    private fun launch() = Robolectric.buildActivity(IdleActivity::class.java).create().start().resume().visible().also { h.idle() }

    private fun TextView.s() = text.toString()

    @Test
    fun showsNameHintsAndIp() {
        val a = launch().get()
        assertEquals(name, a.findViewById<TextView>(R.id.idle_name).s())
        assertTrue(a.findViewById<TextView>(R.id.idle_hint_mirror).s().contains("Screen Mirroring"))
        assertTrue(a.findViewById<TextView>(R.id.idle_hint_mirror).s().contains(name))
        assertTrue(a.findViewById<TextView>(R.id.idle_hint_video).s().contains("AirPlay"))
        assertTrue(a.findViewById<TextView>(R.id.idle_hint_video).s().contains(name))
        assertTrue(a.findViewById<TextView>(R.id.idle_ip).s().contains("192.168.1.5"))
    }

    @Test
    fun showsCustomName() {
        AppSettings.from(h.context).receiverName = "客廳 TV"
        val a = launch().get()
        assertEquals("客廳 TV", a.findViewById<TextView>(R.id.idle_name).s())
        assertTrue(a.findViewById<TextView>(R.id.idle_hint_mirror).s().contains("客廳 TV"))
    }

    @Test
    fun mapsStatesToTexts() {
        val a = launch().get()
        val status = a.findViewById<TextView>(R.id.idle_status)
        assertEquals("Starting\u2026", status.s()) // Stopped, with a network

        h.makeReady()
        assertEquals("Ready", status.s())

        IdleActivity.ipv4Provider = { null }
        h.loseNetwork()
        assertEquals(ReceiverState.Stopped, h.service.state.value)
        assertEquals("No Wi-Fi", status.s())
    }

    @Test
    fun showsDistinctStatusWhenStartKeepsFailing() {
        h.fake.startResult = false
        val a = launch().get()
        val status = a.findViewById<TextView>(R.id.idle_status)
        h.makeReady() // network available; every native start fails
        org.robolectric.shadows.ShadowLooper.idleMainLooper(10_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertTrue(h.service.startFailed)
        assertEquals("Receiver failed to start \u2014 retrying", status.s())
    }

    @Test
    fun settingsButtonIsFocusedAndOpensSettings() {
        val c = launch()
        val button = c.get().findViewById<Button>(R.id.idle_settings)
        assertTrue(button.isFocusable)
        assertTrue(button.hasFocus())
        button.performClick()
        assertEquals(SettingsActivity::class.java.name, shadowOf(c.get()).nextStartedActivity.component?.className)
    }
}
