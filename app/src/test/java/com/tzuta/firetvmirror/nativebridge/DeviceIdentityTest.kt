package com.tzuta.firetvmirror.nativebridge

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceIdentityTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("device_identity_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test
    fun macIsStableAcrossCalls() {
        val first = DeviceIdentity.macAddress(prefs)
        val second = DeviceIdentity.macAddress(prefs)
        assertEquals(first, second)
    }

    @Test
    fun macIsLocallyAdministeredUnicast() {
        val firstOctet = DeviceIdentity.macAddress(prefs).substring(0, 2).toInt(16)
        assertEquals(0x02, firstOctet and 0x02)
        assertEquals(0, firstOctet and 0x01)
    }

    @Test
    fun macFormat() {
        val mac = DeviceIdentity.macAddress(prefs)
        assertTrue(mac, Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$").matches(mac))
    }

    @Test
    fun keyFileIsInFilesDir() {
        assertEquals(java.io.File(context.filesDir, "airplay_key.pem"), DeviceIdentity.keyFile(context))
    }

    @Test
    fun macAddressPreservedAcrossMigration() {
        // A MAC persisted by the Phase-0 spike build must still be the receiver's identity.
        val legacy = context.getSharedPreferences("spike", Context.MODE_PRIVATE)
        legacy.edit().clear().putString("airplay_mac_address", "02:11:22:33:44:55").commit()
        assertEquals("02:11:22:33:44:55", DeviceIdentity.macAddress(DeviceIdentity.prefs(context)))
    }
}
