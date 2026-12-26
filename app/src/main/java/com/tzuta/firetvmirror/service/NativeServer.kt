package com.tzuta.firetvmirror.service

import android.util.Log
import com.tzuta.firetvmirror.nativebridge.AirPlayNative

/**
 * Seam over [AirPlayNative] so the service can be tested with a fake.
 * Callers must invoke both methods from one background thread, never from a listener callback.
 */
interface NativeServer {
    fun start(name: String, macAddress: String, keyFilePath: String, hlsEnabled: Boolean, listener: AirPlayNative.Listener): Boolean
    fun stop()

    /** Drops the connected sender(s) but keeps the server running. Same thread rule as [stop]. */
    fun disconnect()
}

class AirPlayNativeServer : NativeServer {
    override fun start(name: String, macAddress: String, keyFilePath: String, hlsEnabled: Boolean, listener: AirPlayNative.Listener): Boolean =
        try {
            AirPlayNative.start(name, macAddress, keyFilePath, hlsEnabled, listener)
        } catch (e: LinkageError) { // native library unavailable (e.g. JVM tests)
            Log.e(TAG, "native library unavailable", e)
            false
        }

    override fun stop() {
        try {
            AirPlayNative.stop()
        } catch (e: LinkageError) {
            Log.e(TAG, "native library unavailable", e)
        }
    }

    override fun disconnect() {
        try {
            AirPlayNative.disconnectClients()
        } catch (e: LinkageError) {
            Log.e(TAG, "native library unavailable", e)
        }
    }

    private companion object {
        const val TAG = "NativeServer"
    }
}
