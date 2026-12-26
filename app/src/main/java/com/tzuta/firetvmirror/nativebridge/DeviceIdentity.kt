package com.tzuta.firetvmirror.nativebridge

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.security.SecureRandom

/** Stable receiver identity: a random locally administered MAC and the UxPlay key file. */
object DeviceIdentity {
    private const val KEY_MAC = "airplay_mac_address"
    private const val KEY_FILE_NAME = "airplay_key.pem"
    private val MAC_PATTERN = Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")

    /**
     * Prefs file holding the MAC. The name is a leftover from the Phase-0 spike but must NOT change:
     * the MAC is the receiver's identity for already-paired senders.
     */
    const val PREFS_NAME = "spike"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Returns "aa:bb:cc:dd:ee:ff", generated once and persisted in [prefs]. */
    @Synchronized
    fun macAddress(prefs: SharedPreferences): String {
        prefs.getString(KEY_MAC, null)?.takeIf { MAC_PATTERN.matches(it) }?.let { return it }
        val mac = generateMac()
        prefs.edit().putString(KEY_MAC, mac).commit()
        return mac
    }

    /** Persistent ed25519 key used by UxPlay for pairing: filesDir/airplay_key.pem. */
    fun keyFile(context: Context): File = File(context.filesDir, KEY_FILE_NAME)

    private fun generateMac(): String {
        val bytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
        // Locally administered (bit 1 set), unicast (bit 0 clear).
        bytes[0] = ((bytes[0].toInt() or 0x02) and 0xFE.toInt()).toByte()
        return bytes.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
    }
}
