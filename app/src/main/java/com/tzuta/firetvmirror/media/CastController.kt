package com.tzuta.firetvmirror.media

import android.util.Log

/**
 * Drives local HLS playback for an AirPlay "send the video" cast.
 *
 * All methods except [playbackInfo] must be called on the main thread (the player's thread).
 * [playbackInfo] is read from UxPlay's native threads and returns a snapshot refreshed by
 * [refresh]; the host calls [refresh] every [REFRESH_INTERVAL_MS].
 */
class CastController(private val player: PlayerFacade) {
    /** Called on the main thread when a cast starts (true) or ends/fails/stops (false). */
    var onActiveChanged: ((Boolean) -> Unit)? = null

    private var active = false
    private var ended = false // finished, failed, or ended locally: report negative duration
    private var snapshot: FloatArray = ZERO

    @Volatile
    private var published: FloatArray = ZERO

    fun play(url: String, startSec: Float) {
        ended = false
        player.setMediaItem(url)
        player.prepare()
        if (startSec > 0f) player.seekTo((startSec * 1000f).toLong())
        player.play()
        setActive(true)
        refresh()
    }

    fun scrub(sec: Float) {
        if (!active) return
        player.seekTo((sec * 1000f).toLong())
        refresh()
    }

    fun rate(r: Float) {
        if (!active) return
        if (r > 0f) player.play() else player.pause()
        refresh()
    }

    fun togglePause() {
        if (active) rate(if (player.playWhenReady) 0f else 1f)
    }

    /** Sender asked to stop (or the connection closed): back to idle. */
    fun stop() {
        if (active) player.stop()
        ended = false
        setActive(false)
        refresh()
    }

    /**
     * Stops local playback on the TV (Back key, app leaving): the sender is told playback
     * finished (negative duration) until it tears down and [stop] runs.
     */
    fun endLocally() {
        if (!active) return
        player.stop()
        ended = true
        setActive(false)
        refresh()
    }

    fun onPlayerError(error: Throwable) {
        Log.e(TAG, "player error", error)
        endLocally()
    }

    /** Recomputes the snapshot returned by [playbackInfo]. Main thread. */
    fun refresh() {
        published = compute()
    }

    /** [durationSec, positionSec, rate]; safe from any thread. */
    fun playbackInfo(): FloatArray = published.copyOf()

    private fun compute(): FloatArray {
        if (ended) return ENDED
        if (!active) return ZERO
        val state = player.state
        if (state == PlayerFacade.State.ENDED) return ENDED
        if (state == PlayerFacade.State.IDLE) return ZERO
        val posSec = (player.positionMs.coerceAtLeast(0L)) / 1000f
        val durSec = when {
            // Live/unknown: the bridge only marks ready_to_play when duration > 0, so
            // advertise a window that always extends past the current position.
            player.isLive || player.durationMs <= 0L -> {
                if (player.isLive) posSec + LIVE_HEADROOM_SEC else return ZERO
            }
            else -> player.durationMs / 1000f
        }
        return floatArrayOf(durSec, posSec, if (player.playWhenReady) 1f else 0f)
    }

    private fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        onActiveChanged?.invoke(value)
    }

    companion object {
        const val REFRESH_INTERVAL_MS = 250L
        const val LIVE_HEADROOM_SEC = 3600f
        private const val TAG = "CastController"
        private val ZERO = floatArrayOf(0f, 0f, 0f)
        private val ENDED = floatArrayOf(-1f, 0f, 0f)
    }
}
