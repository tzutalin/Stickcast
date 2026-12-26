package com.tzuta.firetvmirror.media

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/** [PlayerFacade] backed by ExoPlayer (HLS). Main thread only. */
class ExoPlayerFacade(
    val exo: ExoPlayer,
    onError: (PlaybackException) -> Unit,
) : PlayerFacade {
    init {
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = onError(error)
        })
    }

    override val state: PlayerFacade.State
        get() = when (exo.playbackState) {
            Player.STATE_BUFFERING -> PlayerFacade.State.BUFFERING
            Player.STATE_READY -> PlayerFacade.State.READY
            Player.STATE_ENDED -> PlayerFacade.State.ENDED
            else -> PlayerFacade.State.IDLE
        }
    override val playWhenReady get() = exo.playWhenReady
    override val durationMs get() = exo.duration.takeIf { it != C.TIME_UNSET } ?: -1L
    override val positionMs get() = exo.currentPosition
    override val isLive get() = exo.isCurrentMediaItemLive || exo.isCurrentMediaItemDynamic

    override fun setMediaItem(url: String) {
        exo.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
    }

    override fun prepare() = exo.prepare()
    override fun seekTo(positionMs: Long) = exo.seekTo(positionMs)
    override fun play() { exo.playWhenReady = true }
    override fun pause() { exo.playWhenReady = false }

    override fun stop() {
        exo.stop()
        exo.clearMediaItems()
    }

    fun release() = exo.release()
}
