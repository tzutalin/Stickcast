package com.tzuta.firetvmirror.media

/** Minimal player surface [CastController] needs, so it can be tested without ExoPlayer. Main thread only. */
interface PlayerFacade {
    enum class State { IDLE, BUFFERING, READY, ENDED }

    val state: State
    val playWhenReady: Boolean

    /** Duration in ms, or a value <= 0 when unknown. */
    val durationMs: Long
    val positionMs: Long
    val isLive: Boolean

    fun setMediaItem(url: String)
    fun prepare()
    fun seekTo(positionMs: Long)
    fun play()
    fun pause()

    /** Stops playback and clears the media item. */
    fun stop()
}
