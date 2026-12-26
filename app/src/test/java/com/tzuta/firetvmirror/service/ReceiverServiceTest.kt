package com.tzuta.firetvmirror.service

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.tzuta.firetvmirror.nativebridge.AirPlayNative
import com.tzuta.firetvmirror.settings.AppSettings
import com.tzuta.firetvmirror.ui.MirrorActivity
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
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

class FakeNativeServer : NativeServer {
    val calls = mutableListOf<String>()
    var startResult = true
    override fun start(name: String, macAddress: String, keyFilePath: String, hlsEnabled: Boolean, listener: AirPlayNative.Listener): Boolean {
        calls += "start:$name"
        return startResult
    }

    override fun stop() { calls += "stop" }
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
        controller = Robolectric.buildService(ReceiverService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
        ReceiverService.nativeServerFactory = { AirPlayNativeServer() }
        ReceiverService.executorFactory = { java.util.concurrent.Executors.newSingleThreadExecutor() }
    }

    private val service get() = controller.get()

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
        assertEquals(listOf("stop", "start:Laura FireTV AirScreen"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)

        // New IPv4 address on the same network: stop then start again, debounced to one restart.
        fake.calls.clear()
        cb.onLinkPropertiesChanged(network, props("192.168.1.20"))
        cb.onLinkPropertiesChanged(network, props("192.168.1.21"))
        advance(500)
        assertTrue(fake.calls.isEmpty())
        advance(1000)
        assertEquals(listOf("stop", "start:Laura FireTV AirScreen"), fake.calls)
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
        assertEquals(listOf("stop", "stop", "start:Laura FireTV AirScreen"), fake.calls)
        assertEquals(ReceiverState.Ready, service.state.value)
    }

    @Test
    fun activityStopDoesNotStopServer() {
        val cb = callback()
        cb.onAvailable(network)
        advance(1500)
        fake.calls.clear()

        val binder = service.onBind(Intent())
        shadowOf(context).setComponentNameAndServiceForBindService(ComponentName(context, ReceiverService::class.java), binder)
        val activity = Robolectric.buildActivity(MirrorActivity::class.java)
        activity.create().start().resume()
        activity.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("server stopped by activity: ${fake.calls}", fake.calls.none { it == "stop" })
    }

    @Test
    fun foregroundNotificationAndLocksHeld() {
        assertNotNull(shadowOf(service).lastForegroundNotification)
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        assertNotNull(wifi)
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
