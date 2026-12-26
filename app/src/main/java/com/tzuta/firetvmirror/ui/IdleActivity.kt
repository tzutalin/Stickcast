package com.tzuta.firetvmirror.ui

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.nativebridge.AirPlayNative
import com.tzuta.firetvmirror.nativebridge.DeviceIdentity
import com.tzuta.firetvmirror.spike.SpikeVideoDecoder

/** Phase-0 spike screen (temporary): AirPlay receiver feeding a raw MediaCodec. */
class IdleActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var status: TextView
    private var multicastLock: WifiManager.MulticastLock? = null
    private var decoder: SpikeVideoDecoder? = null
    private var started = false

    // Log each callback type once.
    private val logged = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_idle)
        status = findViewById(R.id.spike_status)
        findViewById<SurfaceView>(R.id.spike_surface).holder.addCallback(this)
    }

    override fun onStart() {
        super.onStart()
        startReceiver()
    }

    override fun onStop() {
        super.onStop()
        if (started) {
            started = false
            Thread { AirPlayNative.stop() }.start()
        }
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
    }

    private fun startReceiver() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("airplay-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        val prefs = getSharedPreferences("spike", Context.MODE_PRIVATE)
        val ok = try {
            AirPlayNative.start(
                name = "TV Mirror Receiver",
                macAddress = DeviceIdentity.macAddress(prefs),
                keyFilePath = DeviceIdentity.keyFile(this).absolutePath,
                hlsEnabled = false,
                listener = listener,
            )
        } catch (e: UnsatisfiedLinkError) { // e.g. Robolectric: no native lib
            Log.e(TAG, "native library unavailable", e)
            false
        }
        started = ok
        setStatus(if (ok) "Ready \u2014 select 'TV Mirror Receiver' in Screen Mirroring" else "Failed to start")
    }

    private fun setStatus(text: String) = runOnUiThread { status.text = text }

    private fun logOnce(key: String, msg: String) {
        if (synchronized(logged) { logged.add(key) }) Log.i(TAG, msg)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        decoder = SpikeVideoDecoder(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        decoder?.release()
        decoder = null
    }

    // Callbacks arrive on native threads: never call stop()/isRunning() here.
    private val listener = object : AirPlayNative.Listener {
        override fun onConnectionOpened() {
            logOnce("open", "onConnectionOpened")
            setStatus("Connected")
        }

        override fun onConnectionClosed(reason: Int) {
            Log.i(TAG, "onConnectionClosed reason=$reason")
            decoder?.reset()
            setStatus("Ready \u2014 select 'TV Mirror Receiver' in Screen Mirroring")
        }

        override fun onVideoFormat(width: Int, height: Int) {
            logOnce("vfmt", "onVideoFormat ${width}x$height")
            decoder?.onFormat(width, height)
        }

        override fun onVideoData(data: ByteArray, ptsUs: Long) {
            decoder?.onData(data, ptsUs)
        }

        override fun onVideoReset(type: Int) {
            Log.i(TAG, "onVideoReset type=$type")
            decoder?.reset()
        }

        override fun onAudioFormat(ct: Int, samplesPerFrame: Int) {
            Log.i(TAG, "onAudioFormat ct=$ct spf=$samplesPerFrame (expect ct=8)")
        }

        override fun onAudioData(data: ByteArray, ptsUs: Long) = logOnce("adata", "onAudioData first: ${data.size} B pts=$ptsUs")
        override fun onAudioFlush() = logOnce("aflush", "onAudioFlush")
        override fun onVolume(db: Float) = logOnce("vol", "onVolume db=$db")
        override fun onHlsPlay(url: String, startPositionSec: Float) = logOnce("hplay", "onHlsPlay $url @$startPositionSec")
        override fun onHlsScrub(positionSec: Float) = logOnce("hscrub", "onHlsScrub $positionSec")
        override fun onHlsRate(rate: Float) = logOnce("hrate", "onHlsRate $rate")
        override fun onHlsStop() = logOnce("hstop", "onHlsStop")
        override fun hlsPlaybackInfo(): FloatArray = floatArrayOf(0f, 0f, 1f)
    }

    private companion object {
        const val TAG = "Spike"
    }
}
