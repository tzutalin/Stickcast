package com.tzuta.firetvmirror.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.ui.PlayerView
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.ReceiverState

/**
 * Hosts a [PlayerView] for an AirPlay video cast. The ExoPlayer lives in [ReceiverService] (so the
 * sender's playback-info snapshot keeps working); this activity only attaches the view. Leaving the
 * screen (Back or Home) ends local playback, the sender is told playback finished.
 */
class CastActivity : AppCompatActivity() {
    private lateinit var playerView: PlayerView
    private val binding = ServiceBinding(this, onConnected = ::onConnected)

    private val stateListener: (ReceiverState) -> Unit = {
        val s = binding.service
        if (it !is ReceiverState.Casting || s == null || !s.castActive) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_cast)
        playerView = findViewById(R.id.cast_player)
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onStop() {
        binding.service?.let {
            it.removeStateListener(stateListener)
            playerView.player = null
            it.castEndLocally()
        }
        binding.unbind()
        super.onStop()
    }

    private fun onConnected(service: ReceiverService) {
        val player = service.castPlayer()
        if (player == null) {
            finish()
            return
        }
        playerView.player = player
        service.addStateListener(stateListener)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val service = binding.service
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount == 0) service?.castTogglePause()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                service?.castEndLocally()
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
