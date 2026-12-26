package com.tzuta.firetvmirror.ui

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.ReceiverState
import com.tzuta.firetvmirror.settings.AppSettings
import java.net.Inet4Address

/** Launcher screen: receiver name, status, Wi-Fi address and how to connect; entry to Settings. */
class IdleActivity : AppCompatActivity() {
    private lateinit var nameView: TextView
    private lateinit var status: TextView
    private lateinit var ip: TextView
    private lateinit var hintMirror: TextView
    private lateinit var hintVideo: TextView
    private val binding = ServiceBinding(this, onConnected = ::onConnected)

    private val stateListener: (ReceiverState) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_idle)
        nameView = findViewById(R.id.idle_name)
        status = findViewById(R.id.idle_status)
        ip = findViewById(R.id.idle_ip)
        hintMirror = findViewById(R.id.idle_hint_mirror)
        hintVideo = findViewById(R.id.idle_hint_video)
        findViewById<Button>(R.id.idle_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        render(ReceiverState.Stopped)
        ReceiverService.start(this)
    }

    override fun onStart() {
        super.onStart()
        render(binding.service?.state?.value ?: ReceiverState.Stopped) // the name may have changed in Settings
        binding.bind()
    }

    override fun onStop() {
        binding.service?.removeStateListener(stateListener)
        binding.unbind()
        super.onStop()
    }

    private fun onConnected(service: ReceiverService) = service.addStateListener(stateListener)

    private fun render(s: ReceiverState) {
        val name = AppSettings.from(this).receiverName
        val address = ipv4Provider(this)
        nameView.text = name
        hintMirror.text = getString(R.string.idle_hint_mirror, name)
        hintVideo.text = getString(R.string.idle_hint_video, name)
        ip.text = address?.let { getString(R.string.idle_ip, it) }.orEmpty()
        status.text = getString(
            when (s) {
                ReceiverState.Stopped -> when {
                    address == null -> R.string.status_no_wifi
                    binding.service?.startFailed == true -> R.string.status_failed
                    else -> R.string.status_starting
                }
                ReceiverState.Ready -> R.string.status_ready
                is ReceiverState.Mirroring -> R.string.status_mirroring
                is ReceiverState.Casting -> R.string.status_casting
            },
        )
    }

    companion object {
        internal val defaultIpv4Provider: (Context) -> String? = { context ->
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.activeNetwork?.let { cm.getLinkProperties(it) }
                ?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
        }

        /** Test seam. */
        internal var ipv4Provider: (Context) -> String? = defaultIpv4Provider
    }
}
