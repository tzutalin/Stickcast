package com.tzuta.firetvmirror.media

import android.util.Log

/**
 * Drives local HLS playback for an AirPlay "send the video" cast.
 *
 * All methods except [playbackInfo] must be called on the main thread (the player's thread).
 * [playbackInfo] is read from UxPlay's native threads and returns a snapshot refreshed by
 * [refresh]; the host calls [refresh] every [REFRESH_INTERVAL_MS].
 */
class CastController(
    private val player: PlayerFacade,
    private val logError: (message: String, error: Throwable?) -> Unit = { m, t -> Log.e(TAG, m, t) },
) {
    /** Called on the main thread when a cast starts (true) or ends/fails/stops (false). */
    var onActiveChanged: ((Boolean) -> Unit)? = null

    private var active = false
    private var ended = false // finished, failed, or ended locally: report negative duration

    @Volatile
    private var published: FloatArray = ZERO

    /**
     * Starts (or, if a cast is already active, replaces - e.g. YouTube ad switch) the media.
     * Clears any latched ENDED state.
     */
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

    /** r > 0 plays, otherwise pauses. After ENDED this just calls play(): there is no restart-from-0 semantics. */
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
        logError("player error", error)
        endLocally()
    }

    /**
     * Recomputes the snapshot returned by [playbackInfo]. Main thread. Commands ([play], [scrub], [rate],
     * [stop], [endLocally]) refresh immediately; otherwise the native thread may see a snapshot up to
     * [REFRESH_INTERVAL_MS] old (e.g. position while playing), which only ever lags behind the player.
     */
    fun refresh() {
        published = compute()
    }

    /** [durationSec, positionSec, rate]; safe from any thread. */
    fun playbackInfo(): FloatArray = published.copyOf()

    private fun compute(): FloatArray {
        if (!ended && active && player.state == PlayerFacade.State.ENDED) ended = true // latch until stop()/play()
        if (ended) return ENDED
        if (!active) return ZERO
        val state = player.state
        if (state == PlayerFacade.State.IDLE) return ZERO
        val posSec = player.positionMs.coerceAtLeast(0L) / 1000f
        val knownDurationMs = player.durationMs
        val durSec = when {
            // Live: the bridge only marks ready_to_play when duration > 0, so advertise a
            // window that always extends past the current position.
            player.isLive -> posSec + LIVE_HEADROOM_SEC
            knownDurationMs > 0L -> {
                // Still buffering from the start: not ready, don't let the sender show 0:00 / duration.
                if (state == PlayerFacade.State.BUFFERING && posSec == 0f) return ZERO
                knownDurationMs / 1000f
            }
            else -> return ZERO // duration unknown yet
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

/** Pure URL helpers for choosing the media source type. */
object CastMedia {
    /** True when the URL path (ignoring query/fragment) ends with .m3u8; otherwise let the player infer the type. */
    fun isHls(url: String): Boolean =
        url.substringBefore('#').substringBefore('?').endsWith(".m3u8", ignoreCase = true)
}
