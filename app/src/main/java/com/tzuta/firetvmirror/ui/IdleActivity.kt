package com.tzuta.firetvmirror.ui

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.nativebridge.AirPlayNative
import com.tzuta.firetvmirror.nativebridge.DeviceIdentity
import com.tzuta.firetvmirror.nativebridge.ResetType
import com.tzuta.firetvmirror.media.AudioRenderer
import com.tzuta.firetvmirror.media.CastController
import com.tzuta.firetvmirror.media.ExoPlayerFacade
import com.tzuta.firetvmirror.spike.SpikeVideoDecoder
import java.util.concurrent.Executors

/** Phase-0 spike screen (temporary): AirPlay receiver feeding a raw MediaCodec. */
class IdleActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var status: TextView
    private var multicastLock: WifiManager.MulticastLock? = null
    private lateinit var surfaceView: SurfaceView
    private val decoder = SpikeVideoDecoder { w, h -> runOnUiThread { fitSurface(w, h) } }
    private val audio = AudioRenderer() // TEMPORARY: Task 7 moves this into ReceiverService
    private val main = Handler(Looper.getMainLooper())

    // TEMPORARY host for local HLS playback (Task 7 moves this into CastActivity/ReceiverService).
    private lateinit var playerView: PlayerView
    private lateinit var exoFacade: ExoPlayerFacade
    private lateinit var cast: CastController
    private val castTicker = object : Runnable {
        override fun run() {
            cast.refresh()
            main.postDelayed(this, CastController.REFRESH_INTERVAL_MS)
        }
    }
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
        playerView = findViewById(R.id.cast_player)
        exoFacade = ExoPlayerFacade(ExoPlayer.Builder(this).build()) { e -> main.post { cast.onPlayerError(e) } }
        cast = CastController(exoFacade).apply { onActiveChanged = ::showCast }
        playerView.player = exoFacade.exo
        main.post(castTicker)
    }

    /** Main thread. Shows the PlayerView instead of the mirror surface (or back). */
    private fun showCast(active: Boolean) {
        playerView.visibility = if (active) View.VISIBLE else View.GONE
        surfaceView.visibility = if (active) View.INVISIBLE else View.VISIBLE
        if (active) {
            decoder.reset()
            audio.release()
            showOverlayNow(false)
        } else {
            showOverlayNow(true)
        }
    }

    /** A mirroring stream took over while a cast was showing. */
    private fun mirrorResumed() = main.post { if (playerView.visibility == View.VISIBLE) { cast.stop(); showOverlayNow(false) } }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (playerView.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0) cast.togglePause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { cast.rate(1f); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { cast.rate(0f); return true }
                KeyEvent.KEYCODE_BACK -> { cast.endLocally(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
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
        cast.endLocally()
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
                hlsEnabled = true,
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
        main.removeCallbacks(castTicker)
        exoFacade.release()
        decoder.release()
        audio.releaseAndWait()
        nativeExecutor.shutdown()
    }

    private fun showOverlay(visible: Boolean) = runOnUiThread { showOverlayNow(visible) }

    private fun showOverlayNow(visible: Boolean) {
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
            // decoder.reset() only posts to the decoder thread and audio.release() is non-blocking
            // and thread-safe, so both are safe from native threads (showCast on main uses them too).
            decoder.reset()
            audio.release() // reusable: next onAudioFormat restarts it
            Log.i(TAG, "connection closed (reason=$reason): stopping cast if active")
            main.post { cast.stop() }
            showOverlay(true)
            setStatus(readyText())
        }

        override fun onVideoFormat(width: Int, height: Int) {
            logOnce("vfmt", "onVideoFormat ${width}x$height")
            mirrorResumed()
            decoder.onFormat(width, height)
        }

        override fun onVideoData(data: ByteArray, ptsUs: Long) {
            decoder.onData(data, ptsUs)
        }

        override fun onVideoReset(type: Int) {
            Log.i(TAG, "onVideoReset type=$type")
            decoder.reset()
            // RTP_TO_HLS_TEARDOWN (5): mirroring is handing over to a cast. The PlayerView is
            // shown by onHlsPlay; mirror audio is released there too (showCast).
            if (ResetType.handsOverToCast(type)) audio.release()
            // HLS session over (sender shutdown / EOS): release the cast; ENDED stays latched until then.
            if (ResetType.endsCast(type)) main.post { cast.stop() }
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

        override fun onHlsPlay(url: String, startPositionSec: Float) {
            Log.i(TAG, "onHlsPlay $url @$startPositionSec")
            main.post { cast.play(url, startPositionSec) }
        }

        override fun onHlsScrub(positionSec: Float) {
            main.post { cast.scrub(positionSec) }
        }

        override fun onHlsRate(rate: Float) {
            Log.i(TAG, "onHlsRate $rate")
            main.post { cast.rate(rate) }
        }

        override fun onHlsStop() {
            Log.i(TAG, "onHlsStop")
            main.post { cast.stop() }
        }

        // Native thread: returns the snapshot refreshed every 250 ms on main.
        override fun hlsPlaybackInfo(): FloatArray = cast.playbackInfo()
    }

    private companion object {
        const val TAG = "Spike"
    }
}
