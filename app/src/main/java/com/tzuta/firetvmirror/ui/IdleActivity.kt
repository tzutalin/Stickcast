package com.tzuta.firetvmirror.ui

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.ReceiverState
import com.tzuta.firetvmirror.settings.AppSettings

/** Launcher screen: receiver name and status from [ReceiverService] (full polish: Task 9). */
class IdleActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private val binding = ServiceBinding(this, onConnected = ::onConnected)

    private val stateListener: (ReceiverState) -> Unit = { status.text = describe(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_idle)
        status = findViewById(R.id.idle_status)
        status.text = describe(ReceiverState.Stopped)
        ReceiverService.start(this)
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onStop() {
        binding.service?.removeStateListener(stateListener)
        binding.unbind()
        super.onStop()
    }

    private fun onConnected(service: ReceiverService) = service.addStateListener(stateListener)

    private fun describe(s: ReceiverState): String = when (s) {
        ReceiverState.Stopped -> getString(R.string.status_starting)
        ReceiverState.Ready -> getString(R.string.status_ready, AppSettings.from(this).receiverName)
        is ReceiverState.Mirroring -> getString(R.string.status_mirroring)
        is ReceiverState.Casting -> getString(R.string.status_casting)
    }
}
