package com.tzuta.firetvmirror.media

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer

/** [PlayerFacade] backed by ExoPlayer (HLS). Main thread only. */
class ExoPlayerFacade(
    val exo: ExoPlayer,
    onError: (PlaybackException) -> Unit,
) : PlayerFacade {
    init {
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (generateSequence<Throwable>(error) { it.cause }.any { it is HttpDataSource.CleartextNotPermittedException }) {
                    Log.e(TAG, "cleartext http:// URL blocked (only localhost may use plain HTTP): $currentUrl")
                }
                onError(error)
            }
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

    private var currentUrl: String? = null

    /** Only .m3u8 URLs are forced to HLS; others (progressive MP4 from direct-URL senders) are inferred. */
    override fun setMediaItem(url: String) {
        currentUrl = url
        val item = MediaItem.Builder().setUri(url)
        if (CastMedia.isHls(url)) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        exo.setMediaItem(item.build())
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

    private companion object {
        const val TAG = "ExoPlayerFacade"
    }
}
