package com.tzuta.stickcast.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.ExoPlayer
import com.tzuta.stickcast.R
import com.tzuta.stickcast.media.AudioRenderer
import com.tzuta.stickcast.media.CastController
import com.tzuta.stickcast.media.ExoPlayerFacade
import com.tzuta.stickcast.media.VideoRenderer
import com.tzuta.stickcast.nativebridge.AirPlayNative
import com.tzuta.stickcast.nativebridge.DeviceIdentity
import com.tzuta.stickcast.nativebridge.ResetType
import com.tzuta.stickcast.settings.AppSettings
import com.tzuta.stickcast.ui.CastActivity
import com.tzuta.stickcast.ui.IdleActivity
import com.tzuta.stickcast.ui.MirrorActivity
import java.net.Inet4Address
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Outcome of [ReceiverService.rename]. */
enum class RenameResult {
    /** The stored name did not change. */
    Unchanged,

    /** Stored, and the receiver re-announces shortly. */
    Applied,

    /** Stored; the restart waits until the current mirror/cast session ends. */
    Deferred,
}

/**
 * Foreground service that owns the receiver: native AirPlay server, renderers, HLS player and
 * network handling. Activities are only displays; they bind to attach surfaces/players.
 *
 * Threading: [nativeExecutor] is the only thread that calls [NativeServer.start]/[NativeServer.stop]
 * (never from a listener callback, which would deadlock with the native thread join). Listener
 * callbacks arrive on native threads and only touch thread-safe renderers, [dispatch], or post to main.
 */
class ReceiverService : Service() {
    inner class LocalBinder : Binder() {
        val service: ReceiverService get() = this@ReceiverService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val nativeExecutor: ExecutorService = executorFactory()
    private lateinit var server: NativeServer

    private val stateFlow = MutableStateFlow<ReceiverState>(ReceiverState.Stopped)
    val state: StateFlow<ReceiverState> get() = stateFlow
    private val stateListeners = CopyOnWriteArrayList<(ReceiverState) -> Unit>()

    private var multicastLock: WifiManager.MulticastLock? = null
    internal val multicastLockForTest: WifiManager.MulticastLock? get() = multicastLock
    private var wakeLock: PowerManager.WakeLock? = null

    private val video = VideoRenderer(
        codecFactory = videoCodecFactory,
        onPictureSize = { w, h -> main.post { onPictureSize(w, h) } },
    )
    internal val videoForTest: VideoRenderer get() = video
    private val audio = AudioRenderer()

    // Mirror display attachment (main thread).
    private var pictureSize: Pair<Int, Int>? = null
    private var pictureSizeListener: ((Int, Int) -> Unit)? = null

    // Local HLS playback. Created on first use on the main thread; hlsPlaybackInfo (native thread) only reads.
    private var exoFacade: ExoPlayerFacade? = null
    @Volatile private var cast: CastController? = null
    var castActive = false
        private set

    /** Refreshes the playback snapshot; only scheduled while a cast is active. */
    private val castTicker = object : Runnable {
        override fun run() {
            cast?.refresh()
            main.postDelayed(this, CastController.REFRESH_INTERVAL_MS)
        }
    }

    /**
     * True once the fast start retries are exhausted and the service keeps retrying slowly. Main thread
     * writes; cleared by a successful start, a network loss or a fresh network-triggered restart.
     */
    @Volatile var startFailed = false
        private set

    // Network tracking (main thread).
    private var connectivity: ConnectivityManager? = null
    private var currentNetwork: Network? = null
    private var currentIpv4: Set<String>? = null
    private var startAttempt = 0

    /** Bumped by every restart request; a start-failure report from an older generation is stale. */
    private var startGeneration = 0
    @Volatile private var destroyed = false
    private val restartRunnable = Runnable {
        // A rename-only restart must not drop a session that started inside the debounce window; the
        // pending rename then fires on the next Ready. Network-triggered restarts always run.
        if (!networkRestartRequested && renamePending && isInSession()) return@Runnable
        startAttempt = 0
        setStartFailed(false)
        restartNative()
    }
    private val retryRunnable = Runnable { restartNative() }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            main.post {
                currentNetwork = network
                currentIpv4 = null
                dispatch(ReceiverEvent.NetworkAvailable)
                scheduleRestart()
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val ips = linkProperties.linkAddresses.filter { it.address is Inet4Address }.map { it.address.hostAddress.orEmpty() }.toSet()
            main.post {
                if (network != currentNetwork) return@post
                val previous = currentIpv4
                currentIpv4 = ips
                // First sample belongs to the start scheduled by onAvailable; later IP changes re-announce.
                if (previous != null && previous != ips) scheduleRestart()
            }
        }

        override fun onLost(network: Network) {
            main.post {
                if (network != currentNetwork) return@post
                currentNetwork = null
                currentIpv4 = null
                main.removeCallbacks(restartRunnable)
                networkRestartRequested = false
                main.removeCallbacks(retryRunnable)
                startGeneration++
                setStartFailed(false)
                dispatch(ReceiverEvent.NetworkLost)
                resetMedia()
                nativeExecutor.execute {
                    server.stop()
                    dispatch(ReceiverEvent.Stopped) // a queued start may have reported Started after the loss
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        server = nativeServerFactory()
        createChannel()
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(ReceiverState.Stopped), foregroundType())
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // mDNS needs multicast for as long as we advertise, not only while mirroring.
        multicastLock = wifi.createMulticastLock("airplay-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        connectivity = (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).also {
            // Fires onAvailable immediately for the current default network, which starts the server.
            it.registerDefaultNetworkCallback(networkCallback)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        destroyed = true // first: no retry/restart/endSession may touch the executor after this
        currentNetwork = null
        connectivity?.unregisterNetworkCallback(networkCallback)
        main.removeCallbacksAndMessages(null)
        nativeExecutor.execute { server.stop() }
        nativeExecutor.shutdown()
        releaseWakeLock()
        video.release()
        audio.releaseAndWait()
        exoFacade?.release()
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
        super.onDestroy()
    }

    // ---- state ----

    /** Thread-safe: applies [event] and runs side effects of any state change on the main thread. */
    private fun dispatch(event: ReceiverEvent) {
        // Posting inside the lock keeps the side effects in the same order as the state changes.
        synchronized(stateFlow) {
            if (event !is ReceiverEvent.Connected && event !is ReceiverEvent.NetworkAvailable) sessionEvents++
            val old = stateFlow.value
            val new = reduce(old, event)
            stateFlow.value = new
            if (old != new) main.post { onStateChanged(old, new) }
        }
    }

    private fun onStateChanged(old: ReceiverState, new: ReceiverState) {
        if (destroyed) return // a late callback from the stopping native server must not re-post or launch anything
        if (new is ReceiverState.Mirroring && old !is ReceiverState.Mirroring) launchActivity(MirrorActivity::class.java)
        updateWakeLock(new)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(new))
        if (new == ReceiverState.Ready && renamePending && currentNetwork != null) scheduleRestart(renameOnly = true)
        notifyStateListeners()
    }

    /**
     * Ends the current mirror/cast session from the TV side (Back/Home): drops the sender through the
     * native server (which stays up and discoverable). The resulting onConnectionClosed moves the state
     * to Ready; if none arrives within [sessionEndTimeoutMs] the state is forced to Ready locally.
     * Main thread. Idempotent while an end is pending.
     */
    fun endSession() {
        if (destroyed) return
        val from = stateFlow.value
        if (from !is ReceiverState.Mirroring && from !is ReceiverState.Casting) return
        if (endPending()) return
        synchronized(stateFlow) { endBaseline = sessionEvents; ending = true }
        Log.i(TAG, "endSession from $from")
        nativeExecutor.execute { server.disconnect() }
        main.removeCallbacks(sessionEndFallback)
        main.postDelayed(sessionEndFallback, sessionEndTimeoutMs)
    }

    // An end is pending until any session event (close, new stream, ...) is dispatched after it was
    // requested. Counting events, not comparing states, also covers a new session equal to the old one.
    private var sessionEvents = 0
    private var endBaseline = 0
    private var ending = false

    private fun endPending(): Boolean = synchronized(stateFlow) { ending && sessionEvents == endBaseline }

    private val sessionEndFallback = Runnable {
        if (!endPending()) return@Runnable
        Log.w(TAG, "no onConnectionClosed after endSession; going Ready locally")
        video.reset()
        audio.release()
        cast?.stop()
        pictureSize = null
        dispatch(ReceiverEvent.Closed(0))
    }

    /** Called on the main thread (immediately with the current state). Activities finish themselves from it. */
    fun addStateListener(listener: (ReceiverState) -> Unit) {
        stateListeners.add(listener)
        listener(stateFlow.value)
    }

    fun removeStateListener(listener: (ReceiverState) -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateListeners() {
        val s = stateFlow.value
        stateListeners.forEach { it(s) }
    }

    private fun updateWakeLock(s: ReceiverState) {
        if (s is ReceiverState.Mirroring || s is ReceiverState.Casting) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stickcast:session")
                    .apply { setReferenceCounted(false); acquire() }
            }
        } else releaseWakeLock()
    }

    internal var screenWakeLockForTest: PowerManager.WakeLock? = null
        private set

    /**
     * Turns the screen on and ends the screensaver (a dream), which otherwise stays on top of the cast or
     * mirror activity: the video plays, but behind the screensaver. Acquiring a screen wake lock with
     * ACQUIRE_CAUSES_WAKEUP wakes the device; releasing it right away leaves keeping the screen on to the
     * activity's FLAG_KEEP_SCREEN_ON.
     */
    @Suppress("DEPRECATION") // SCREEN_BRIGHT_WAKE_LOCK: the only way for an app to wake the screen from a service
    private fun wakeScreen() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        runCatching {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE, "stickcast:wake").apply {
                setReferenceCounted(false)
                acquire(WAKE_SCREEN_MS)
                release()
                screenWakeLockForTest = this
            }
        }.onFailure { Log.w(TAG, "cannot wake the screen", it) }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    // ---- native server ----

    /**
     * Main thread. Stores the (sanitized) receiver name. If it changed and a network exists, re-announces
     * under the new name through the debounced restart path, except during a mirror/cast session: the
     * restart would drop the sender, so it is deferred until the state returns to Ready ([onStateChanged]).
     * Without a network the next onAvailable restart picks the name up.
     */
    fun rename(newName: String): RenameResult {
        if (destroyed) return RenameResult.Unchanged
        val settings = AppSettings.from(this)
        val before = settings.receiverName
        settings.receiverName = newName
        val after = settings.receiverName
        val inSession = isInSession()
        return when {
            inSession -> {
                // Compare with the name the running server announces, so a revert cancels the pending restart.
                renamePending = after != announcedName
                if (renamePending) RenameResult.Deferred else RenameResult.Unchanged
            }
            after == before && after == announcedName -> RenameResult.Unchanged
            else -> {
                if (currentNetwork != null) scheduleRestart(renameOnly = true)
                RenameResult.Applied
            }
        }
    }

    /** Main thread. Name changed during a session; restart once the session is over. */
    private var renamePending = false

    /** Main thread. A network-triggered restart is queued; cleared by [restartNative]. */
    private var networkRestartRequested = false

    private fun isInSession() = stateFlow.value.let { it is ReceiverState.Mirroring || it is ReceiverState.Casting }

    /** Main thread. The name the native server was last started with. */
    private var announcedName: String? = null

    /** Main thread. Debounced so a burst of network callbacks causes one stop+start. */
    private fun scheduleRestart(renameOnly: Boolean = false) {
        if (!renameOnly) networkRestartRequested = true
        startGeneration++
        main.removeCallbacks(restartRunnable)
        main.removeCallbacks(retryRunnable)
        main.postDelayed(restartRunnable, restartDebounceMs)
    }

    /** Re-announce on the (possibly new) network so mdnsd re-samples the IPv4 address. */
    private fun restartNative() {
        if (destroyed) return
        val generation = ++startGeneration
        main.removeCallbacks(retryRunnable)
        dispatch(ReceiverEvent.Stopped)
        resetMedia()
        pictureSize = null
        val settings = AppSettings.from(this)
        val mac = DeviceIdentity.macAddress(DeviceIdentity.prefs(this))
        val keyPath = DeviceIdentity.keyFile(this).absolutePath
        val name = settings.receiverName
        announcedName = name
        renamePending = false
        networkRestartRequested = false
        nativeExecutor.execute {
            server.stop()
            val ok = server.start(name, mac, keyPath, true, listener)
            Log.i(TAG, "native start ok=$ok")
            if (ok) {
                main.post { if (generation == startGeneration) setStartFailed(false) }
                dispatch(ReceiverEvent.Started)
            } else {
                main.post { if (generation == startGeneration) scheduleStartRetry() }
            }
        }
    }

    /**
     * Main thread. A failed start (e.g. port still held after a rapid stop) is retried a few times
     * quickly, then every [slowRetryDelayMs] for as long as a network exists, with [startFailed] set so
     * the UI can say so.
     */
    private fun scheduleStartRetry() {
        if (destroyed || currentNetwork == null) return // network gone: the next onAvailable restarts
        main.removeCallbacks(retryRunnable)
        if (startAttempt >= MAX_START_RETRIES) {
            Log.e(TAG, "native start failed after $startAttempt fast retries; retrying every ${slowRetryDelayMs}ms")
            setStartFailed(true)
            main.postDelayed(retryRunnable, slowRetryDelayMs)
            return
        }
        startAttempt++
        Log.w(TAG, "native start failed; retry $startAttempt/$MAX_START_RETRIES in ${startRetryDelayMs}ms")
        main.postDelayed(retryRunnable, startRetryDelayMs)
    }

    private fun setStartFailed(value: Boolean) {
        if (startFailed == value) return
        startFailed = value
        if (destroyed) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(stateFlow.value))
        notifyStateListeners()
    }

    /** Drops any decoder/audio/cast session (safe from any thread except where noted). */
    private fun resetMedia() {
        video.reset()
        audio.release()
        main.post { cast?.stop() }
    }

    // ---- display attachment (main thread, via binder) ----

    fun setMirrorSurface(surface: Surface?) = video.setSurface(surface)

    /** Latest displayed picture size, or null before the first frame of a session. */
    fun currentPictureSize(): Pair<Int, Int>? = pictureSize

    fun setPictureSizeListener(listener: ((Int, Int) -> Unit)?) {
        pictureSizeListener = listener
    }

    internal fun onPictureSizeForTest(w: Int, h: Int) = onPictureSize(w, h)

    private fun onPictureSize(w: Int, h: Int) {
        Log.i(TAG, "picture ${w}x$h")
        pictureSize = w to h
        pictureSizeListener?.invoke(w, h)
    }

    /** The player CastActivity attaches its PlayerView to; null until a cast has started. */
    fun castPlayer(): ExoPlayer? = exoFacade?.exo

    fun castTogglePause() { cast?.togglePause() }

    fun castEndLocally() { cast?.endLocally() }

    /** Media-key play/pause from the remote: rate > 0 plays, otherwise pauses. */
    fun castRate(rate: Float) { cast?.rate(rate) }

    private fun castController(): CastController {
        cast?.let { return it }
        val facade = ExoPlayerFacade(ExoPlayer.Builder(this).build()) { e -> main.post { cast?.onPlayerError(e) } }
        exoFacade = facade
        return CastController(facade).apply {
            onActiveChanged = ::onCastActiveChanged
            cast = this
        }
    }

    private fun onCastActiveChanged(active: Boolean) {
        castActive = active
        main.removeCallbacks(castTicker)
        if (active) {
            main.post(castTicker)
            video.reset()
            audio.release()
            launchActivity(CastActivity::class.java)
        }
        notifyStateListeners()
    }

    /**
     * Fire OS 7 (API 28) lets a foreground service start activities. On API 29+/Fire OS 8 background
     * activity start limits apply and this would need a full-screen-intent notification instead.
     */
    private fun launchActivity(cls: Class<*>) {
        wakeScreen()
        try {
            startActivity(Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: RuntimeException) {
            Log.e(TAG, "cannot start ${cls.simpleName}", e)
        }
    }

    // ---- notification ----

    private fun foregroundType(): Int =
        // connectedDevice (not mediaPlayback): allowed to start from BOOT_COMPLETED on Android 15+, and its
        // runtime prerequisite is met by CHANGE_WIFI_MULTICAST_STATE. Ignored below API 29.
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(s: ReceiverState): Notification {
        val text = getString(
            when (s) {
                ReceiverState.Stopped -> if (startFailed) R.string.notification_failed else R.string.notification_stopped
                ReceiverState.Ready -> R.string.status_ready
                is ReceiverState.Mirroring -> R.string.status_mirroring
                is ReceiverState.Casting -> R.string.status_casting
            },
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, IdleActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    // ---- native callbacks (native threads) ----

    private val logged = HashSet<String>()
    private fun logOnce(key: String, msg: String) {
        if (synchronized(logged) { logged.add(key) }) Log.i(TAG, msg)
    }

    private val listener = object : AirPlayNative.Listener {
        override fun onConnectionOpened() {
            logOnce("open", "onConnectionOpened")
            dispatch(ReceiverEvent.Connected)
        }

        override fun onConnectionClosed(reason: Int) {
            Log.i(TAG, "onConnectionClosed reason=$reason: stopping mirror/cast")
            // reset()/release() only post to their own threads, so they are safe here.
            video.reset()
            audio.release() // reusable: next onAudioFormat restarts it
            main.post { cast?.stop(); pictureSize = null }
            dispatch(ReceiverEvent.Closed(reason))
        }

        override fun onVideoFormat(width: Int, height: Int) {
            logOnce("vfmt", "onVideoFormat ${width}x$height")
            // A mirroring stream took over while a cast was showing.
            main.post { pictureSize = null; if (castActive) cast?.stop() }
            video.onFormat(width, height)
            dispatch(ReceiverEvent.VideoFormat(width, height))
        }

        override fun onVideoData(data: ByteArray, ptsUs: Long) {
            video.queue(data, ptsUs)
        }

        override fun onVideoReset(type: Int) {
            Log.i(TAG, "onVideoReset type=$type")
            video.reset()
            // Mirror TEARDOWN (stream 110) arrives without the RAOP connection closing, so no
            // onConnectionClosed follows: end mirroring here (a cast or Ready state is left alone).
            if (ResetType.endsMirror(type) && stateFlow.value is ReceiverState.Mirroring) {
                audio.release()
                main.post { pictureSize = null }
                dispatch(ReceiverEvent.Closed(0))
            }
            // RTP_TO_HLS_TEARDOWN: mirroring hands over to a cast (onHlsPlay follows).
            if (ResetType.handsOverToCast(type)) audio.release()
            // HLS session over (sender shutdown / EOS): release the cast.
            if (ResetType.endsCast(type)) {
                main.post { cast?.stop() }
                dispatch(ReceiverEvent.HlsStop)
            }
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
            if (stateFlow.value == ReceiverState.Stopped) {
                Log.w(TAG, "onHlsPlay ignored while stopped")
                return
            }
            dispatch(ReceiverEvent.HlsPlay(url))
            main.post { castController().play(url, startPositionSec) }
        }

        override fun onHlsScrub(positionSec: Float) {
            main.post { cast?.scrub(positionSec) }
        }

        override fun onHlsRate(rate: Float) {
            Log.i(TAG, "onHlsRate $rate")
            main.post { cast?.rate(rate) }
        }

        override fun onHlsStop() {
            Log.i(TAG, "onHlsStop")
            main.post { cast?.stop() }
            dispatch(ReceiverEvent.HlsStop)
        }

        // Native thread: returns the snapshot refreshed every 250 ms on main.
        override fun hlsPlaybackInfo(): FloatArray = cast?.playbackInfo() ?: floatArrayOf(0f, 0f, 0f)
    }

    companion object {
        private const val TAG = "ReceiverService"
        private const val CHANNEL_ID = "receiver"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_SCREEN_MS = 1_000L
        private const val MAX_START_RETRIES = 3

        /** Test seams. */
        internal var nativeServerFactory: () -> NativeServer = { AirPlayNativeServer() }
        internal var executorFactory: () -> ExecutorService = { Executors.newSingleThreadExecutor() }
        internal var restartDebounceMs = 1000L
        internal var startRetryDelayMs = 3000L
        internal var slowRetryDelayMs = 20_000L
        internal var videoCodecFactory: (android.media.MediaFormat, Surface) -> VideoRenderer.CodecHandle =
            { f, s -> VideoRenderer.AndroidCodecHandle.create(f, s) }
        internal var sessionEndTimeoutMs = 3000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ReceiverService::class.java))
        }
    }
}
