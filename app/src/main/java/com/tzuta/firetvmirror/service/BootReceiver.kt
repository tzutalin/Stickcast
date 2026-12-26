package com.tzuta.firetvmirror.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.tzuta.firetvmirror.settings.AppSettings

/** Starts the receiver service after boot when "start on boot" is enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (AppSettings.from(context).startOnBoot) ReceiverService.start(context)
    }
}
