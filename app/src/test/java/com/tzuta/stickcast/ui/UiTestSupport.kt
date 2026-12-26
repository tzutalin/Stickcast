package com.tzuta.stickcast.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.tzuta.stickcast.service.DirectExecutorService
import com.tzuta.stickcast.service.FakeNativeServer
import com.tzuta.stickcast.service.ReceiverService
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** A real [ReceiverService] backed by a fake native server, offered to activities through bindService. */
class ServiceHarness {
    val context: Application = ApplicationProvider.getApplicationContext()
    val fake = FakeNativeServer()
    val controller: ServiceController<ReceiverService>

    init {
        ReceiverService.nativeServerFactory = { fake }
        ReceiverService.executorFactory = { DirectExecutorService() }
        controller = Robolectric.buildService(ReceiverService::class.java).create()
        val binder = controller.get().onBind(Intent())
        shadowOf(context).setComponentNameAndServiceForBindService(ComponentName(context, ReceiverService::class.java), binder)
    }

    val service: ReceiverService get() = controller.get()

    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private val network = org.robolectric.shadows.ShadowNetwork.newInstance(100)

    private fun callback(): android.net.ConnectivityManager.NetworkCallback {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return shadowOf(cm).networkCallbacks.single()
    }

    /** Network available and the debounced native start done: state Ready. */
    fun makeReady() {
        callback().onAvailable(network)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun loseNetwork() {
        callback().onLost(network)
        idle()
    }

    fun close() {
        controller.destroy()
        ReceiverService.nativeServerFactory = { com.tzuta.stickcast.service.AirPlayNativeServer() }
        ReceiverService.executorFactory = { java.util.concurrent.Executors.newSingleThreadExecutor() }
    }
}
