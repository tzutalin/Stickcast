package com.tzuta.stickcast.service

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.tzuta.stickcast.media.CastController
import com.tzuta.stickcast.media.VideoRenderer
import com.tzuta.stickcast.nativebridge.AirPlayNative
import com.tzuta.stickcast.nativebridge.ResetType
import com.tzuta.stickcast.settings.AppSettings
import com.tzuta.stickcast.ui.CastActivity
import com.tzuta.stickcast.ui.IdleActivity
import com.tzuta.stickcast.ui.MirrorActivity
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowPowerManager

class FakeNativeServer : NativeServer {
    val calls = mutableListOf<String>()
    var startResult = true
    var listener: AirPlayNative.Listener? = null

    /** Runs inside [start] (once), before it returns, to simulate races. */
    var onStart: (() -> Unit)? = null
    val disconnects get() = calls.count { it == "disconnect" }
    val starts get() = calls.count { it.startsWith("start:") }
    val stops get() = calls.count { it == "stop" }

    override fun start(name: String, macAddress: String, keyFilePath: String, hlsEnabled: Boolean, listener: AirPlayNative.Listener): Boolean {
        calls += "start:$name"
        this.listener = listener
        val result = startResult
        onStart?.let { onStart = null; it() }
        return result
    }

    override fun stop() { calls += "stop" }

    override fun disconnect() { calls += "disconnect" }
}

@RunWith(RobolectricTestRunner::class)
class ReceiverServiceTest {
    private lateinit var context: Application
    private lateinit var fake: FakeNativeServer
    private lateinit var controller: ServiceController<ReceiverService>
    private val network: Network = ShadowNetwork.newInstance(100)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fake = FakeNativeServer()
        ReceiverService.nativeServerFactory = { fake }
        ReceiverService.executorFactory = { DirectExecutorService() }
        ReceiverService.restartDebounceMs = 1000L
        ReceiverService.startRetryDelayMs = 3000L
        ReceiverService.slowRetryDelayMs = 20_000L
        ReceiverService.sessionEndTimeoutMs = 3000L
        controller = Robolectric.buildService(ReceiverService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
        ReceiverService.nativeServerFactory = { AirPlayNativeServer() }
        ReceiverService.executorFactory = { java.util.concurrent.Executors.newSingleThreadExecutor() }
        ReceiverService.restartDebounceMs = 1000L
        ReceiverService.startRetryDelayMs = 3000L
        ReceiverService.slowRetryDelayMs = 20_000L
        ReceiverService.sessionEndTimeoutMs = 3000L
    }

    private val service get() = controller.get()
    private val appName get() = context.getString(com.tzuta.stickcast.R.string.app_name)

    private fun callback(): ConnectivityManager.NetworkCallback {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return shadowOf(cm).networkCallbacks.single()
    }

    private fun advance(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    // addLinkAddress/LinkAddress(InetAddress,int) are hidden APIs; reflection works against Robolectric's android-all.
    private fun props(ip: String): LinkProperties {
        val addr = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
            .newInstance(InetAddress.getByName(ip), 24)
        return LinkProperties().also {
            LinkProperties::class.java.getMethod("addLinkAddress", LinkAddress::class.java).invoke(it, addr)
        }
    }

    @Test
    fun restartsOnNetworkChange() {
        val cb = callback()
        cb.onAvailable(network)
        cb.onLinkPropertiesChanged(network, props("192.168.1.10"))
        advance(1500)
        assertEquals(listOf("stop", "start:$appName"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)

        // New IPv4 address on the same network: stop then start again, debounced to one restart.
        fake.calls.clear()
        cb.onLinkPropertiesChanged(network, props("192.168.1.20"))
        cb.onLinkPropertiesChanged(network, props("192.168.1.21"))
        advance(500)
        assertTrue(fake.calls.isEmpty())
        advance(1000)
        assertEquals(listOf("stop", "start:$appName"), fake.calls)
    }

    @Test
    fun sameIpDoesNotRestart() {
        val cb = callback()
        cb.onAvailable(network)
        cb.onLinkPropertiesChanged(network, props("192.168.1.10"))
        advance(1500)
        fake.calls.clear()
        cb.onLinkPropertiesChanged(network, props("192.168.1.10"))
        advance(2000)
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun networkLostStopsThenRestarts() {
        val cb = callback()
        cb.onAvailable(network)
        advance(1500)
        assertEquals(ReceiverState.Ready, service.state.value)
        fake.calls.clear()

        cb.onLost(network)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("stop"), fake.calls)
        assertEquals(ReceiverState.Stopped, service.state.value)

        cb.onAvailable(network)
        advance(1500)
        assertEquals(listOf("stop", "stop", "start:$appName"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)
    }

    private fun ready() {
        callback().onAvailable(network)
        advance(1500)
        assertEquals(ReceiverState.Ready, service.state.value)
        fake.calls.clear()
    }

    private val nativeListener get() = fake.listener!!

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun bindForActivities() {
        val binder = service.onBind(Intent())
        shadowOf(context).setComponentNameAndServiceForBindService(ComponentName(context, ReceiverService::class.java), binder)
    }

    private fun enterMirroring() {
        nativeListener.onVideoFormat(1280, 720)
        idle()
        assertTrue(service.state.value is ReceiverState.Mirroring)
    }

    private fun enterCasting(url: String = "http://localhost/x.m3u8") {
        nativeListener.onHlsPlay(url, 0f)
        idle()
        assertTrue(service.state.value is ReceiverState.Casting)
    }

    @Test
    fun leavingMirrorActivityEndsSessionButKeepsServer() {
        ready()
        bindForActivities()
        enterMirroring()
        shadowOf(context).clearNextStartedActivities()

        val activity = Robolectric.buildActivity(MirrorActivity::class.java)
        activity.create().start().resume()
        idle()
        activity.pause().stop().destroy()
        idle()

        assertEquals(1, fake.disconnects)
        assertEquals(0, fake.stops)
        assertEquals(0, fake.starts)
    }

    @Test
    fun mirrorActivityStopDoesNotDisconnectWhenCasting() {
        ready()
        bindForActivities()
        enterMirroring()
        // RTP_TO_HLS_TEARDOWN switch: state moves to Casting while MirrorActivity is still on screen.
        val activity = Robolectric.buildActivity(MirrorActivity::class.java)
        activity.create().start().resume()
        idle()
        enterCasting()
        activity.pause().stop().destroy()
        idle()

        assertEquals(0, fake.disconnects)
    }

    @Test
    fun mirrorActivityConfigurationChangeDoesNotDisconnect() {
        ready()
        bindForActivities()
        enterMirroring()
        val activity = Robolectric.buildActivity(MirrorActivity::class.java)
        activity.create().start().resume()
        idle()
        rotate(activity)
        idle()

        assertEquals(0, fake.disconnects)
    }

    @Test
    fun endSessionIsIdempotentAndIgnoredWhenReady() {
        ready()
        service.endSession()
        assertEquals(0, fake.disconnects)

        enterMirroring()
        service.endSession()
        service.endSession()
        assertEquals(1, fake.disconnects)
    }

    @Test
    fun endSessionFallsBackToReadyWhenNoCloseArrives() {
        ready()
        enterMirroring()
        service.endSession()
        advance(2500)
        assertTrue(service.state.value is ReceiverState.Mirroring)
        advance(1000)
        assertEquals(ReceiverState.Ready, service.state.value)
        assertEquals(0, fake.stops)
        assertEquals(0, fake.starts)
    }

    @Test
    fun endSessionSafetyNetDoesNotKillNewSession() {
        ready()
        enterMirroring()
        service.endSession()
        nativeListener.onConnectionClosed(0)
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)
        nativeListener.onVideoFormat(1920, 1080)
        idle()
        advance(5000)
        assertEquals(ReceiverState.Mirroring(1920, 1080), service.state.value)
    }

    @Test
    fun endSessionFallbackDoesNotKillSameSizeReconnect() {
        ready()
        enterMirroring()
        service.endSession()
        // Close and an identical-size new stream both land before the main thread runs the first state change.
        nativeListener.onConnectionClosed(0)
        nativeListener.onVideoFormat(1280, 720)
        idle()
        advance(5000)
        assertEquals(ReceiverState.Mirroring(1280, 720), service.state.value)
    }

    @Test
    fun endSessionFallbackDoesNotKillSameUrlRecast() {
        ready()
        enterCasting("http://localhost/a.m3u8")
        service.endSession()
        nativeListener.onConnectionClosed(0)
        nativeListener.onHlsPlay("http://localhost/a.m3u8", 0f)
        idle()
        advance(5000)
        assertEquals(ReceiverState.Casting("http://localhost/a.m3u8"), service.state.value)
    }

    @Test
    fun failedStartAfterDestroyDoesNotRetry() {
        fake.startResult = false
        // The start is already running on the native thread when the service is destroyed.
        fake.onStart = { controller.destroy() }
        callback().onAvailable(network)
        advance(1500)
        advance(10000)
        assertEquals(1, fake.starts)
        controller = Robolectric.buildService(ReceiverService::class.java).create() // for tearDown
    }

    @Test
    fun staleStartFailureDoesNotDuplicateRestart() {
        ReceiverService.startRetryDelayMs = 500L // shorter than the debounce, so a stale retry would fire first
        fake.startResult = false
        fake.onStart = {
            fake.startResult = true
            // A network event is queued ahead of the failure report of this very start.
            callback().onAvailable(network)
        }
        callback().onAvailable(network)
        advance(1500) // first start fails; its failure report runs after the queued restart request
        advance(5000)
        assertEquals(2, fake.starts)
        assertEquals(ReceiverState.Ready, service.state.value)
    }

    /** A real orientation change: a bare configurationChange() may be a no-op in Robolectric. */
    private fun rotate(activity: org.robolectric.android.controller.ActivityController<*>) {
        val config = android.content.res.Configuration(context.resources.configuration)
        config.orientation = if (config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            android.content.res.Configuration.ORIENTATION_PORTRAIT else android.content.res.Configuration.ORIENTATION_LANDSCAPE
        activity.configurationChange(config)
    }

    private fun castActivity(): org.robolectric.android.controller.ActivityController<CastActivity> {
        ready()
        bindForActivities()
        enterCasting()
        return Robolectric.buildActivity(CastActivity::class.java).create().start().resume().also { idle() }
    }

    @Test
    fun leavingCastActivityEndsSessionOnce() {
        val activity = castActivity()
        activity.pause().stop().destroy()
        idle()
        assertEquals(1, fake.disconnects)
        assertEquals(0, fake.stops)
    }

    @Test
    fun backInCastActivityEndsSessionOnce() {
        val activity = castActivity()
        activity.get().onKeyDown(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        activity.pause().stop().destroy()
        idle()
        assertEquals(1, fake.disconnects)
    }

    @Test
    fun castActivityConfigurationChangeKeepsCastAndSession() {
        val activity = castActivity()
        assertTrue("cast active", service.castActive)
        rotate(activity)
        idle()
        assertEquals(0, fake.disconnects)
        assertTrue("cast still active", service.castActive)
    }

    @Test
    fun foregroundNotificationAndLocksHeld() {
        assertNotNull(shadowOf(service).lastForegroundNotification)
        val lock = service.multicastLockForTest
        assertNotNull(lock)
        assertTrue("multicast lock held", lock!!.isHeld)

        controller.destroy()
        assertFalse("multicast lock released", lock.isHeld)
        controller = Robolectric.buildService(ReceiverService::class.java).create() // for tearDown
    }

    @Test
    fun wakeLockHeldOnlyDuringSession() {
        ready()
        assertNull(ShadowPowerManager.getLatestWakeLock())
        enterMirroring()
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull(lock)
        assertTrue(lock!!.isHeld)

        nativeListener.onConnectionClosed(0)
        idle()
        assertFalse(lock.isHeld)
    }

    @Test
    fun listenerDrivenTransitions() {
        ready()
        enterCasting("http://localhost/a.m3u8")
        assertEquals(ReceiverState.Casting("http://localhost/a.m3u8"), service.state.value)

        nativeListener.onHlsStop()
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)

        enterCasting()
        nativeListener.onConnectionClosed(0)
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)

        enterMirroring()
        assertEquals(ReceiverState.Mirroring(1280, 720), service.state.value)
        nativeListener.onConnectionClosed(1)
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)
        assertEquals(0, fake.stops)
    }

    @Test
    fun mirroringLaunchesMirrorActivity() {
        ready()
        shadowOf(context).clearNextStartedActivities()
        enterMirroring()
        val started = shadowOf(context).nextStartedActivity
        assertEquals(MirrorActivity::class.java.name, started.component?.className)
    }

    @Test
    fun hlsPlayIgnoredWhileStopped() {
        ready()
        callback().onLost(network)
        idle()
        assertEquals(ReceiverState.Stopped, service.state.value)
        nativeListener.onHlsPlay("http://localhost/a.m3u8", 0f)
        idle()
        assertEquals(ReceiverState.Stopped, service.state.value)
        assertNull(service.castPlayer())
    }

    @Test
    fun sideEffectsKeepStateOrderAcrossThreads() {
        ready()
        val threads = (0 until 2).map { n ->
            Thread {
                repeat(300) {
                    if ((it + n) % 2 == 0) nativeListener.onVideoFormat(1280, 720) else nativeListener.onConnectionClosed(0)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        idle()
        idle()
        val s = service.state.value
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val text = shadowOf(nm.activeNotifications.first { it.id == 1 }.notification).contentText.toString()
        assertEquals(if (s is ReceiverState.Mirroring) "Mirroring" else "Ready", text)
        assertEquals(s is ReceiverState.Mirroring, ShadowPowerManager.getLatestWakeLock()?.isHeld ?: false)
    }

    @Test
    fun pictureSizeClearedOnClose() {
        ready()
        service.onPictureSizeForTest(1280, 720)
        assertEquals(1280 to 720, service.currentPictureSize())
        nativeListener.onConnectionClosed(0)
        idle()
        assertNull(service.currentPictureSize())

        service.onPictureSizeForTest(640, 480)
        nativeListener.onVideoFormat(1920, 1080)
        idle()
        assertNull(service.currentPictureSize())
    }

    @Test
    fun notificationOpensIdleActivity() {
        val pi = shadowOf(shadowOf(service).lastForegroundNotification.contentIntent)
        assertEquals(IdleActivity::class.java.name, pi.savedIntent.component?.className)
    }

    @Test
    fun startFailureLeavesStopped() {
        fake.startResult = false
        val cb = callback()
        cb.onAvailable(network)
        advance(1500)
        assertEquals(ReceiverState.Stopped, service.state.value)
    }

    @Test
    fun startFailureRetriesThreeTimesThenRetriesSlowlyAndFlagsFailure() {
        fake.startResult = false
        callback().onAvailable(network)
        advance(1500)
        assertEquals(1, fake.starts)
        advance(3000)
        assertEquals(2, fake.starts)
        advance(3000)
        assertEquals(3, fake.starts)
        assertFalse(service.startFailed)
        advance(3000)
        assertEquals(4, fake.starts)
        assertTrue("fast retries exhausted", service.startFailed)
        assertEquals(ReceiverState.Stopped, service.state.value)
        assertEquals("Receiver failed to start \u2014 retrying", notificationText())

        advance(19_000)
        assertEquals(4, fake.starts)
        advance(1_500)
        assertEquals(5, fake.starts)
        advance(20_000)
        assertEquals(6, fake.starts)
        assertTrue(service.startFailed)

        // The slow retry finally works: flag cleared, Ready.
        fake.startResult = true
        advance(20_000)
        assertEquals(7, fake.starts)
        assertEquals(ReceiverState.Ready, service.state.value)
        assertFalse(service.startFailed)
        assertEquals("Ready", notificationText())
        advance(60_000)
        assertEquals(7, fake.starts)
    }

    @Test
    fun slowRetryStopsWhenNetworkIsLost() {
        fake.startResult = false
        val cb = callback()
        cb.onAvailable(network)
        advance(1500 + 9000 + 500)
        assertEquals(4, fake.starts)
        assertTrue(service.startFailed)
        cb.onLost(network)
        idle()
        assertFalse(service.startFailed)
        advance(120_000)
        assertEquals(4, fake.starts)
    }

    @Test
    fun slowRetryStopsAfterDestroy() {
        fake.startResult = false
        callback().onAvailable(network)
        advance(1500 + 9000 + 500)
        assertEquals(4, fake.starts)
        controller.destroy()
        advance(120_000)
        assertEquals(4, fake.starts)
        controller = Robolectric.buildService(ReceiverService::class.java).create() // for tearDown
    }

    private fun notificationText(): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        return shadowOf(nm.activeNotifications.first { it.id == 1 }.notification).contentText.toString()
    }

    @Test
    fun rtpShutdownWhileMirroringEndsMirroringWithConnectionOpen() {
        ready()
        enterMirroring()
        nativeListener.onAudioFormat(8, 480)
        nativeListener.onVideoReset(ResetType.RTP_SHUTDOWN) // mirror TEARDOWN; no onConnectionClosed follows
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)
        assertEquals(0, fake.disconnects)
        assertEquals(0, fake.stops)
        // The sender can mirror again on the same connection.
        enterMirroring()
    }

    @Test
    fun rtpShutdownIsIgnoredWhileCastingOrReady() {
        ready()
        nativeListener.onVideoReset(ResetType.RTP_SHUTDOWN)
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)
        enterCasting()
        nativeListener.onVideoReset(ResetType.RTP_SHUTDOWN)
        idle()
        assertTrue(service.state.value is ReceiverState.Casting)
    }

    @Test
    fun mirrorToCastSwitchKeepsCastingWithRtpToHlsReset() {
        ready()
        enterMirroring()
        nativeListener.onVideoReset(ResetType.RTP_TO_HLS_TEARDOWN)
        idle()
        assertTrue("still mirroring until the cast starts", service.state.value is ReceiverState.Mirroring)
        enterCasting()
    }

    @Test
    fun lateCallbackAfterDestroyDoesNotLaunchOrNotify() {
        ready()
        val listener = nativeListener
        controller.destroy()
        shadowOf(context).clearNextStartedActivities()
        listener.onVideoFormat(1280, 720) // a callback from the still-stopping native server
        idle()
        assertNull(shadowOf(context).nextStartedActivity)
        controller = Robolectric.buildService(ReceiverService::class.java).create() // for tearDown
    }

    /** True if a task is due within the ticker interval (other, longer timers may exist). */
    private fun tickerDue(): Boolean {
        val next = shadowOf(Looper.getMainLooper()).nextScheduledTaskTime.toMillis()
        return next != 0L && next - android.os.SystemClock.uptimeMillis() <= CastController.REFRESH_INTERVAL_MS
    }

    /** The Fire TV screensaver covers new activities: a session must wake the screen, then let it be. */
    private fun assertScreenWoken() {
        val lock = service.screenWakeLockForTest
        assertNotNull("screen woken", lock)
        assertEquals("stickcast:wake", shadowOf(lock).tag)
        assertEquals(1, shadowOf(lock).timesHeld)
        assertFalse("wake-up lock not kept", lock!!.isHeld)
    }

    @Test
    fun castWakesTheScreen() {
        ready()
        assertNull(service.screenWakeLockForTest)
        enterCasting()
        assertScreenWoken()
    }

    @Test
    fun mirroringWakesTheScreen() {
        ready()
        enterMirroring()
        assertScreenWoken()
        assertTrue("session lock still held", ShadowPowerManager.getLatestWakeLock()!!.isHeld)
    }

    @Test
    fun castTickerRunsOnlyWhileCastIsActive() {
        ready()
        advance(1000)
        assertFalse("no ticker before any cast", tickerDue())
        enterCasting()
        assertTrue(service.castActive)
        assertTrue("ticker scheduled during cast", tickerDue())

        nativeListener.onHlsStop()
        idle()
        assertFalse(service.castActive)
        advance(1000)
        assertFalse("ticker stopped after cast", tickerDue())

        enterCasting() // a second cast restarts it
        assertTrue(tickerDue())
    }

    @Test
    fun duplicateConnectionClosedIsHarmless() {
        ready()
        enterMirroring()
        nativeListener.onConnectionClosed(0)
        nativeListener.onConnectionClosed(1) // reset followed by destroy for the same connection
        nativeListener.onConnectionClosed(0)
        idle()
        assertEquals(ReceiverState.Ready, service.state.value)
        assertNull(service.currentPictureSize())
        enterMirroring()
        assertEquals(ReceiverState.Mirroring(1280, 720), service.state.value)
    }

    @Test
    fun secondConnectionVideoFormatRecreatesVideoDecoder() {
        class Handle(val w: Int, val h: Int) : VideoRenderer.CodecHandle {
            @Volatile var released = false
            override fun queueInput(data: ByteArray, ptsUs: Long) = true
            override fun drainOutput(onPictureSize: (Int, Int) -> Unit) = Unit
            override fun release() { released = true }
        }
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun annexB(vararg nals: ByteArray) = nals.fold(ByteArray(0)) { acc, n -> acc + hex("00000001") + n }
        val sps1080 = hex("67640028acd940780227e5c044000003000400000300f03c60c658")
        val sps500 = hex("6764001facd94080089e7970110000030001000003003c0f183196")
        val pps = hex("68ebe3cb22c0")
        val idr = hex("6588840000")

        val handles = java.util.concurrent.CopyOnWriteArrayList<Handle>()
        ReceiverService.videoCodecFactory = { f, _ ->
            Handle(f.getInteger(android.media.MediaFormat.KEY_WIDTH), f.getInteger(android.media.MediaFormat.KEY_HEIGHT)).also { handles.add(it) }
        }
        try {
            // The factory is read at construction, so rebuild the service for this test.
            controller.destroy()
            controller = Robolectric.buildService(ReceiverService::class.java).create()
            ready()
            service.setMirrorSurface(android.view.Surface(android.graphics.SurfaceTexture(0)))

            nativeListener.onVideoFormat(1920, 1080)
            nativeListener.onVideoData(annexB(sps1080, pps), 0)
            nativeListener.onVideoData(annexB(idr), 1)
            assertTrue(service.videoForTest.awaitIdle())
            idle()
            assertEquals(1, handles.size)
            assertEquals(ReceiverState.Mirroring(1920, 1080), service.state.value)

            // A second phone takes over (NOHOLD) and starts its own mirror stream with a different SPS.
            nativeListener.onVideoFormat(500, 1080)
            nativeListener.onVideoData(annexB(sps500, pps), 2)
            nativeListener.onVideoData(annexB(idr), 3)
            assertTrue(service.videoForTest.awaitIdle())
            idle()
            assertEquals(2, handles.size)
            assertTrue("old decoder released", handles[0].released)
            assertFalse(handles[1].released)
            assertEquals(500 to 1080, handles[1].w to handles[1].h)
            assertEquals(ReceiverState.Mirroring(500, 1080), service.state.value)
        } finally {
            ReceiverService.videoCodecFactory = { f, s -> VideoRenderer.AndroidCodecHandle.create(f, s) }
        }
    }

    @Test
    fun startRetrySucceedsLater() {
        fake.startResult = false
        callback().onAvailable(network)
        advance(1500)
        fake.startResult = true
        advance(3000)
        assertEquals(ReceiverState.Ready, service.state.value)
    }

    @Test
    fun renameRestartsNativeOnceWithSanitizedName() {
        ready()
        service.rename("  Living.Room\n TV ")
        service.rename("  Living.Room\n TV ") // same effective name again: still one restart
        advance(500)
        assertTrue(fake.calls.isEmpty())
        advance(1000)
        assertEquals(listOf("stop", "start:LivingRoom TV"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)
        assertEquals("LivingRoom TV", AppSettings.from(context).receiverName)
    }

    @Test
    fun renameToSameNameDoesNotRestart() {
        ready()
        service.rename(AppSettings.from(context).receiverName)
        advance(3000)
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun rapidRenamesRestartOnceWithLastName() {
        ready()
        service.rename("One")
        service.rename("Two")
        advance(1500)
        assertEquals(listOf("stop", "start:Two"), fake.calls)
    }

    @Test
    fun renameWhileMirroringDefersRestartUntilReady() {
        ready()
        enterMirroring()
        fake.calls.clear()
        assertEquals(RenameResult.Deferred, service.rename("New Name"))
        advance(5000)
        assertTrue("no stop/start during a session", fake.calls.isEmpty())
        assertTrue(service.state.value is ReceiverState.Mirroring)
        assertEquals("New Name", AppSettings.from(context).receiverName)

        nativeListener.onConnectionClosed(0)
        advance(1500)
        assertEquals(listOf("stop", "start:New Name"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)

        advance(5000)
        assertEquals("exactly one restart", 1, fake.starts)
    }

    @Test
    fun renameWhileCastingDefersRestartUntilReady() {
        ready()
        enterCasting()
        fake.calls.clear()
        assertEquals(RenameResult.Deferred, service.rename("Cast Name"))
        advance(5000)
        assertTrue(fake.calls.isEmpty())
        nativeListener.onHlsStop()
        advance(1500)
        assertEquals(listOf("stop", "start:Cast Name"), fake.calls)
    }

    @Test
    fun deferredRenameChangedAgainRestartsOnceWithLastName() {
        ready()
        enterMirroring()
        fake.calls.clear()
        service.rename("One")
        service.rename("Two")
        nativeListener.onConnectionClosed(0)
        advance(1500)
        assertEquals(listOf("stop", "start:Two"), fake.calls)
    }

    @Test
    fun deferredRenameRevertedBeforeSessionEndsDoesNotRestart() {
        ready()
        val original = AppSettings.from(context).receiverName
        enterMirroring()
        fake.calls.clear()
        service.rename("Temp")
        service.rename(original)
        nativeListener.onConnectionClosed(0)
        advance(5000)
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun deferredRestartSkippedWhenNewSessionStartsInsideDebounce() {
        ready()
        enterMirroring()
        fake.calls.clear()
        service.rename("Late Name")
        nativeListener.onConnectionClosed(0) // Ready: restart scheduled, debounce running
        advance(500)
        enterMirroring() // sender reconnects before the debounce fires
        advance(2000)
        assertTrue("restart must not drop the new session", fake.calls.isEmpty())
        assertTrue(service.state.value is ReceiverState.Mirroring)

        nativeListener.onConnectionClosed(0) // pending rename still applies on the next Ready
        advance(1500)
        assertEquals(listOf("stop", "start:Late Name"), fake.calls)
    }

    @Test
    fun networkRestartStillFiresDuringSessionWithPendingRename() {
        val cb = callback()
        cb.onAvailable(network)
        cb.onLinkPropertiesChanged(network, props("192.168.1.10"))
        advance(1500)
        enterMirroring()
        fake.calls.clear()
        service.rename("Net Name")
        cb.onLinkPropertiesChanged(network, props("192.168.1.20"))
        advance(1500)
        assertEquals(listOf("stop", "start:Net Name"), fake.calls)
    }

    @Test
    fun renameInReadyRestartsWhenNameWasNeverAnnounced() {
        ready()
        AppSettings.from(context).receiverName = "Unannounced" // stored but never started under it
        assertEquals(RenameResult.Applied, service.rename("Unannounced"))
        advance(1500)
        assertEquals(listOf("stop", "start:Unannounced"), fake.calls)
    }

    @Test
    fun renameWhileReadyAppliesImmediately() {
        ready()
        assertEquals(RenameResult.Applied, service.rename("Now"))
        advance(1500)
        assertEquals(listOf("stop", "start:Now"), fake.calls)
    }

    @Test
    fun renameToSameNameReportsUnchanged() {
        ready()
        assertEquals(RenameResult.Unchanged, service.rename(AppSettings.from(context).receiverName))
    }

    @Test
    fun bootReceiverRespectsSetting() {
        val settings = AppSettings.from(context)
        val boot = Intent(Intent.ACTION_BOOT_COMPLETED)

        settings.startOnBoot = false
        BootReceiver().onReceive(context, boot)
        assertNull(shadowOf(context).nextStartedService)

        settings.startOnBoot = true
        BootReceiver().onReceive(context, boot)
        assertEquals(ReceiverService::class.java.name, shadowOf(context).nextStartedService.component?.className)
    }
}
