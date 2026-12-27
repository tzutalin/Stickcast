package com.tzuta.stickcast.media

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
        if (!CastMedia.cleartextAllowed(url)) {
            logError("refusing plain http:// cast from a non-LAN host", null)
            player.stop()
            ended = true
            setActive(false)
            refresh()
            return
        }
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

    /**
     * Plain http:// is only allowed to localhost or a private-LAN IP literal (10/8, 172.16/12,
     * 192.168/16, 169.254/16, fc00::/7, fe80::/10). Host names are refused so DNS can't point a
     * "LAN" name at the internet. Other schemes are left to the player.
     */
    fun cleartextAllowed(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return true
        if (!uri.scheme.equals("http", ignoreCase = true)) return true
        // URI leaves host null for a zoned IPv6 literal like [fe80::1%25wlan0], so fall back to the authority.
        val raw = uri.host ?: uri.rawAuthority?.substringAfter('@')?.takeIf { it.startsWith("[") }?.substringBefore(']')
        val host = raw?.removePrefix("[")?.removeSuffix("]")?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        if (host == "localhost") return true
        return isPrivateIpLiteral(host)
    }

    private fun isPrivateIpLiteral(host: String): Boolean {
        val v4 = host.split('.')
        if (v4.size == 4) {
            val b = v4.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 && it.length in 1..3 } ?: return false }
            return b[0] == 127 || b[0] == 10 || (b[0] == 172 && b[1] in 16..31) ||
                (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
        }
        val h = host.substringBefore('%') // drop an IPv6 zone id
        if (':' !in h || !h.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) return false
        if (h == "::1") return true
        val first = h.substringBefore(':').toIntOrNull(16) ?: return false
        return first and 0xfe00 == 0xfc00 || first and 0xffc0 == 0xfe80
    }
}
