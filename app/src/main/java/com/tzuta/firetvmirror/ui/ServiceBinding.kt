package com.tzuta.firetvmirror.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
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

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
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
        if (!bound) bound = context.bindService(Intent(context, ReceiverService::class.java), connection, 0)
    }

    fun unbind() {
        if (!bound) return
        bound = false
        service = null
        context.unbindService(connection)
    }
}
