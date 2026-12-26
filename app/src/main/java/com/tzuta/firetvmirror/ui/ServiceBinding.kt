package com.tzuta.firetvmirror.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.tzuta.firetvmirror.service.ReceiverService

/** Binds a started [ReceiverService] for the lifetime between [bind] and [unbind] (activity start/stop). */
class ServiceBinding(
    private val context: Context,
    private val onConnected: (ReceiverService) -> Unit,
    private val onDisconnected: () -> Unit = {},
) {
    var service: ReceiverService? = null
        private set
    private var bound = false

    internal val connectionForTest: ServiceConnection get() = connection

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!bound) return // delivered after unbind(): the activity is already stopped
            val s = (binder as? ReceiverService.LocalBinder)?.service ?: return
            service = s
            onConnected(s)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            onDisconnected()
        }
    }

    fun bind() {
        if (bound) return
        // Set first: a connection may be delivered before bindService returns (and must not be dropped).
        bound = true
        if (!context.bindService(Intent(context, ReceiverService::class.java), connection, 0)) {
            bound = false
            Log.w(TAG, "bindService returned false (receiver service not running?)")
        }
    }

    fun unbind() {
        if (!bound) return
        bound = false
        service = null
        context.unbindService(connection)
    }

    private companion object {
        const val TAG = "ServiceBinding"
    }
}
