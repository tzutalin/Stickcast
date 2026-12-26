package com.tzuta.firetvmirror.ui

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.nativebridge.AirPlayNative
import com.tzuta.firetvmirror.nativebridge.DeviceIdentity
import com.tzuta.firetvmirror.media.AudioRenderer
import com.tzuta.firetvmirror.spike.SpikeVideoDecoder
import java.util.concurrent.Executors

/** Phase-0 spike screen (temporary): AirPlay receiver feeding a raw MediaCodec. */
class IdleActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var status: TextView
    private var multicastLock: WifiManager.MulticastLock? = null
    private lateinit var surfaceView: SurfaceView
    private val decoder = SpikeVideoDecoder { w, h -> runOnUiThread { fitSurface(w, h) } }
    private val audio = AudioRenderer() // TEMPORARY: Task 7 moves this into ReceiverService
    private val nativeExecutor = Executors.newSingleThreadExecutor()

    // Log each callback type once.
    private val logged = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_idle)
        status = findViewById(R.id.spike_status)
        surfaceView = findViewById(R.id.spike_surface)
        surfaceView.holder.addCallback(this)
    }

    /** Letterbox/pillarbox the surface so the picture keeps its aspect ratio. */
    private fun fitSurface(videoW: Int, videoH: Int) {
        val parent = surfaceView.parent as View
        val pw = parent.width
        val ph = parent.height
        if (pw == 0 || ph == 0) return
        val scale = minOf(pw.toFloat() / videoW, ph.toFloat() / videoH)
        val lp = FrameLayout.LayoutParams(
            Math.round(videoW * scale), Math.round(videoH * scale), Gravity.CENTER,
        )
        Log.i(TAG, "fit ${videoW}x$videoH into ${pw}x$ph -> ${lp.width}x${lp.height}")
        surfaceView.layoutParams = lp
    }

    override fun onStart() {
        super.onStart()
        startReceiver()
    }

    override fun onStop() {
        super.onStop()
        nativeExecutor.execute { AirPlayNative.stop() } // serialized with start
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
        val mac = DeviceIdentity.macAddress(prefs)
        val keyPath = DeviceIdentity.keyFile(this).absolutePath
        nativeExecutor.execute { startNative(mac, keyPath) }
    }

    private fun startNative(mac: String, keyPath: String) {
        val ok = try {
            AirPlayNative.start(
                name = getString(R.string.app_name),
                macAddress = mac,
                keyFilePath = keyPath,
                hlsEnabled = false,
                listener = listener,
            )
        } catch (e: UnsatisfiedLinkError) { // e.g. Robolectric: no native lib
            Log.e(TAG, "native library unavailable", e)
            false
        }
        setStatus(if (ok) readyText() else "Failed to start")
    }

    private fun readyText() =
        "Ready \u2014 select '${getString(R.string.app_name)}' in Screen Mirroring"

    private fun setStatus(text: String) = runOnUiThread { status.text = text }

    private fun logOnce(key: String, msg: String) {
        if (synchronized(logged) { logged.add(key) }) Log.i(TAG, msg)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = decoder.setSurface(holder.surface)

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    // Blocks until the codec is released, so the Surface is not used after return.
    override fun surfaceDestroyed(holder: SurfaceHolder) = decoder.setSurface(null)

    override fun onDestroy() {
        super.onDestroy()
        decoder.release()
        audio.release()
        nativeExecutor.shutdown()
    }

    private fun showOverlay(visible: Boolean) = runOnUiThread {
        val v = if (visible) View.VISIBLE else View.GONE
        status.visibility = v
        findViewById<View>(R.id.idle_title).visibility = v
    }

    // Callbacks arrive on native threads: never call stop()/isRunning() here.
    private val listener = object : AirPlayNative.Listener {
        override fun onConnectionOpened() {
            logOnce("open", "onConnectionOpened")
            setStatus("Connected")
            showOverlay(false)
        }

        override fun onConnectionClosed(reason: Int) {
            Log.i(TAG, "onConnectionClosed reason=$reason")
            decoder.reset()
            audio.release() // reusable: next onAudioFormat restarts it
            showOverlay(true)
            setStatus(readyText())
        }

        override fun onVideoFormat(width: Int, height: Int) {
            logOnce("vfmt", "onVideoFormat ${width}x$height")
            decoder.onFormat(width, height)
        }

        override fun onVideoData(data: ByteArray, ptsUs: Long) {
            decoder.onData(data, ptsUs)
        }

        override fun onVideoReset(type: Int) {
            Log.i(TAG, "onVideoReset type=$type")
            decoder.reset()
        }

        override fun onAudioFormat(ct: Int, samplesPerFrame: Int) {
            Log.i(TAG, "onAudioFormat ct=$ct spf=$samplesPerFrame (expect ct=8)")
            audio.configure(ct, samplesPerFrame)
        }

        override fun onAudioData(data: ByteArray, ptsUs: Long) {
            logOnce("adata", "onAudioData first: ${data.size} B pts=$ptsUs")
            audio.queue(data, ptsUs)
        }

        override fun onAudioFlush() {
            logOnce("aflush", "onAudioFlush")
            audio.flush()
        }

        override fun onVolume(db: Float) {
            Log.i(TAG, "onVolume db=$db")
            audio.setVolumeDb(db)
        }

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
