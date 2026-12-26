package com.tzuta.firetvmirror.ui

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.tzuta.firetvmirror.R
import com.tzuta.firetvmirror.service.ReceiverService
import com.tzuta.firetvmirror.service.ReceiverState

/**
 * Full-screen display for an AirPlay mirror session. The decoder lives in [ReceiverService]; this
 * activity only attaches its surface. Leaving (Back or Home) detaches the surface and ends the session
 * ([ReceiverService.endSession] drops the sender); the server stays up and discoverable.
 */
@OptIn(UnstableApi::class) // AspectRatioFrameLayout.setAspectRatio
class MirrorActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var aspectFrame: AspectRatioFrameLayout
    private val binding = ServiceBinding(this, onConnected = ::onConnected)

    private val stateListener: (ReceiverState) -> Unit = { if (it !is ReceiverState.Mirroring) finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_mirror)
        surfaceView = findViewById(R.id.mirror_surface)
        aspectFrame = findViewById(R.id.mirror_aspect)
        surfaceView.holder.addCallback(this)
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onStop() {
        binding.service?.let {
            it.setPictureSizeListener(null)
            it.removeStateListener(stateListener)
            it.setMirrorSurface(null) // detach only; the server keeps running
            // Not on rotation, and not once a mirror->cast switch has moved the state on to Casting.
            if (!isChangingConfigurations && it.state.value is ReceiverState.Mirroring) it.endSession()
        }
        binding.unbind()
        super.onStop()
    }

    private fun onConnected(service: ReceiverService) {
        service.currentPictureSize()?.let { (w, h) -> setPictureAspect(w, h) }
        service.setPictureSizeListener(::setPictureAspect)
        service.addStateListener(stateListener)
        val holder = surfaceView.holder
        holder.surface?.takeIf { it.isValid }?.let(service::setMirrorSurface)
    }

    /** Main thread. Letterbox/pillarbox the surface to the displayed (cropped) picture size. */
    private fun setPictureAspect(w: Int, h: Int) {
        aspectFrame.setAspectRatio(w.toFloat() / h)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        binding.service?.setMirrorSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    // Blocks until the codec is released, so the Surface is not used after return.
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        binding.service?.setMirrorSurface(null)
    }
}
